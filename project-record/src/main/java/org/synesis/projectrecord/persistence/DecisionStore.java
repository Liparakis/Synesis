package org.synesis.projectrecord.persistence;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;
import org.synesis.projectrecord.domain.DecisionRecord;

/**
 * Thread-safe per-profile store of immutable signed decision revisions.
 *
 * <p>Each decision is a chain of revision files, {@code decisions/<record>/<revision>.sdr}, plus one head pointer,
 * {@code heads/<record>.head}. A revision file is written and forced before the head is atomically replaced, so a
 * crash can leave a head one step behind its revisions but never ahead. Opening the store rebuilds such a lagging or
 * missing head. Every other disagreement, such as corrupt bytes, a gap in the chain, a change of owner, or a head ahead
 * of its revisions, fails closed instead of being guessed at, because a head that silently moves backwards would undo
 * a decision.</p>
 */
public final class DecisionStore {

    // region Constants

    /**
     * Maximum immutable revisions retained for one decision record. The store never accepts a chain longer than it
     * will read back.
     */
    public static final int MAX_REVISIONS_PER_RECORD = 64;

    /**
     * Maximum head entries accepted by one snapshot.
     */
    private static final int MAX_HEAD_SNAPSHOT = 1_024;

    /**
     * Binary marker that rejects non-head files as head pointers ("SDH1").
     */
    private static final int HEAD_MAGIC = 0x53444831;

    /**
     * Version of the compact head-pointer encoding.
     */
    private static final int HEAD_VERSION = 1;

    /**
     * Length of a SHA-256 revision digest.
     */
    private static final int DIGEST_BYTES = 32;

    /**
     * File-name suffix of an immutable revision.
     */
    private static final String REVISION_SUFFIX = ".sdr";

    /**
     * File-name suffix of a head pointer.
     */
    private static final String HEAD_SUFFIX = ".head";

    // endregion

    // region Fields

    /**
     * Project namespace every accepted revision must match.
     */
    private final UUID projectId;

    /**
     * Immutable revision files, grouped by decision identity.
     */
    private final Path decisions;

    /**
     * Atomically replaced pointers to the current revision of each decision.
     */
    private final Path heads;

    // endregion

    // region Constructors

    /**
     * Opens or creates one profile-local store and performs crash recovery.
     *
     * @param root      profile directory; no private key is stored here
     * @param projectId project namespace enforced for every revision
     * @throws IOException if durable bytes are corrupt or filesystem access fails
     */
    public DecisionStore(Path root, UUID projectId) throws IOException {
        this(root, projectId, true);
    }

    /**
     * Binds the store to its directories, optionally creating them and recovering lagging heads.
     *
     * @param root      profile directory
     * @param projectId project namespace enforced for every revision
     * @param writable  whether to create the directories and rewrite lagging heads
     * @throws IOException if durable bytes are corrupt or filesystem access fails
     */
    private DecisionStore(Path root, UUID projectId, boolean writable) throws IOException {
        Objects.requireNonNull(root, "root");
        this.projectId = Objects.requireNonNull(projectId, "project ID");
        this.decisions = root.resolve("decisions");
        this.heads = root.resolve("heads");
        if (writable) {
            Files.createDirectories(decisions);
            Files.createDirectories(heads);
            recover();
        }
    }

    // endregion

    // region Public methods

    /**
     * Reads a bounded snapshot of fully validated decision heads without opening the store for writing.
     *
     * <p>Nothing is created or rewritten, and every chain is read and verified once. A head that lags its revisions
     * is reported at its newest revision, exactly as opening the store would recover it, so the result and every error
     * message match {@code new DecisionStore(root, projectId).verifiedHeads(maxHeads)}.</p>
     *
     * @param root      profile directory
     * @param projectId project namespace enforced for every revision
     * @param maxHeads  maximum number of head entries to scan
     * @return deterministic record snapshot ordered by record identity
     * @throws IOException if a head, revision chain, or bound is invalid
     */
    public static List<DecisionRecord> readVerifiedHeads(Path root, UUID projectId, int maxHeads) throws IOException {
        return new DecisionStore(root, projectId, false).verifiedHeads(maxHeads);
    }

    /**
     * Appends one signed revision after validating the expected local base.
     *
     * <p>The revision is written before the head pointer is replaced. A duplicate is idempotent; a stale base or a
     * revision that does not extend the chain, including one signed by a different owner, is reported without changing
     * the current head.</p>
     *
     * @param record       candidate immutable revision
     * @param expectedBase caller's observed head, or null for a new record
     * @return deterministic append result
     * @throws IOException if the store cannot be read or atomically written
     */
    public synchronized SaveResult save(DecisionRecord record, Head expectedBase) throws IOException {
        Objects.requireNonNull(record, "record");
        if (!isAuthentic(record)) {
            return SaveResult.CORRUPT;
        }

        var revisionPath = revisionPath(record.recordId(), record.revision());
        if (Files.exists(revisionPath)) {
            return Arrays.equals(Files.readAllBytes(revisionPath), record.encoded()) ? SaveResult.DUPLICATE : SaveResult.CORRUPT;
        }

        var current = readHead(record.recordId());
        if (current != null && Arrays.equals(current.digest, record.digest())) {
            return SaveResult.DUPLICATE;
        }

        if (!Objects.equals(current, expectedBase)) {
            return SaveResult.STALE_BASE;
        }

        var tip = current == null ? null : readRevisionFile(revisionPath(record.recordId(), current.revision));
        if (!extendsChain(tip, record)) {
            return SaveResult.CONFLICT;
        }

        if (record.revision() > MAX_REVISIONS_PER_RECORD) {
            return SaveResult.REVISION_LIMIT;
        }

        atomicWrite(revisionPath, record.encoded());
        atomicWrite(headPath(record.recordId()), encodeHead(headOf(record)));
        return SaveResult.APPLIED;
    }

    /**
     * Reads a bounded snapshot of fully validated current decision heads. Temporary files and orphan revisions are not
     * returned. Any invalid state fails the complete snapshot.
     *
     * @param maxHeads maximum number of head entries to scan
     * @return deterministic record snapshot ordered by record identity
     * @throws IOException if a head, revision chain, or bound is invalid
     */
    public synchronized List<DecisionRecord> verifiedHeads(int maxHeads) throws IOException {
        if (maxHeads <= 0 || maxHeads > MAX_HEAD_SNAPSHOT) {
            throw new IllegalArgumentException("invalid head bound");
        }

        var tips = new HashMap<UUID, DecisionRecord>();
        for (var chain : verifyChains()) {
            tips.put(chain.tip().recordId(), chain.tip());
        }

        // Every verified chain has a head after recovery, so a missing head file is counted as the one it would get
        var headNames = new TreeSet<>(headFileNames());
        tips.keySet().forEach(recordId -> headNames.add(recordId + HEAD_SUFFIX));
        if (headNames.size() > maxHeads) {
            throw new IOException("head scan exceeds bound");
        }

        var result = new ArrayList<DecisionRecord>(headNames.size());
        for (var name : headNames) {
            var recordId = parseHeadName(name);
            var tip = tips.get(recordId);
            if (readHead(recordId) == null && tip == null) {
                throw new IOException("missing decision head");
            }
            result.add(boundedTip(recordId, tip));
        }
        return result;
    }

    // endregion

    // region Recovery and verification

    /**
     * Writes the newest revision's head for every chain whose head is missing or one crash behind.
     *
     * @throws IOException if a chain is invalid or a head cannot be written
     */
    private void recover() throws IOException {
        for (var chain : verifyChains()) {
            if (chain.headLags()) {
                atomicWrite(headPath(chain.tip().recordId()), encodeHead(headOf(chain.tip())));
            }
        }
    }

    /**
     * Verifies every non-empty record directory: file names, identities, signatures, chain links and the head pointer.
     *
     * @return one verified chain per non-empty record directory, in directory-listing order
     * @throws IOException if any revision or head disagrees with the chain
     */
    private List<Chain> verifyChains() throws IOException {
        if (!Files.isDirectory(decisions)) {
            return List.of();
        }

        var chains = new ArrayList<Chain>();
        try (var recordDirs = Files.list(decisions)) {
            for (var recordDir : recordDirs.filter(Files::isDirectory).toList()) {
                var recordId = parseRecordDirectory(recordDir);
                var revisions = readRevisions(recordDir, recordId);
                if (revisions.isEmpty()) {
                    continue;
                }

                DecisionRecord previous = null;
                for (var record : revisions) {
                    if (!extendsChain(previous, record)) {
                        throw new IOException("broken revision chain");
                    }
                    previous = record;
                }
                chains.add(new Chain(previous, headLags(recordId, revisions)));
            }
        }
        return chains;
    }

    /**
     * Reads and checks every revision file of one record directory.
     *
     * @param recordDir directory of one decision's revisions
     * @param recordId  identity the directory name declares
     * @return the revisions in ascending revision order
     * @throws IOException if a file is corrupt, misnamed, foreign, unsigned or duplicated
     */
    private List<DecisionRecord> readRevisions(Path recordDir, UUID recordId) throws IOException {
        var revisions = new HashMap<Long, DecisionRecord>();
        try (var files = Files.list(recordDir)) {
            for (var file : files.filter(path -> path.getFileName().toString().endsWith(REVISION_SUFFIX)).toList()) {
                var record = readRevisionFile(file);
                if (parseRevisionName(file) != record.revision()) {
                    throw new IOException("revision filename mismatch");
                }

                if (!recordId.equals(record.recordId()) || !projectId.equals(record.projectId())) {
                    throw new IOException("revision identity mismatch");
                }

                if (!signatureVerifies(record)) {
                    throw new IOException("invalid revision signature");
                }

                if (revisions.put(record.revision(), record) != null) {
                    throw new IOException("duplicate revision number");
                }
            }
        }
        return revisions.values().stream().sorted(Comparator.comparingLong(DecisionRecord::revision)).toList();
    }

    /**
     * Decides whether a verified chain's head must be rewritten.
     *
     * @param recordId  decision identity
     * @param revisions the verified chain, revision one first
     * @return true when the head is missing or points at an earlier revision of this chain
     * @throws IOException if the head is corrupt, ahead of the chain, or names a digest the chain does not contain
     */
    private boolean headLags(UUID recordId, List<DecisionRecord> revisions) throws IOException {
        var head = readHead(recordId);
        if (head == null) {
            return true;
        }

        // A head beyond the newest revision means revision files were lost, and rolling the decision back is not safe
        if (head.revision > revisions.size() || !Arrays.equals(revisions.get((int) head.revision - 1).digest(), head.digest)) {
            throw new IOException("decision head does not match its revisions: head revision " + head.revision + ", newest revision " + revisions.size());
        }
        return head.revision < revisions.size();
    }

    /**
     * Applies the snapshot's per-record checks to one listed head.
     *
     * @param recordId decision identity
     * @param tip      newest verified revision, or null when the head has no revisions
     * @return the verified tip
     * @throws IOException if the head has no revisions or its chain exceeds {@link #MAX_REVISIONS_PER_RECORD}
     */
    private DecisionRecord boundedTip(UUID recordId, DecisionRecord tip) throws IOException {
        if (tip == null && !Files.isDirectory(decisions.resolve(recordId.toString()))) {
            throw new IOException("missing decision revisions");
        }

        if (tip == null || tip.revision() > MAX_REVISIONS_PER_RECORD) {
            throw new IOException("decision revision bound is invalid");
        }
        return tip;
    }

    /**
     * Lists the names of the regular head files.
     *
     * @return head file names, or none when the heads directory does not exist
     * @throws IOException if the directory cannot be listed
     */
    private List<String> headFileNames() throws IOException {
        if (!Files.isDirectory(heads)) {
            return List.of();
        }

        try (var stream = Files.list(heads)) {
            return stream.filter(Files::isRegularFile).map(path -> path.getFileName().toString()).filter(name -> name.endsWith(HEAD_SUFFIX)).toList();
        }
    }

    // endregion

    // region Chain rules

    /**
     * Checks that a revision is the next link of a chain. A first revision has no predecessor; every later one is the
     * tip's next revision, names the tip's digest as its predecessor, and keeps the tip's owner, so a record cannot
     * change hands by appending.
     *
     * @param tip    current newest revision, or null for a new record
     * @param record candidate revision
     * @return true when the candidate extends the chain
     */
    private static boolean extendsChain(DecisionRecord tip, DecisionRecord record) {
        if (tip == null) {
            return record.revision() == 1;
        }
        return record.revision() == tip.revision() + 1 && Arrays.equals(record.previousDigest(), tip.digest()) && record.ownerNodeId().equals(tip.ownerNodeId());
    }

    /**
     * Checks that a revision belongs to this store's project and carries a valid signature.
     *
     * @param record candidate revision
     * @return true when the revision is authentic for this project
     */
    private boolean isAuthentic(DecisionRecord record) {
        return projectId.equals(record.projectId()) && signatureVerifies(record);
    }

    /**
     * Verifies a revision's signature, treating a cryptographic failure as an invalid signature.
     *
     * @param record revision to verify
     * @return true when the signature is valid
     */
    private static boolean signatureVerifies(DecisionRecord record) {
        try {
            return record.verify();
        } catch (GeneralSecurityException exception) {
            return false;
        }
    }

    // endregion

    // region File layout and encoding

    /**
     * Reads the head pointer of one decision. Package-private so tests can name an expected base.
     *
     * @param recordId decision identity
     * @return the head, or null when the decision has none
     * @throws IOException if the head bytes are corrupt
     */
    Head readHead(UUID recordId) throws IOException {
        var path = headPath(recordId);
        if (!Files.exists(path)) {
            return null;
        }

        try (var input = new DataInputStream(new ByteArrayInputStream(Files.readAllBytes(path)))) {
            if (input.readInt() != HEAD_MAGIC || input.readUnsignedByte() != HEAD_VERSION) {
                throw new IOException("corrupt head");
            }

            var revision = input.readLong();
            if (revision <= 0) {
                throw new IOException("corrupt head");
            }

            var digest = input.readNBytes(DIGEST_BYTES);
            if (digest.length != DIGEST_BYTES || input.available() != 0) {
                throw new IOException("corrupt head");
            }
            return new Head(revision, digest);
        } catch (RuntimeException exception) {
            throw new IOException("corrupt head", exception);
        }
    }

    /**
     * Builds the head pointer that names a revision.
     *
     * @param record revision the head points at
     * @return head pointer
     */
    private static Head headOf(DecisionRecord record) {
        return new Head(record.revision(), record.digest());
    }

    /**
     * Encodes a head pointer as magic, version, revision and digest.
     *
     * @param head head pointer
     * @return encoded head bytes
     * @throws IOException never in practice, since the target is a byte array
     */
    private static byte[] encodeHead(Head head) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            output.writeInt(HEAD_MAGIC);
            output.writeByte(HEAD_VERSION);
            output.writeLong(head.revision);
            output.write(head.digest);
        }
        return bytes.toByteArray();
    }

    /**
     * Decodes one revision file without verifying its signature.
     *
     * @param path revision file
     * @return decoded revision
     * @throws IOException if the file cannot be read or decoded
     */
    private static DecisionRecord readRevisionFile(Path path) throws IOException {
        try {
            return DecisionRecord.decode(Files.readAllBytes(path));
        } catch (IOException exception) {
            throw new IOException("corrupt revision: " + path.getFileName(), exception);
        }
    }

    /**
     * Parses the revision number from a {@code <revision>.sdr} file name.
     *
     * @param path revision file
     * @return revision number
     * @throws IOException if the name is not a number followed by the suffix
     */
    private static long parseRevisionName(Path path) throws IOException {
        var name = path.getFileName().toString();
        try {
            return Long.parseLong(name.substring(0, name.length() - REVISION_SUFFIX.length()));
        } catch (RuntimeException exception) {
            throw new IOException("invalid revision filename", exception);
        }
    }

    /**
     * Parses the decision identity from a record directory name.
     *
     * @param recordDir record directory
     * @return decision identity
     * @throws IOException if the name is not a UUID
     */
    private static UUID parseRecordDirectory(Path recordDir) throws IOException {
        try {
            return UUID.fromString(recordDir.getFileName().toString());
        } catch (IllegalArgumentException exception) {
            throw new IOException("invalid decision directory", exception);
        }
    }

    /**
     * Parses the decision identity from a {@code <record>.head} file name.
     *
     * @param name head file name
     * @return decision identity
     * @throws IOException if the name is not a UUID followed by the suffix
     */
    private static UUID parseHeadName(String name) throws IOException {
        try {
            return UUID.fromString(name.substring(0, name.length() - HEAD_SUFFIX.length()));
        } catch (RuntimeException exception) {
            throw new IOException("invalid decision head filename", exception);
        }
    }

    /**
     * Locates one revision file.
     *
     * @param recordId decision identity
     * @param revision revision number
     * @return revision file path
     */
    private Path revisionPath(UUID recordId, long revision) {
        return decisions.resolve(recordId.toString()).resolve(revision + REVISION_SUFFIX);
    }

    /**
     * Locates one head file.
     *
     * @param recordId decision identity
     * @return head file path
     */
    private Path headPath(UUID recordId) {
        return heads.resolve(recordId + HEAD_SUFFIX);
    }

    /**
     * Writes a file durably and replaces the target in one step, so a reader sees the old bytes or the new ones.
     *
     * @param path  target file
     * @param bytes complete new content
     * @throws IOException if writing, forcing or replacing fails
     */
    private static void atomicWrite(Path path, byte[] bytes) throws IOException {
        Files.createDirectories(path.getParent());
        var temporary = path.resolveSibling(path.getFileName() + ".tmp-" + UUID.randomUUID());
        try {
            try (var channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                var buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    if (channel.write(buffer) == 0) {
                        throw new IOException("decision store write made no progress");
                    }
                }
                channel.force(true);
            }

            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    // endregion

    // region Types

    /**
     * One verified record directory.
     *
     * @param tip      newest revision of the chain
     * @param headLags whether the head is missing or points at an earlier revision
     */
    private record Chain(DecisionRecord tip, boolean headLags) {

    }

    /**
     * Result of attempting to append one revision.
     */
    public enum SaveResult {
        /**
         * The revision and head were durably advanced.
         */
        APPLIED,
        /**
         * The exact revision already exists and the head is unchanged.
         */
        DUPLICATE,
        /**
         * The caller's expected base no longer equals the local head.
         */
        STALE_BASE,
        /**
         * The candidate is validly framed but cannot extend the local chain.
         */
        CONFLICT,
        /**
         * The candidate fails signature, project, or structural trust checks.
         */
        CORRUPT,
        /**
         * The candidate would extend the chain past {@link #MAX_REVISIONS_PER_RECORD}, which the store refuses to read
         * back.
         */
        REVISION_LIMIT
    }

    /**
     * Immutable local head pointer: the revision number and digest of a decision's current revision.
     */
    public static final class Head {

        /**
         * Positive revision number the head points at.
         */
        private final long revision;

        /**
         * SHA-256 digest of that revision.
         */
        private final byte[] digest;

        /**
         * Creates a head pointer.
         *
         * @param revision positive revision number
         * @param digest   32-byte revision digest, copied
         */
        private Head(long revision, byte[] digest) {
            if (revision <= 0 || digest.length != DIGEST_BYTES) {
                throw new IllegalArgumentException("invalid head");
            }
            this.revision = revision;
            this.digest = digest.clone();
        }

        /**
         * Returns the positive head revision.
         *
         * @return revision
         */
        public long revision() {
            return revision;
        }

        /**
         * Returns a copy of the head digest.
         *
         * @return digest bytes
         */
        public byte[] digest() {
            return digest.clone();
        }

        /**
         * Compares revision and digest bytes.
         *
         * @param other object to compare
         * @return true for a head with the same revision and digest
         */
        @Override
        public boolean equals(Object other) {
            return other instanceof Head value && revision == value.revision && Arrays.equals(digest, value.digest);
        }

        /**
         * Hashes revision and digest bytes, consistent with {@link #equals(Object)}.
         *
         * @return hash code
         */
        @Override
        public int hashCode() {
            return Objects.hash(revision, Arrays.hashCode(digest));
        }
    }

    // endregion
}
