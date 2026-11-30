package org.synesis.projectrecord.persistence;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.synesis.projectrecord.domain.DecisionRecord;

/**
 * Thread-safe per-profile immutable decision revision store.
 *
 * <p>Revision files are written and forced before an atomically replaced head
 * file. Startup validates chains and rebuilds a missing or older head from durable revisions.
 * Corrupt bytes fail recovery rather than being guessed. Remote authentic revisions that do not
 * extend the local head are quarantined and never silently become the current head.</p>
 */
@SuppressWarnings("DuplicatedCode")
public final class DecisionStore {

    /**
     * Maximum head entries accepted by one read-only snapshot.
     */
    private static final int MAX_HEAD_SNAPSHOT = 1_024;
    /**
     * Maximum immutable revisions retained for one decision record. The store never accepts a
     * chain longer than it will read back.
     */
    public static final int MAX_REVISIONS_PER_RECORD = 64;
    /**
     * Binary marker used to reject non-head files as head pointers.
     */
    private static final int HEAD_MAGIC = 0x53444831;
    /**
     * Version of the compact head-pointer encoding.
     */
    private static final int HEAD_VERSION = 1;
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
    /**
     * Authentic divergent or invalid revisions retained for inspection.
     */
    private final Path conflicts;

    /**
     * Opens or creates one profile-local store and performs crash recovery.
     *
     * @param root      profile directory; no private key is stored here
     * @param projectId project namespace enforced for every revision
     * @throws IOException if durable bytes are corrupt or filesystem access fails
     */
    public DecisionStore(Path root, UUID projectId) throws IOException {
        Objects.requireNonNull(root, "root");
        this.projectId = Objects.requireNonNull(projectId, "project ID");
        this.decisions = root.resolve("decisions");
        this.heads = root.resolve("heads");
        this.conflicts = root.resolve("conflicts");
        Files.createDirectories(decisions);
        Files.createDirectories(heads);
        Files.createDirectories(conflicts);
        recover();
    }

    private static long revisionNumber(Path path) {
        try {
            return parseRevisionName(path);
        } catch (IOException exception) {
            throw new IllegalArgumentException("invalid revision filename", exception);
        }
    }

    private static UUID parseHeadName(Path path) throws IOException {
        String name = path.getFileName()
                .toString();
        try {
            return UUID.fromString(name.substring(0, name.length() - ".head".length()));
        } catch (RuntimeException exception) {
            throw new IOException("invalid decision head filename", exception);
        }
    }

    private static DecisionRecord readRevisionFile(Path path) throws IOException {
        try {
            return DecisionRecord.decode(Files.readAllBytes(path));
        } catch (IOException exception) {
            throw new IOException("corrupt revision: " + path.getFileName(), exception);
        }
    }

    private static long parseRevisionName(Path path) throws IOException {
        String name = path.getFileName()
                .toString();
        try {
            return Long.parseLong(name.substring(0, name.length() - 4));
        } catch (RuntimeException exception) {
            throw new IOException("invalid revision filename", exception);
        }
    }

    /**
     * A first revision has no predecessor; every later one is the tip's next revision and names the
     * tip's digest as its predecessor.
     */
    private static boolean extendsChain(Head tip, DecisionRecord record) {
        if (tip == null) {
            return record.revision() == 1 && record.previousDigest() == null;
        }
        return record.revision() == tip.revision() + 1
                && Arrays.equals(record.previousDigest(), tip.digest);
    }

    private static Head tipOf(DecisionRecord record) {
        return new Head(record.revision(), record.digest());
    }

    private static boolean signatureVerifies(DecisionRecord record) {
        try {
            return record.verify();
        } catch (GeneralSecurityException exception) {
            return false;
        }
    }

    private static byte[] encodeHead(Head head) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(HEAD_MAGIC);
            output.writeByte(HEAD_VERSION);
            output.writeLong(head.revision());
            output.write(head.digest());
        }
        return bytes.toByteArray();
    }

    private static void atomicWrite(Path path, byte[] bytes) throws IOException {
        Files.createDirectories(path.getParent());
        Path temporary = path.resolveSibling(path.getFileName() + ".tmp-" + UUID.randomUUID());
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE)) {
                java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    if (channel.write(buffer) == 0) {
                        throw new IOException("decision store write made no progress");
                    }
                }
                channel.force(true);
            }
            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private boolean isAuthentic(DecisionRecord record) {
        return projectId.equals(record.projectId()) && signatureVerifies(record);
    }

    /**
     * Appends one signed revision after validating the expected local base.
     *
     * <p>The method is synchronized and writes the revision before replacing
     * the head pointer. A duplicate is idempotent; a stale base or divergent chain is reported
     * without changing the current head.</p>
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
        Path revisionPath = revisionPath(record.recordId(), record.revision());
        if (Files.exists(revisionPath)) {
            byte[] existing = Files.readAllBytes(revisionPath);
            if (Arrays.equals(existing, record.encoded())) {
                return SaveResult.DUPLICATE;
            }
            return SaveResult.CORRUPT;
        }
        Head current = readHead(record.recordId());
        if (current == null) {
            if (expectedBase != null) {
                return SaveResult.STALE_BASE;
            }
            if (!extendsChain(null, record)) {
                return SaveResult.CONFLICT;
            }
        } else {
            if (Arrays.equals(current.digest(), record.digest())) {
                return SaveResult.DUPLICATE;
            }
            if (!current.equals(expectedBase)) {
                return SaveResult.STALE_BASE;
            }
            if (!extendsChain(current, record)) {
                return SaveResult.CONFLICT;
            }
        }
        if (record.revision() > MAX_REVISIONS_PER_RECORD) {
            return SaveResult.REVISION_LIMIT;
        }
        atomicWrite(revisionPath, record.encoded());
        atomicWrite(headPath(record.recordId()),
                encodeHead(new Head(record.revision(), record.digest())));
        return SaveResult.APPLIED;
    }

    /**
     * Classifies and, when safe, applies a remote immutable revision. Divergent but authentic
     * revisions are quarantined without changing the local head. Only the exact next revision
     * extending the current digest is eligible for application.
     *
     * @param record authenticated candidate revision
     * @return deterministic remote classification
     * @throws IOException if validation or quarantine storage fails
     */
    public synchronized SaveResult applyRemote(DecisionRecord record) throws IOException {
        Objects.requireNonNull(record, "record");
        if (!isAuthentic(record)) {
            return SaveResult.CORRUPT;
        }
        Head current = readHead(record.recordId());
        if (current == null) {
            if (extendsChain(null, record)) {
                return save(record, null);
            }
            quarantine(record);
            return SaveResult.CONFLICT;
        }
        if (Arrays.equals(current.digest(), record.digest())) {
            return SaveResult.DUPLICATE;
        }
        if (record.revision() <= current.revision()) {
            quarantine(record);
            return record.revision() < current.revision() ? SaveResult.STALE_BASE : SaveResult.CONFLICT;
        }
        if (extendsChain(current, record)) {
            return save(record, current);
        }
        quarantine(record);
        return SaveResult.CONFLICT;
    }

    /**
     * Stores one valid divergent revision under the profile quarantine area.
     *
     * @param record valid same-project signed revision
     * @throws IOException if the candidate is invalid or cannot be stored
     */
    public synchronized void quarantine(DecisionRecord record) throws IOException {
        Objects.requireNonNull(record, "record");
        if (!projectId.equals(record.projectId())) {
            throw new IOException("project mismatch");
        }
        if (!signatureVerifies(record)) {
            throw new IOException("invalid remote signature");
        }
        Path directory = conflicts.resolve(record.recordId()
                .toString());
        Path target = directory.resolve(record.revision() + "-" + record.digestHex() + ".sdr");
        if (!Files.exists(target)) {
            atomicWrite(target, record.encoded());
        }
    }

    /**
     * Returns the current local head revision.
     *
     * @param recordId stable decision identity
     * @return current head or empty when no revision exists
     * @throws IOException if the head or revision is corrupt
     */
    public synchronized Optional<DecisionRecord> head(UUID recordId) throws IOException {
        Objects.requireNonNull(recordId, "record ID");
        Head head = readHead(recordId);
        return head == null ? Optional.empty() : Optional.of(readRevision(recordId, head.revision()));
    }

    /**
     * Returns the current local head pointer.
     *
     * @param recordId stable decision identity
     * @return head pointer or empty when no revision exists
     * @throws IOException if the head is corrupt
     */
    public synchronized Optional<Head> headState(UUID recordId) throws IOException {
        return Optional.ofNullable(readHead(Objects.requireNonNull(recordId, "record ID")));
    }

    /**
     * Reads a bounded snapshot of fully validated current decision heads. Temporary files, conflicts,
     * orphan revisions, and stale head pointers are not returned. Any invalid state fails the
     * complete snapshot.
     *
     * @param maxHeads maximum number of head entries to scan
     * @return deterministic record snapshot ordered by record identity
     * @throws IOException if a head, revision chain, or bound is invalid
     */
    public synchronized java.util.List<DecisionRecord> verifiedHeads(int maxHeads)
            throws IOException {
        if (maxHeads <= 0 || maxHeads > MAX_HEAD_SNAPSHOT) {
            throw new IllegalArgumentException("invalid head bound");
        }
        java.util.List<Path> files;
        try (var stream = Files.list(heads)) {
            files = stream.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName()
                            .toString()
                            .endsWith(".head"))
                    .sorted(Comparator.comparing(path -> path.getFileName()
                            .toString()))
                    .toList();
        }
        if (files.size() > maxHeads) {
            throw new IOException("head scan exceeds bound");
        }
        java.util.List<DecisionRecord> result = new java.util.ArrayList<>(files.size());
        for (Path file : files) {
            UUID recordId = parseHeadName(file);
            Head head = readHead(recordId);
            if (head == null) {
                throw new IOException("missing decision head");
            }
            result.add(validateCurrentChain(recordId, head));
        }
        return result.stream()
                .sorted(Comparator.comparing(record -> record.recordId()
                        .toString()))
                .toList();
    }

    @SuppressWarnings("DataFlowIssue")
    private void recover() throws IOException {
        try (var recordDirs = Files.list(decisions)) {
            for (Path recordDir : recordDirs.filter(Files::isDirectory)
                    .toList()) {
                UUID recordId;
                try {
                    recordId = UUID.fromString(recordDir.getFileName()
                            .toString());
                } catch (IllegalArgumentException exception) {
                    throw new IOException("invalid decision directory", exception);
                }
                Map<Long, DecisionRecord> revisions = new HashMap<>();
                try (var files = Files.list(recordDir)) {
                    for (Path file : files.filter(path -> path.getFileName()
                                    .toString()
                                    .endsWith(".sdr"))
                            .toList()) {
                        DecisionRecord record = readRevisionFile(file);
                        long fileRevision = parseRevisionName(file);
                        if (fileRevision != record.revision()) {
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
                if (revisions.isEmpty()) {
                    continue;
                }
                Head recovered = null;
                for (DecisionRecord record : revisions.values()
                        .stream()
                        .sorted(Comparator.comparingLong(DecisionRecord::revision))
                        .toList()) {
                    if (!extendsChain(recovered, record)) {
                        throw new IOException("broken revision chain");
                    }
                    recovered = tipOf(record);
                }
                Head existing = readHead(recordId);
                if (!recovered.equals(existing)) {
                    atomicWrite(headPath(recordId), encodeHead(recovered));
                }
            }
        }
    }

    private DecisionRecord validateCurrentChain(UUID recordId, Head head) throws IOException {
        Path directory = decisions.resolve(recordId.toString());
        if (!Files.isDirectory(directory)) {
            throw new IOException("missing decision revisions");
        }
        java.util.List<Path> files;
        try (var stream = Files.list(directory)) {
            files = stream.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName()
                            .toString()
                            .endsWith(".sdr"))
                    .sorted(Comparator.comparingLong(DecisionStore::revisionNumber))
                    .toList();
        }
        if (files.isEmpty() || files.size() > MAX_REVISIONS_PER_RECORD) {
            throw new IOException("decision revision bound is invalid");
        }
        DecisionRecord previous = null;
        Head tip = null;
        for (Path file : files) {
            DecisionRecord record = readRevisionFile(file);
            long revision = parseRevisionName(file);
            if (revision != record.revision() || !recordId.equals(record.recordId())
                    || !projectId.equals(record.projectId())) {
                throw new IOException("decision identity is invalid");
            }
            if (!signatureVerifies(record)) {
                throw new IOException("decision signature is invalid");
            }
            if (!extendsChain(tip, record)) {
                throw new IOException("decision chain is invalid");
            }
            tip = tipOf(record);
            previous = record;
        }
        if (!tip.equals(head)) {
            throw new IOException("decision head is stale");
        }
        return previous;
    }

    /**
     * Reads and verifies a single decision record revision.
     *
     * @param recordId decision record identifier
     * @param revision revision version number
     * @return validated decision record
     * @throws IOException if revision file is missing, corrupt, or has invalid signature
     */
    public DecisionRecord readRevision(UUID recordId, long revision) throws IOException {
        Path path = revisionPath(recordId, revision);
        DecisionRecord record = readRevisionFile(path);
        if (record.revision() != revision || !projectId.equals(record.projectId())
                || !recordId.equals(record.recordId())) {
            throw new IOException("revision identity mismatch");
        }
        if (!signatureVerifies(record)) {
            throw new IOException("invalid revision signature");
        }
        return record;
    }

    private Head readHead(UUID recordId) throws IOException {
        Path path = headPath(recordId);
        if (!Files.exists(path)) {
            return null;
        }
        byte[] bytes = Files.readAllBytes(path);
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (input.readInt() != HEAD_MAGIC || input.readUnsignedByte() != HEAD_VERSION) {
                throw new IOException("corrupt head");
            }
            long revision = input.readLong();
            if (revision <= 0) {
                throw new IOException("corrupt head");
            }
            byte[] digest = input.readNBytes(32);
            if (digest.length != 32 || input.available() != 0) {
                throw new IOException("corrupt head");
            }
            return new Head(revision, digest);
        } catch (RuntimeException exception) {
            throw new IOException("corrupt head", exception);
        }
    }

    /**
     * Counts record directories whose chain cannot be trusted: unparsable name, missing head, an
     * unreadable or unverifiable revision from 1 to the head, a broken link, or a head digest that is
     * not the last revision's. Revisions beyond the head are not examined, and an unlistable store
     * counts as one more.
     *
     * @return number of corrupt record directories
     */
    public synchronized int corruptRecordCount() {
        int corrupt = 0;
        if (!Files.isDirectory(decisions)) {
            return corrupt;
        }
        try (var recordDirs = Files.list(decisions)) {
            for (Path recordDir : recordDirs.filter(Files::isDirectory)
                    .toList()) {
                if (!chainIsIntact(recordDir)) {
                    corrupt++;
                }
            }
        } catch (IOException exception) {
            corrupt++;
        }
        return corrupt;
    }

    private boolean chainIsIntact(Path recordDir) {
        try {
            UUID recordId = UUID.fromString(recordDir.getFileName()
                    .toString());
            Head head = readHead(recordId);
            if (head == null) {
                return false;
            }
            Head tip = null;
            for (long revision = 1; revision <= head.revision(); revision++) {
                DecisionRecord record = readRevision(recordId, revision);
                if (!extendsChain(tip, record)) {
                    return false;
                }
                tip = tipOf(record);
            }
            return head.equals(tip);
        } catch (IOException | RuntimeException exception) {
            return false;
        }
    }

    private Path revisionPath(UUID recordId, long revision) {
        return decisions.resolve(recordId.toString())
                .resolve(revision + ".sdr");
    }

    private Path headPath(UUID recordId) {
        return heads.resolve(recordId + ".head");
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
         * The candidate would extend the chain past {@link #MAX_REVISIONS_PER_RECORD}, which the store
         * refuses to read back.
         */
        REVISION_LIMIT
    }

    /**
     * Immutable local head pointer.
     */
    public static final class Head {

        private final long revision;
        private final byte[] digest;

        private Head(long revision, byte[] digest) {
            if (revision <= 0 || digest.length != 32) {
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

        @Override
        public boolean equals(Object other) {
            return other instanceof Head value && revision == value.revision && Arrays.equals(digest,
                    value.digest);
        }

        @Override
        public int hashCode() {
            return Objects.hash(revision, Arrays.hashCode(digest));
        }
    }
}
