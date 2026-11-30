package org.synesis.workspace.lifecycle;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.synesis.workspace.infrastructure.digest.Sha256;
import org.synesis.workspace.lifecycle.process.GitProcessRunner;
import org.synesis.workspace.lifecycle.process.SemanticIndexFingerprint;

/**
 * Performs the local managed-baseline transaction without mutating unrelated user work. The transaction builds
 * commits from a private Git index, then synchronizes the real index only after a semantic concurrency check.
 *
 * <p>Every phase is made durable in the journal before the next step runs, under an OS lock on the administrative
 * root. A transaction interrupted before its ref advanced is rolled back on recovery, only over managed files whose
 * content still matches the journal; one interrupted after that is completed, unless the real index changed
 * semantically, in which case recovery stops at {@link Phase#CONTROL_INDEX_RECOVERY_REQUIRED} rather than overwrite
 * staged work.</p>
 */
public final class ManagedBaselineTransactionService {

    // region Constants

    /**
     * Head and parent value recorded for a repository without commits.
     */
    private static final String UNBORN = "UNBORN";

    /**
     * Message of the lock failure that means another transaction holds the repository.
     */
    private static final String BUSY = "BASELINE_TRANSACTION_BUSY";

    /**
     * File name of the transaction lock under the administrative root.
     */
    private static final String LOCK_FILE = "baseline.transaction.lock";

    // region Fields

    /**
     * Resolves the repository's administrative state.
     */
    private final AdministrativeStateLocator locator;

    /**
     * Classifies checkout content and transaction ownership.
     */
    private final ManagedPathPolicy pathPolicy;

    /**
     * Crash-recovery observer called after each durable phase, or {@code null}.
     */
    private final PhaseHook phaseHook;

    // region Constructors

    /**
     * Creates a service rooted at the host's Synesis state directory.
     */
    public ManagedBaselineTransactionService() {
        this(new AdministrativeStateLocator(), new ManagedPathPolicy(), null);
    }

    /**
     * Creates a service with explicit local-state and path-policy dependencies.
     *
     * @param locator    administrative state locator
     * @param pathPolicy managed path policy
     */
    public ManagedBaselineTransactionService(AdministrativeStateLocator locator, ManagedPathPolicy pathPolicy) {
        this(locator, pathPolicy, null);
    }

    /**
     * Creates a service with an optional deterministic phase observer.
     *
     * <p>The observer is intended for crash-recovery verification and must not mutate the repository. Throwing from it
     * simulates process loss after the corresponding durable journal phase.</p>
     *
     * @param locator    administrative state locator
     * @param pathPolicy managed path policy
     * @param phaseHook  phase observer used by tests or diagnostics, or {@code null} to disable it
     */
    public ManagedBaselineTransactionService(AdministrativeStateLocator locator, ManagedPathPolicy pathPolicy, PhaseHook phaseHook) {
        this.locator = Objects.requireNonNull(locator, "locator");
        this.pathPolicy = Objects.requireNonNull(pathPolicy, "pathPolicy");
        this.phaseHook = phaseHook;
    }

    // region Public methods

    /**
     * Executes a fresh managed-baseline transaction.
     *
     * @param repositoryRoot repository worktree
     * @param managedFiles   managed repository-relative files and their expected bytes
     * @return durable transaction result
     * @throws BaselineFailure when safety validation or synchronization fails
     */
    public Result prepare(Path repositoryRoot, Map<String, byte[]> managedFiles) throws BaselineFailure {
        var root = normalize(repositoryRoot);
        if (managedFiles == null || managedFiles.isEmpty()) {
            throw new BaselineFailure("MANAGED_FILES_REQUIRED", "At least one managed file is required");
        }

        ProjectLock transactionLock = null;
        try {
            var resolution = locator.resolve(root);
            transactionLock = ProjectLock.acquire(resolution.administrativeRoot());
            return prepareLocked(root, resolution, managedFiles);
        } catch (BaselineFailure failure) {
            throw failure;
        } catch (Exception failure) {
            throw wrap(failure, "BASELINE_TRANSACTION_FAILED", failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage());
        } finally {
            if (transactionLock != null) {
                transactionLock.close();
            }
        }
    }

    /**
     * Loads a durable transaction journal.
     *
     * @param repositoryRoot repository worktree
     * @param transactionId  transaction identity
     * @return durable journal projection
     * @throws BaselineFailure when the journal is absent or malformed
     */
    public Journal journal(Path repositoryRoot, String transactionId) throws BaselineFailure {
        try {
            return BaselineJournalStore.read(locator.resolve(normalize(repositoryRoot)), transactionId);
        } catch (BaselineFailure failure) {
            throw failure;
        } catch (Exception failure) {
            throw new BaselineFailure("BASELINE_JOURNAL_UNAVAILABLE", failure.getMessage(), failure);
        }
    }

    // region Package methods

    /**
     * Recovers a transaction after process loss without creating another commit.
     *
     * @param repositoryRoot repository worktree
     * @param transactionId  transaction identity
     * @return recovered result
     * @throws BaselineFailure when recovery cannot prove safe synchronization
     */
    Result recover(Path repositoryRoot, String transactionId) throws BaselineFailure {
        ProjectLock transactionLock = null;
        try {
            var root = normalize(repositoryRoot);
            var resolution = locator.resolve(root);
            transactionLock = ProjectLock.acquire(resolution.administrativeRoot());
            return recoverLocked(root, resolution, BaselineJournalStore.read(resolution, transactionId));
        } catch (BaselineFailure failure) {
            throw failure;
        } catch (Exception failure) {
            throw wrap(failure, "BASELINE_RECOVERY_FAILED", failure.getMessage());
        } finally {
            if (transactionLock != null) {
                transactionLock.close();
            }
        }
    }

    // region Transaction

    /**
     * Runs the transaction phases while the lock is held.
     *
     * @param root         repository root
     * @param resolution   administrative state
     * @param managedFiles managed files and their bytes
     * @return completed result
     * @throws IOException     if Git or the journal fails
     * @throws BaselineFailure if a safety check fails
     */
    private Result prepareLocked(Path root, AdministrativeStateLocator.Resolution resolution, Map<String, byte[]> managedFiles) throws IOException, BaselineFailure {
        var initial = pathPolicy.inspect(root);
        if (initial.blocked()) {
            throw new BaselineFailure("CONTROL_CHECKOUT_DIRTY", blockingPaths(initial));
        }

        var originalIndex = SemanticIndexFingerprint.capture(root);
        var head = GitProcessRunner.runOptional(root, "rev-parse", "--verify", "HEAD");
        var originalHead = head.isBlank() ? UNBORN : head;
        var transactionId = "txn_" + UUID.randomUUID().toString().replace("-", "");
        var normalizedFiles = new LinkedHashMap<String, byte[]>();
        var states = new LinkedHashMap<String, String>();
        var expected = new LinkedHashMap<String, String>();
        var absent = new ArrayList<String>();
        for (var entry : managedFiles.entrySet()) {
            var path = normalizeRelative(entry.getKey());
            var content = Objects.requireNonNull(entry.getValue(), "managed file bytes").clone();
            if (normalizedFiles.put(path, content) != null) {
                throw new BaselineFailure("DUPLICATE_MANAGED_PATH", path);
            }

            if (Files.isSymbolicLink(root.resolve(path))) {
                throw new BaselineFailure("MANAGED_PATH_PROVENANCE_MISMATCH", path);
            }

            var state = pathPolicy.classify(root, path);
            states.put(path, state.name());
            if (state == ManagedPathPolicy.StartState.UNTRACKED || state == ManagedPathPolicy.StartState.IGNORED) {
                throw new BaselineFailure("MANAGED_PATH_PREEXISTS", path);
            }

            if (state == ManagedPathPolicy.StartState.ABSENT) {
                absent.add(path);
            }

            expected.put(path, Sha256.hex(content));
        }

        var conflict = conflictingJournal(resolution, states.keySet());
        if (conflict != null) {
            throw new BaselineFailure("BASELINE_TRANSACTION_CONFLICT", conflict);
        }

        var journal = new Journal(transactionId, resolution.repositoryIdentity(), originalHead, branchRef(root), Phase.PREPARED, originalIndex, originalIndex.rawIndexDigest(), "", "", "");
        journal = advance(resolution, journal.withManagedPaths(states, expected), Phase.PREPARED);
        writeManagedFiles(root, normalizedFiles);
        journal = advance(resolution, journal, Phase.FILES_WRITTEN);
        var ownership = new ManagedPathPolicy.TransactionOwnership(resolution.repositoryIdentity(), transactionId, absent, expected, states);
        requireOwnership(root, ownership);
        var commit = createAdministrativeCommit(root, originalHead, normalizedFiles.keySet(), transactionId);
        journal = advance(resolution, journal.withCommit(commit), Phase.COMMIT_CREATED);
        requireOwnership(root, ownership);
        advanceRef(root, journal.refName(), commit, originalHead);
        journal = advance(resolution, journal, Phase.REF_ADVANCED);
        synchronizeRealIndex(root, resolution, journal, originalIndex, commit);
        for (var phase : List.of(Phase.CONTROL_INDEX_SYNCHRONIZED, Phase.LOCAL_STATE_INITIALIZED, Phase.PROVIDERS_REFRESHED, Phase.COMPLETE)) {
            journal = advance(resolution, journal, phase);
        }

        return new Result(transactionId, journal.phase(), originalHead, commit, resolution.administrativeRoot(), List.of());
    }

    /**
     * Recovers one journaled transaction while the lock is held.
     *
     * @param root       repository root
     * @param resolution administrative state
     * @param journal    the transaction's journal
     * @return the terminal, rolled-back or recovered result
     * @throws IOException     if Git or the journal fails
     * @throws BaselineFailure if recovery cannot prove safety
     */
    private Result recoverLocked(Path root, AdministrativeStateLocator.Resolution resolution, Journal journal) throws IOException, BaselineFailure {
        if (journal.phase() == Phase.COMPLETE || journal.phase() == Phase.ROLLED_BACK) {
            return result(journal, resolution, List.of());
        }

        if (journal.phase() == Phase.CONTROL_INDEX_RECOVERY_REQUIRED) {
            throw new BaselineFailure("CONTROL_INDEX_RECOVERY_REQUIRED", journal.realIndexSyncFailure());
        }

        requireSameRepository(resolution, journal);
        if (journal.phase().ordinal() < Phase.REF_ADVANCED.ordinal()) {
            return result(rollbackPrepared(root, resolution, journal), resolution, List.of("ROLLED_BACK"));
        }

        requireOwnership(root, journal.ownership());
        if (!GitProcessRunner.run(root, "rev-parse", "--verify", "HEAD").equals(journal.commit())) {
            throw new BaselineFailure("CONTROL_REF_UNEXPECTED", "HEAD does not match the journaled administrative commit");
        }

        if (!synchronizedState(root, journal.commit())) {
            requireIndexUnchanged(resolution, journal, journal.originalIndex(), SemanticIndexFingerprint.capture(root));
            synchronizeRealIndex(root, resolution, journal, journal.originalIndex(), journal.commit());
        }

        return result(completeJournal(journal, resolution), resolution, List.of("RECOVERED"));
    }

    /**
     * Makes {@code phase} durable in the journal and only then lets the hook observe it, so a simulated process loss in
     * the hook always finds the phase on disk.
     *
     * @param resolution administrative state
     * @param journal    current journal
     * @param phase      phase reached
     * @return the journal at that phase
     * @throws IOException if the journal cannot be written
     */
    private Journal advance(AdministrativeStateLocator.Resolution resolution, Journal journal, Phase phase) throws IOException {
        var next = journal.withPhase(phase);
        BaselineJournalStore.write(resolution, next);
        if (phaseHook != null) {
            phaseHook.after(phase);
        }

        return next;
    }

    /**
     * Undoes a transaction whose ref never advanced: deletes the files it created and restores the tracked ones, each
     * only while its content is still what the transaction wrote.
     *
     * @param root       repository root
     * @param resolution administrative state
     * @param journal    the transaction's journal
     * @return the rolled-back journal
     * @throws IOException     if Git or the journal fails
     * @throws BaselineFailure if a file is no longer the transaction's or the rollback leaves other changes
     */
    private Journal rollbackPrepared(Path root, AdministrativeStateLocator.Resolution resolution, Journal journal) throws IOException, BaselineFailure {
        for (var entry : journal.managedPathStates().entrySet()) {
            var path = entry.getKey();
            var state = startState(path, entry.getValue());
            var target = root.resolve(path).normalize();
            if (Files.isSymbolicLink(target)) {
                throw new BaselineFailure("MANAGED_PATH_PROVENANCE_MISMATCH", path);
            }

            var expected = journal.expectedManagedDigests().get(path);
            if (state == ManagedPathPolicy.StartState.ABSENT) {
                if (Files.exists(target) && differsDigest(target, expected)) {
                    throw new BaselineFailure("MANAGED_PATH_PROVENANCE_MISMATCH", path);
                }

                Files.deleteIfExists(target);
            } else if (state == ManagedPathPolicy.StartState.TRACKED) {
                if (!Files.isRegularFile(target) || differsDigest(target, expected)) {
                    throw new BaselineFailure("MANAGED_PATH_PROVENANCE_MISMATCH", path);
                }

                if (UNBORN.equals(journal.originalHead())) {
                    throw new BaselineFailure("BASELINE_JOURNAL_INVALID", "tracked path in unborn transaction");
                }

                GitProcessRunner.run(root, "restore", "--source", journal.originalHead(), "--staged", "--worktree", "--", path);
            }
        }

        if (!GitProcessRunner.run(root, "status", "--porcelain").isBlank()) {
            throw new BaselineFailure("CONTROL_CHECKOUT_NOT_CLEAN", "rollback left unrelated control content");
        }

        var rolledBack = journal.withPhase(Phase.ROLLED_BACK);
        BaselineJournalStore.write(resolution, rolledBack);
        return rolledBack;
    }

    /**
     * Writes each phase after the journal's own up to {@link Phase#COMPLETE}, so recovery leaves the same phase trail a
     * normal run does.
     *
     * @param journal    current journal
     * @param resolution administrative state
     * @return the complete journal
     * @throws IOException if the journal cannot be written
     */
    private Journal completeJournal(Journal journal, AdministrativeStateLocator.Resolution resolution) throws IOException {
        var complete = journal;
        for (var phase : List.of(Phase.CONTROL_INDEX_SYNCHRONIZED, Phase.LOCAL_STATE_INITIALIZED, Phase.PROVIDERS_REFRESHED, Phase.COMPLETE)) {
            if (complete.phase().ordinal() < phase.ordinal()) {
                complete = complete.withPhase(phase);
                BaselineJournalStore.write(resolution, complete);
            }
        }

        return complete;
    }

    // region Real index

    /**
     * Tells whether the real index already holds the commit's tree and the checkout is clean.
     *
     * @param root   repository root
     * @param commit administrative commit
     * @return whether synchronization already happened
     * @throws IOException if Git fails
     */
    private boolean synchronizedState(Path root, String commit) throws IOException {
        var expectedTree = GitProcessRunner.run(root, "rev-parse", commit + "^{tree}");
        return expectedTree.equals(SemanticIndexFingerprint.indexTreeId(root)) && GitProcessRunner.run(root, "status", "--porcelain").isBlank();
    }

    /**
     * Moves the real index to the administrative commit, after proving ownership of the managed files and that the
     * index holds no staged work since the transaction started.
     *
     * @param root       repository root
     * @param resolution administrative state
     * @param journal    current journal
     * @param original   index fingerprint at transaction start
     * @param commit     administrative commit
     * @throws IOException     if Git or the journal fails
     * @throws BaselineFailure if a check fails; an index failure is journaled first
     */
    private void synchronizeRealIndex(Path root, AdministrativeStateLocator.Resolution resolution, Journal journal, SemanticIndexFingerprint.Fingerprint original, String commit) throws IOException, BaselineFailure {
        requireSameRepository(resolution, journal);
        requireOwnership(root, journal.ownership());
        requireIndexUnchanged(resolution, journal, original, SemanticIndexFingerprint.capture(root));
        GitProcessRunner.run(root, "reset", "--mixed", commit);
        var expectedTree = GitProcessRunner.run(root, "rev-parse", commit + "^{tree}");
        if (!expectedTree.equals(SemanticIndexFingerprint.indexTreeId(root))) {
            throw recoveryRequired(resolution, journal, "INDEX_TREE_MISMATCH");
        }

        requireManagedWorktreeBlobs(root, commit);
        if (!GitProcessRunner.run(root, "status", "--porcelain").isBlank()) {
            throw new BaselineFailure("CONTROL_CHECKOUT_NOT_CLEAN", "managed baseline left Git status dirty");
        }
    }

    /**
     * Fails, journaling the need for manual recovery, when the index changed semantically or its mode changed.
     *
     * @param resolution administrative state
     * @param journal    current journal
     * @param original   index fingerprint at transaction start
     * @param current    index fingerprint now
     * @throws IOException     if the journal cannot be written
     * @throws BaselineFailure {@code CONTROL_INDEX_RECOVERY_REQUIRED} when the index cannot be overwritten safely
     */
    private static void requireIndexUnchanged(AdministrativeStateLocator.Resolution resolution, Journal journal, SemanticIndexFingerprint.Fingerprint original, SemanticIndexFingerprint.Fingerprint current) throws IOException, BaselineFailure {
        var comparison = SemanticIndexFingerprint.compare(original, current);
        if (comparison == SemanticIndexFingerprint.Comparison.SEMANTIC_STATE_CHANGED || comparison == SemanticIndexFingerprint.Comparison.INDEX_EXTENSION_UNSUPPORTED) {
            throw recoveryRequired(resolution, journal, comparison.name());
        }
    }

    /**
     * Journals {@link Phase#CONTROL_INDEX_RECOVERY_REQUIRED} with its reason and returns the matching failure.
     *
     * @param resolution administrative state
     * @param journal    current journal
     * @param reason     diagnostic code
     * @return the failure to throw
     * @throws IOException if the journal cannot be written
     */
    private static BaselineFailure recoveryRequired(AdministrativeStateLocator.Resolution resolution, Journal journal, String reason) throws IOException {
        BaselineJournalStore.write(resolution, journal.withPhase(Phase.CONTROL_INDEX_RECOVERY_REQUIRED).withIndexFailure(reason));
        return new BaselineFailure("CONTROL_INDEX_RECOVERY_REQUIRED", reason);
    }

    /**
     * Confirms each committed managed file on disk hashes to the blob the administrative commit recorded, asking Git
     * once for the committed blobs and once for the worktree hashes.
     *
     * @param root   repository root
     * @param commit administrative commit
     * @throws IOException     if Git fails
     * @throws BaselineFailure {@code MANAGED_WORKTREE_BLOB_MISMATCH} for a file whose content differs
     */
    private void requireManagedWorktreeBlobs(Path root, String commit) throws IOException, BaselineFailure {
        var listing = new ArrayList<>(List.of("ls-tree", "-r", "--full-tree", "-z", commit, "--"));
        listing.addAll(pathPolicy.managedPaths());
        var committed = new LinkedHashMap<String, String>();
        for (var entry : GitProcessRunner.run(root, listing.toArray(String[]::new)).split("\\u0000")) {
            var tab = entry.indexOf('\t');
            if (tab < 0) {
                continue;
            }

            var path = entry.substring(tab + 1);
            if (Files.isRegularFile(root.resolve(path))) {
                committed.put(path, entry.substring(0, tab).split("\\s+")[2]);
            }
        }

        if (committed.isEmpty()) {
            return;
        }

        var hashing = new ArrayList<>(List.of("hash-object", "--"));
        hashing.addAll(committed.keySet());
        var actual = GitProcessRunner.run(root, hashing.toArray(String[]::new)).split("\\R");
        var index = 0;
        for (var expected : committed.entrySet()) {
            if (index >= actual.length || !expected.getValue().equals(actual[index++].trim())) {
                throw new BaselineFailure("MANAGED_WORKTREE_BLOB_MISMATCH", expected.getKey());
            }
        }
    }

    // region Checks

    /**
     * Fails unless the journal belongs to the repository being worked on.
     *
     * @param resolution administrative state
     * @param journal    journal to check
     * @throws BaselineFailure {@code MANAGED_PATH_PROVENANCE_MISMATCH} for another repository's journal
     */
    private static void requireSameRepository(AdministrativeStateLocator.Resolution resolution, Journal journal) throws BaselineFailure {
        if (!resolution.repositoryIdentity().equals(journal.repositoryIdentity())) {
            throw new BaselineFailure("MANAGED_PATH_PROVENANCE_MISMATCH", "journal repository identity does not match");
        }
    }

    /**
     * Fails unless every change in the checkout is a managed file this transaction owns.
     *
     * @param root      repository root
     * @param ownership the transaction's ownership proof
     * @throws IOException     if Git fails
     * @throws BaselineFailure {@code MANAGED_PATH_PROVENANCE_MISMATCH} naming the first blocking path
     */
    private void requireOwnership(Path root, ManagedPathPolicy.TransactionOwnership ownership) throws IOException, BaselineFailure {
        var report = pathPolicy.inspect(root, Optional.of(ownership));
        if (report.blocked()) {
            throw new BaselineFailure("MANAGED_PATH_PROVENANCE_MISMATCH", blockingPaths(report));
        }
    }

    /**
     * Finds the first active journal that already reserves one of the paths.
     *
     * @param resolution administrative state
     * @param paths      paths this transaction manages
     * @return the first reserved path, or {@code null}
     * @throws IOException     if a journal cannot be read
     * @throws BaselineFailure if a journal is malformed
     */
    private String conflictingJournal(AdministrativeStateLocator.Resolution resolution, Set<String> paths) throws IOException, BaselineFailure {
        for (var id : BaselineJournalStore.transactionIds(resolution)) {
            var journal = BaselineJournalStore.read(resolution, id);
            if (journal.phase() == Phase.COMPLETE || journal.phase() == Phase.ROLLED_BACK) {
                continue;
            }

            for (var managed : journal.managedPathStates().keySet()) {
                if (paths.contains(managed)) {
                    return managed;
                }
            }
        }

        return null;
    }

    // region Git and file helpers

    /**
     * Builds the administrative commit from a private index seeded with the parent's tree, so the real index is never
     * touched before the semantic check.
     *
     * @param root          repository root
     * @param parent        parent commit, or {@code UNBORN}
     * @param paths         managed paths to stage
     * @param transactionId transaction identity, named in the message
     * @return the new commit's identity
     * @throws IOException if Git fails
     */
    private static String createAdministrativeCommit(Path root, String parent, Set<String> paths, String transactionId) throws IOException {
        var index = Files.createTempFile("synesis-baseline-", ".index");
        // Git must create the index itself; an empty file is not a valid index
        Files.deleteIfExists(index);
        try {
            if (parent.equals(UNBORN)) {
                GitProcessRunner.runWithIndex(root, index, "read-tree", "--empty");
            } else {
                GitProcessRunner.runWithIndex(root, index, "read-tree", parent);
            }

            var add = new ArrayList<>(List.of("add", "-f", "-A", "--"));
            add.addAll(paths);
            GitProcessRunner.runWithIndex(root, index, add.toArray(String[]::new));
            var tree = GitProcessRunner.runWithIndex(root, index, "write-tree").trim();
            var commit = new ArrayList<>(List.of("commit-tree", tree));
            if (!parent.equals(UNBORN)) {
                commit.addAll(List.of("-p", parent));
            }

            commit.addAll(List.of("-m", "Synesis managed baseline " + transactionId));
            return GitProcessRunner.runWithIndex(root, index, commit.toArray(String[]::new)).trim();
        } finally {
            Files.deleteIfExists(index);
        }
    }

    /**
     * Advances the ref, guarded by its expected old value so a concurrent move fails instead of being overwritten.
     *
     * @param root     repository root
     * @param ref      ref to move
     * @param commit   new value
     * @param expected old value, or {@code UNBORN} for a ref that does not exist yet
     * @throws IOException if Git refuses the update
     */
    private static void advanceRef(Path root, String ref, String commit, String expected) throws IOException {
        if (expected.equals(UNBORN)) {
            GitProcessRunner.run(root, "update-ref", ref, commit);
        } else {
            GitProcessRunner.run(root, "update-ref", ref, commit, expected);
        }
    }

    /**
     * Writes each managed file through a temporary sibling and a move, so a crash leaves the old file or the new one.
     *
     * @param root  repository root
     * @param files managed files and their bytes
     * @throws IOException     if a file cannot be written
     * @throws BaselineFailure if a path is not a safe relative path
     */
    private static void writeManagedFiles(Path root, Map<String, byte[]> files) throws IOException, BaselineFailure {
        for (var entry : files.entrySet()) {
            var target = root.resolve(normalizeRelative(entry.getKey()));
            Files.createDirectories(target.getParent());
            var temporary = target.resolveSibling(target.getFileName() + ".synesis-tmp-" + UUID.randomUUID());
            Files.write(temporary, entry.getValue(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            try {
                try {
                    Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temporary, target);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
    }

    /**
     * Returns the symbolic ref HEAD names, or {@code HEAD} for a detached checkout.
     *
     * @param root repository root
     * @return ref name
     * @throws IOException if Git cannot be started
     */
    private static String branchRef(Path root) throws IOException {
        var ref = GitProcessRunner.runOptional(root, "symbolic-ref", "--quiet", "HEAD");
        return ref.isBlank() ? "HEAD" : ref;
    }

    /**
     * Tells whether a file is missing, not regular, or holds other content than the digest.
     *
     * @param path     file
     * @param expected expected SHA-256, or {@code null}
     * @return whether the file differs
     * @throws IOException if the file cannot be read
     */
    private static boolean differsDigest(Path path, String expected) throws IOException {
        return expected == null || !Files.isRegularFile(path) || !expected.equals(Sha256.hex(Files.readAllBytes(path)));
    }

    /**
     * Parses a journaled start state.
     *
     * @param path  path the state belongs to
     * @param value persisted state name
     * @return the state
     * @throws BaselineFailure {@code BASELINE_JOURNAL_INVALID} for an unknown name
     */
    private static ManagedPathPolicy.StartState startState(String path, String value) throws BaselineFailure {
        try {
            return ManagedPathPolicy.StartState.valueOf(value);
        } catch (IllegalArgumentException invalid) {
            throw new BaselineFailure("BASELINE_JOURNAL_INVALID", "unknown managed path state for " + path);
        }
    }

    /**
     * Names the first path that blocks the transaction.
     *
     * @param report inspection report
     * @return the path, or {@code unknown}
     */
    private static String blockingPaths(ManagedPathPolicy.Report report) {
        return report.findings().stream().filter(ManagedPathPolicy.Finding::blocksTransaction).map(ManagedPathPolicy.Finding::path).findFirst().orElse("unknown");
    }

    /**
     * Normalizes a managed path, refusing one that is blank, absolute, the root itself, or leaves the root.
     *
     * @param path repository-relative path
     * @return normalized path with forward slashes
     * @throws BaselineFailure {@code INVALID_MANAGED_PATH} for an unsafe path
     */
    private static String normalizeRelative(String path) throws BaselineFailure {
        if (path == null || path.isBlank()) {
            throw new BaselineFailure("INVALID_MANAGED_PATH", path);
        }

        var candidate = Path.of(path);
        if (candidate.isAbsolute()) {
            throw new BaselineFailure("INVALID_MANAGED_PATH", path);
        }

        var normalized = candidate.normalize();
        if (normalized.startsWith("..") || normalized.toString().equals(".")) {
            throw new BaselineFailure("INVALID_MANAGED_PATH", path);
        }

        return normalized.toString().replace('\\', '/');
    }

    /**
     * Normalizes the repository root.
     *
     * @param root repository root
     * @return absolute normalized root
     */
    private static Path normalize(Path root) {
        return Objects.requireNonNull(root, "repositoryRoot").toAbsolutePath().normalize();
    }

    /**
     * Builds the result for a journal.
     *
     * @param journal     journal
     * @param resolution  administrative state
     * @param diagnostics diagnostic codes
     * @return the result
     */
    private static Result result(Journal journal, AdministrativeStateLocator.Resolution resolution, List<String> diagnostics) {
        return new Result(journal.transactionId(), journal.phase(), journal.originalHead(), journal.commit(), resolution.administrativeRoot(), diagnostics);
    }

    /**
     * Wraps an unexpected failure, keeping the lock contention code distinct.
     *
     * @param failure the failure
     * @param code    code for anything other than contention
     * @param message message for anything other than contention
     * @return the coded failure
     */
    private static BaselineFailure wrap(Exception failure, String code, String message) {
        if (BUSY.equals(failure.getMessage())) {
            return new BaselineFailure(BUSY, "Another baseline transaction owns the repository lock", failure);
        }

        return new BaselineFailure(code, message, failure);
    }

    // region Nested types

    /**
     * Baseline transaction phases.
     */
    public enum Phase {

        /**
         * Durable preparation marker.
         */
        PREPARED,

        /**
         * Managed files have been written and verified.
         */
        FILES_WRITTEN,

        /**
         * Administrative commit object has been created.
         */
        COMMIT_CREATED,

        /**
         * Control ref has advanced to the administrative commit.
         */
        REF_ADVANCED,

        /**
         * Real index has been synchronized to the commit.
         */
        CONTROL_INDEX_SYNCHRONIZED,

        /**
         * Local administrative state has been initialized.
         */
        LOCAL_STATE_INITIALIZED,

        /**
         * Provider refresh has completed.
         */
        PROVIDERS_REFRESHED,

        /**
         * Transaction is complete and recoverable state is stable.
         */
        COMPLETE,

        /**
         * Real-index recovery is required before authority can proceed.
         */
        CONTROL_INDEX_RECOVERY_REQUIRED,

        /**
         * Pre-ref transaction changes were safely rolled back.
         */
        ROLLED_BACK
    }

    /**
     * Observer invoked after each durable transaction phase is written.
     */
    @FunctionalInterface
    public interface PhaseHook {

        /**
         * Observes a durable phase.
         *
         * @param phase phase just persisted
         */
        void after(Phase phase);
    }

    /**
     * Owns the OS lock held while a managed baseline transaction is active.
     *
     * @param channel open lock file
     * @param lock    exclusive lock on it
     */
    private record ProjectLock(FileChannel channel, FileLock lock) implements AutoCloseable {

        /**
         * Takes the lock without waiting.
         *
         * @param administrativeRoot repository's administrative root
         * @return the held lock
         * @throws IOException {@code BASELINE_TRANSACTION_BUSY} when another transaction holds it, or an I/O failure
         */
        private static ProjectLock acquire(Path administrativeRoot) throws IOException {
            Files.createDirectories(administrativeRoot);
            var channel = FileChannel.open(administrativeRoot.resolve(LOCK_FILE), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try {
                var lock = channel.tryLock();
                if (lock == null) {
                    channel.close();
                    throw new IOException(BUSY);
                }

                return new ProjectLock(channel, lock);
            } catch (OverlappingFileLockException busy) {
                channel.close();
                throw new IOException(BUSY, busy);
            }
        }

        /**
         * Releases the lock and closes the file, ignoring failures the OS cleans up anyway.
         */
        @Override
        public void close() {
            try {
                lock.release();
            } catch (IOException ignored) {
                // The process is already leaving the transaction, and the OS releases the lock with the channel
            }

            try {
                channel.close();
            } catch (IOException ignored) {
                // The lock file is durable administrative state and stays
            }
        }
    }

    /**
     * Durable transaction result.
     *
     * @param transactionId      transaction identity
     * @param phase              terminal or observed phase
     * @param originalHead       original control HEAD or {@code UNBORN}
     * @param commit             administrative commit identity
     * @param administrativeRoot external administrative state root
     * @param diagnostics        safe diagnostic codes
     */
    public record Result(String transactionId, Phase phase, String originalHead, String commit, Path administrativeRoot, List<String> diagnostics) {

        /**
         * Copies diagnostics.
         */
        public Result {
            diagnostics = List.copyOf(diagnostics);
        }
    }

    /**
     * Durable baseline journal projection.
     *
     * @param transactionId           transaction identity
     * @param repositoryIdentity      canonical repository identity
     * @param originalHead            original control HEAD or {@code UNBORN}
     * @param refName                 control ref being advanced
     * @param phase                   durable transaction phase
     * @param originalIndex           original semantic index fingerprint
     * @param originalRealIndexDigest original physical index digest
     * @param expectedRealIndexDigest expected physical index digest
     * @param realIndexSyncStatus     real-index synchronization status
     * @param realIndexSyncFailure    synchronization failure diagnostic
     * @param commit                  administrative commit identity
     * @param managedPathStates       managed path states at transaction start
     * @param expectedManagedDigests  expected transaction content digests
     */
    public record Journal(String transactionId, String repositoryIdentity, String originalHead, String refName, Phase phase, SemanticIndexFingerprint.Fingerprint originalIndex, String originalRealIndexDigest,
                          String expectedRealIndexDigest, String realIndexSyncStatus, String realIndexSyncFailure, String commit, Map<String, String> managedPathStates, Map<String, String> expectedManagedDigests) {

        /**
         * Compatibility constructor for a journal that has no commit field.
         *
         * @param transactionId           transaction identity
         * @param repositoryIdentity      canonical repository identity
         * @param originalHead            original control HEAD
         * @param refName                 control ref
         * @param phase                   transaction phase
         * @param originalIndex           original index fingerprint
         * @param originalRealIndexDigest original physical index digest
         * @param expectedRealIndexDigest expected physical index digest
         * @param realIndexSyncStatus     synchronization status
         * @param realIndexSyncFailure    synchronization failure
         */
        public Journal(String transactionId, String repositoryIdentity, String originalHead, String refName, Phase phase, SemanticIndexFingerprint.Fingerprint originalIndex, String originalRealIndexDigest,
                       String expectedRealIndexDigest, String realIndexSyncStatus, String realIndexSyncFailure) {
            this(transactionId, repositoryIdentity, originalHead, refName, phase, originalIndex, originalRealIndexDigest, expectedRealIndexDigest, realIndexSyncStatus, realIndexSyncFailure, "", Map.of(), Map.of());
        }

        /**
         * Compatibility constructor for journals that predate managed-path provenance.
         *
         * @param transactionId           transaction identity
         * @param repositoryIdentity      canonical repository identity
         * @param originalHead            original control HEAD
         * @param refName                 control ref
         * @param phase                   transaction phase
         * @param originalIndex           original index fingerprint
         * @param originalRealIndexDigest original physical index digest
         * @param expectedRealIndexDigest expected physical index digest
         * @param realIndexSyncStatus     sync status
         * @param realIndexSyncFailure    sync failure
         * @param commit                  commit identity
         */
        public Journal(String transactionId, String repositoryIdentity, String originalHead, String refName, Phase phase, SemanticIndexFingerprint.Fingerprint originalIndex, String originalRealIndexDigest,
                       String expectedRealIndexDigest, String realIndexSyncStatus, String realIndexSyncFailure, String commit) {
            this(transactionId, repositoryIdentity, originalHead, refName, phase, originalIndex, originalRealIndexDigest, expectedRealIndexDigest, realIndexSyncStatus, realIndexSyncFailure, commit, Map.of(), Map.of());
        }

        /**
         * Validates required values and copies the maps.
         */
        public Journal {
            Objects.requireNonNull(transactionId, "transactionId");
            Objects.requireNonNull(repositoryIdentity, "repositoryIdentity");
            Objects.requireNonNull(originalHead, "originalHead");
            Objects.requireNonNull(refName, "refName");
            Objects.requireNonNull(phase, "phase");
            Objects.requireNonNull(originalIndex, "originalIndex");
            Objects.requireNonNull(originalRealIndexDigest, "originalRealIndexDigest");
            Objects.requireNonNull(expectedRealIndexDigest, "expectedRealIndexDigest");
            Objects.requireNonNull(realIndexSyncStatus, "realIndexSyncStatus");
            Objects.requireNonNull(realIndexSyncFailure, "realIndexSyncFailure");
            Objects.requireNonNull(commit, "commit");
            managedPathStates = Map.copyOf(Objects.requireNonNull(managedPathStates, "managedPathStates"));
            expectedManagedDigests = Map.copyOf(Objects.requireNonNull(expectedManagedDigests, "expectedManagedDigests"));
        }

        /**
         * Returns this journal at another phase.
         *
         * @param next phase
         * @return the copy
         */
        private Journal withPhase(Phase next) {
            return new Journal(transactionId, repositoryIdentity, originalHead, refName, next, originalIndex, originalRealIndexDigest, expectedRealIndexDigest, realIndexSyncStatus, realIndexSyncFailure, commit,
                    managedPathStates, expectedManagedDigests);
        }

        /**
         * Returns this journal with the administrative commit recorded.
         *
         * @param value commit identity
         * @return the copy
         */
        private Journal withCommit(String value) {
            return new Journal(transactionId, repositoryIdentity, originalHead, refName, phase, originalIndex, originalRealIndexDigest, expectedRealIndexDigest, realIndexSyncStatus, realIndexSyncFailure, value,
                    managedPathStates, expectedManagedDigests);
        }

        /**
         * Returns this journal marked as needing real-index recovery.
         *
         * @param value failure diagnostic
         * @return the copy
         */
        private Journal withIndexFailure(String value) {
            return new Journal(transactionId, repositoryIdentity, originalHead, refName, phase, originalIndex, originalRealIndexDigest, expectedRealIndexDigest, "RECOVERY_REQUIRED", value, commit,
                    managedPathStates, expectedManagedDigests);
        }

        /**
         * Returns this journal with the managed paths' start states and expected digests.
         *
         * @param states   start state by path
         * @param expected expected digest by path
         * @return the copy
         */
        private Journal withManagedPaths(Map<String, String> states, Map<String, String> expected) {
            return new Journal(transactionId, repositoryIdentity, originalHead, refName, phase, originalIndex, originalRealIndexDigest, expectedRealIndexDigest, realIndexSyncStatus, realIndexSyncFailure, commit,
                    states, expected);
        }

        /**
         * Rebuilds the ownership proof the journal records.
         *
         * @return ownership proof
         */
        private ManagedPathPolicy.TransactionOwnership ownership() {
            var absent = managedPathStates.entrySet().stream().filter(entry -> ManagedPathPolicy.StartState.ABSENT.name().equals(entry.getValue())).map(Map.Entry::getKey).toList();
            return new ManagedPathPolicy.TransactionOwnership(repositoryIdentity, transactionId, absent, expectedManagedDigests, managedPathStates);
        }
    }

    /**
     * Stable baseline failure with an actionable code.
     */
    public static final class BaselineFailure extends Exception {

        /**
         * Serialization version.
         */
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        /**
         * Stable machine-readable failure code.
         */
        private final String code;

        /**
         * Creates a coded failure.
         *
         * @param code    stable code
         * @param message diagnostic message
         */
        public BaselineFailure(String code, String message) {
            super(message);
            this.code = Objects.requireNonNull(code, "code");
        }

        /**
         * Creates a coded failure with a cause.
         *
         * @param code    stable code
         * @param message diagnostic message
         * @param cause   underlying cause
         */
        public BaselineFailure(String code, String message, Throwable cause) {
            super(message, cause);
            this.code = Objects.requireNonNull(code, "code");
        }

        /**
         * Returns the stable failure code.
         *
         * @return stable failure code
         */
        public String code() {
            return code;
        }
    }
}
