package org.synesis.workspace.lifecycle.cleanup.execution;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.lifecycle.AdministrativeStateLocator;
import org.synesis.workspace.lifecycle.ProjectAdministrativeLayout;
import org.synesis.workspace.lifecycle.cleanup.inventory.CleanupReason;
import org.synesis.workspace.lifecycle.cleanup.inventory.LifecyclePathVerifier;
import org.synesis.workspace.lifecycle.cleanup.inventory.LifecycleResourceType;
import org.synesis.workspace.lifecycle.cleanup.plan.CleanupClassification;
import org.synesis.workspace.lifecycle.cleanup.plan.CleanupPlanStore;
import org.synesis.workspace.lifecycle.cleanup.plan.PersistedCleanupPlanEntry;
import org.synesis.workspace.lifecycle.cleanup.plan.RetentionPolicy;
import org.synesis.workspace.lifecycle.command.ProjectCommandDiagnostics;
import org.synesis.workspace.lifecycle.process.GitProcessRunner;

/**
 * Execution engine for executing reviewed cleanup plans safely with strict precondition re-verification, lock guards,
 * execution journals, and entry isolation.
 *
 * <p>Every entry is re-verified at execution time, whatever the plan recorded: its path must still pass
 * {@link LifecyclePathVerifier}, a worktree must still be clean at the recorded HEAD, and a temporary file must still
 * be a plain file. A worktree is removed only through {@code git worktree remove} without {@code --force}, so Git
 * itself refuses a worktree with changes. An entry a previous run of the same plan completed is not run again.</p>
 *
 * @since 1.0
 */
public final class CleanupExecutionService {

    // region Fields

    /**
     * Locates the project, which must exist before anything runs.
     */
    private final ProjectApplicationService projectService;

    /**
     * Loads and verifies persisted plans.
     */
    private final CleanupPlanStore planStore;

    /**
     * Re-verifies each entry's path at execution time.
     */
    private final LifecyclePathVerifier pathVerifier;

    /**
     * Moves unlinked workspaces aside instead of deleting them.
     */
    private final LifecycleQuarantineService quarantineService;

    // region Constructors

    /**
     * Creates an execution service with default dependencies.
     */
    public CleanupExecutionService() {
        this(new ProjectApplicationService(), new CleanupPlanStore(), new LifecyclePathVerifier(), new RetentionPolicy(), new LifecycleQuarantineService());
    }

    /**
     * Creates an execution service with explicit dependencies.
     *
     * @param projectService    project application service
     * @param planStore         cleanup plan store
     * @param pathVerifier      path safety verifier
     * @param retentionPolicy   retention policy configuration
     * @param quarantineService quarantine service
     */
    CleanupExecutionService(ProjectApplicationService projectService, CleanupPlanStore planStore, LifecyclePathVerifier pathVerifier, RetentionPolicy retentionPolicy, LifecycleQuarantineService quarantineService) {
        this.projectService = Objects.requireNonNull(projectService, "projectService");
        this.planStore = Objects.requireNonNull(planStore, "planStore");
        this.pathVerifier = Objects.requireNonNull(pathVerifier, "pathVerifier");
        Objects.requireNonNull(retentionPolicy, "retentionPolicy");
        this.quarantineService = Objects.requireNonNull(quarantineService, "quarantineService");
    }

    // region Public methods

    /**
     * Executes a reviewed persisted cleanup plan by plan ID.
     *
     * @param controlRoot control project root path
     * @param planId      persisted plan ID
     * @return execution summary result
     * @throws ProjectApplicationService.ProjectApplicationException if project discovery fails
     * @throws IOException                                           if the command namespace is unsafe, or loading or lock acquisition fails
     */
    @SuppressWarnings("try")
    public CleanupExecutionSummary executePlan(Path controlRoot, String planId) throws ProjectApplicationService.ProjectApplicationException, IOException {
        Objects.requireNonNull(controlRoot, "controlRoot");
        Objects.requireNonNull(planId, "planId");

        var root = controlRoot.toAbsolutePath().normalize();
        projectService.locate(root);
        var commandNamespace = ProjectCommandDiagnostics.inspect(AdministrativeStateLocator.applicationStateRoot().resolve("commands"));
        if (commandNamespace.present() && (!commandNamespace.formatValid() || commandNamespace.newerObjectCount() > 0 || commandNamespace.corruptObjectCount() > 0)) {
            throw new IOException("COMMAND_NAMESPACE_UNSAFE_CLEANUP_BLOCKED");
        }

        try (var _ = CleanupExecutionLock.acquire(root, planId)) {
            var plan = planStore.load(root, planId);
            var executionId = "exec-" + UUID.randomUUID().toString().replace("-", "");
            var run = new Run(executionId, planId, new CleanupExecutionJournal(root, executionId));
            var previouslyCompleted = CleanupExecutionJournal.loadCompletedResourceIds(root, planId);
            for (var entry : plan.entries()) {
                var now = System.currentTimeMillis();
                if (previouslyCompleted.contains(entry.resourceId())) {
                    run.alreadyCompleted(entry, now);
                    continue;
                }

                var blocked = verifyPreconditions(root, entry);
                if (blocked != null) {
                    run.record(entry, now, blocked);
                    continue;
                }

                run.journalOnly(entry, now, new Outcome(CleanupEntryExecutionState.PRECONDITION_VERIFIED, "precondition_verified", "Preconditions re-verified safe", 0L));
                run.record(entry, now, execute(root, entry));
            }

            return new CleanupExecutionSummary(planId,
                    executionId,
                    plan.entries().size(),
                    run.completedCount,
                    run.alreadyCompletedCount,
                    run.skippedStaleCount,
                    run.skippedUnsafeCount,
                    run.failedCount,
                    run.bytesReclaimed,
                    run.status(),
                    Collections.unmodifiableList(run.records));
        }
    }

    // region Preconditions

    /**
     * Re-verifies at execution time what the plan assumed.
     *
     * @param root  control root
     * @param entry plan entry
     * @return the reason the entry must not run, or {@code null} when it may
     */
    private Outcome verifyPreconditions(Path root, PersistedCleanupPlanEntry entry) {
        if (!entry.eligible() || entry.classification() != CleanupClassification.CLEANUP_ELIGIBLE) {
            return Outcome.skippedUnsafe(CleanupReason.CLEANUP_RESOURCE_RECOVERABLE, "Entry is not classified as CLEANUP_ELIGIBLE");
        }

        if (!isWorktree(entry) && !isTempFile(entry) && !isOrphanDir(entry)) {
            return Outcome.skippedUnsafe(CleanupReason.CLEANUP_REQUIRES_HUMAN_REVIEW, "Resource type is report-only and cannot be executed in Slice 2");
        }

        var path = resolvePath(entry);
        if (path == null || !pathVerifier.verifyPath(root, path).safe() || !Files.exists(path)) {
            return Outcome.skippedStale(CleanupReason.CLEANUP_PLAN_STALE, "Path safety or existence check failed at execution time");
        }

        if (isWorktree(entry)) {
            return verifyWorktree(path, entry);
        }

        if (isTempFile(entry) && (!Files.isRegularFile(path) || Files.isSymbolicLink(path))) {
            return Outcome.skippedStale(CleanupReason.CLEANUP_PATH_IDENTITY_CHANGED, "Target is not a plain regular file");
        }

        return null;
    }

    /**
     * Checks a worktree is still a clean checkout at the HEAD the plan recorded.
     *
     * @param path  worktree
     * @param entry plan entry
     * @return the reason it must not be removed, or {@code null}
     */
    private static Outcome verifyWorktree(Path path, PersistedCleanupPlanEntry entry) {
        if (!Files.isDirectory(path) || !Files.exists(path.resolve(".git"))) {
            return Outcome.skippedStale(CleanupReason.CLEANUP_REGISTRATION_CHANGED, "Worktree directory or .git is missing");
        }

        try {
            if (!git(path, "status", "--porcelain").isBlank()) {
                return Outcome.skippedStale(CleanupReason.CLEANUP_RESOURCE_DIRTY, "Worktree contains uncommitted changes at execution time");
            }
        } catch (Exception ex) {
            return Outcome.skippedStale(CleanupReason.CLEANUP_GIT_IDENTITY_CHANGED, "Git status check failed: " + ex.getMessage());
        }

        try {
            var currentHead = git(path, "rev-parse", "HEAD");
            if (!currentHead.equalsIgnoreCase(entry.fingerprint().gitHead())) {
                return Outcome.skippedStale(CleanupReason.CLEANUP_HEAD_CHANGED, "Git HEAD changed from " + entry.fingerprint().gitHead() + " to " + currentHead);
            }
        } catch (Exception ex) {
            return Outcome.skippedStale(CleanupReason.CLEANUP_HEAD_CHANGED, "Git rev-parse HEAD failed");
        }

        return null;
    }

    // region Execution

    /**
     * Runs one verified entry: removes a worktree, deletes a temporary file, or quarantines an unlinked workspace.
     *
     * @param root  control root
     * @param entry plan entry
     * @return the outcome
     */
    private Outcome execute(Path root, PersistedCleanupPlanEntry entry) {
        var path = resolvePath(entry);
        try {
            if (isWorktree(entry)) {
                return removeWorktree(root, path, entry);
            }

            if (isTempFile(entry)) {
                return deleteTemporaryFile(root, path, entry);
            }

            var quarantineId = quarantineService.quarantineResource(root, entry);
            return Outcome.completed(CleanupReason.CLEANUP_QUARANTINE_COMPLETED.code(), "Orphan resource quarantined under " + quarantineId, entry.estimatedBytes());
        } catch (Exception failure) {
            return Outcome.failed(CleanupReason.CLEANUP_REQUIRES_HUMAN_REVIEW, "Execution operation failed: " + failure.getMessage());
        }
    }

    /**
     * Removes a worktree through Git, never with {@code --force}, and checks Git no longer lists it.
     *
     * @param root  control root
     * @param path  worktree
     * @param entry plan entry
     * @return the outcome
     * @throws IOException if Git refuses the removal
     */
    private static Outcome removeWorktree(Path root, Path path, PersistedCleanupPlanEntry entry) throws IOException {
        git(root, "worktree", "remove", path.toString());
        if (isGitWorktreeRegistered(root, path)) {
            return Outcome.failed(CleanupReason.CLEANUP_POSTCONDITION_FAILED, "Worktree removal postcondition failed: registration still present");
        }

        return Outcome.completed("worktree_removed", "Git worktree removed successfully", entry.estimatedBytes());
    }

    /**
     * Deletes a temporary file, then its folder when that is left empty and still a folder of its own inside the
     * workspace root.
     *
     * @param root  control root
     * @param path  temporary file
     * @param entry plan entry
     * @return the outcome
     * @throws IOException if the file cannot be deleted
     */
    private static Outcome deleteTemporaryFile(Path root, Path path, PersistedCleanupPlanEntry entry) throws IOException {
        Files.delete(path);
        if (Files.exists(path)) {
            return Outcome.failed(CleanupReason.CLEANUP_EXACT_DELETE_FAILED, "File deletion failed: file still exists");
        }

        var parent = path.getParent();
        var workspaceRoot = ProjectAdministrativeLayout.workspaceRoot(root);
        // An empty workspace root used to be deleted along with its last temporary file
        if (parent != null && !parent.equals(root) && parent.startsWith(workspaceRoot) && !parent.equals(workspaceRoot) && Files.isDirectory(parent)) {
            try (var stream = Files.list(parent)) {
                if (stream.findAny().isEmpty()) {
                    Files.delete(parent);
                }
            } catch (Exception ignored) {
                // The file is gone, which is the entry's whole result; an emptied folder that stays is harmless
            }
        }

        return Outcome.completed("file_deleted", "Temporary file deleted successfully", entry.estimatedBytes());
    }

    // region Entry helpers

    /**
     * Tells whether Git still lists a worktree.
     *
     * @param controlRoot  control root
     * @param worktreePath worktree
     * @return whether it is registered; a failed listing answers no
     */
    private static boolean isGitWorktreeRegistered(Path controlRoot, Path worktreePath) {
        try {
            var target = worktreePath.toAbsolutePath().normalize().toString();
            return git(controlRoot, "worktree", "list", "--porcelain").lines()
                    .filter(line -> line.startsWith("worktree "))
                    .anyMatch(line -> Path.of(line.substring("worktree ".length()).trim()).toAbsolutePath().normalize().toString().equals(target));
        } catch (Exception ex) {
            return false;
        }
    }

    /**
     * Runs a required Git command.
     *
     * @param workdir directory
     * @param args    arguments
     * @return trimmed output
     * @throws IOException if Git fails
     */
    private static String git(Path workdir, String... args) throws IOException {
        return GitProcessRunner.run(workdir, args).trim();
    }

    /**
     * Tells whether an entry is a worker, validation or integration worktree.
     *
     * @param entry plan entry
     * @return whether it is a worktree
     */
    private static boolean isWorktree(PersistedCleanupPlanEntry entry) {
        return entry.resourceType() == LifecycleResourceType.WORKER_WORKTREE || entry.resourceType() == LifecycleResourceType.VALIDATION_WORKTREE
                || entry.resourceType() == LifecycleResourceType.INTEGRATION_WORKTREE;
    }

    /**
     * Tells whether an entry is a temporary file.
     *
     * @param entry plan entry
     * @return whether it is a temporary file
     */
    private static boolean isTempFile(PersistedCleanupPlanEntry entry) {
        return entry.resourceType() == LifecycleResourceType.TEMPORARY_FILE;
    }

    /**
     * Tells whether an entry is an unlinked external workspace.
     *
     * @param entry plan entry
     * @return whether it is an orphan directory
     */
    private static boolean isOrphanDir(PersistedCleanupPlanEntry entry) {
        return entry.resourceType() == LifecycleResourceType.UNLINKED_EXTERNAL_WORKSPACE;
    }

    /**
     * Resolves an entry's path.
     *
     * @param entry plan entry
     * @return normalized absolute path, or {@code null} for a virtual resource
     */
    private static Path resolvePath(PersistedCleanupPlanEntry entry) {
        return entry.resourcePath().isBlank() ? null : Path.of(entry.resourcePath()).toAbsolutePath().normalize();
    }

    // region Nested types

    /**
     * What happened to one plan entry, as it is journaled.
     *
     * @param state   journaled state
     * @param reason  precondition reason code
     * @param details diagnostic details
     * @param bytes   bytes reclaimed
     */
    private record Outcome(CleanupEntryExecutionState state, String reason, String details, long bytes) {

        /**
         * Builds an entry skipped because its state changed since the plan.
         *
         * @param reason  reason
         * @param details details
         * @return the outcome
         */
        static Outcome skippedStale(CleanupReason reason, String details) {
            return new Outcome(CleanupEntryExecutionState.SKIPPED_STALE, reason.code(), details, 0L);
        }

        /**
         * Builds an entry skipped because it is not safe to run.
         *
         * @param reason  reason
         * @param details details
         * @return the outcome
         */
        static Outcome skippedUnsafe(CleanupReason reason, String details) {
            return new Outcome(CleanupEntryExecutionState.SKIPPED_UNSAFE, reason.code(), details, 0L);
        }

        /**
         * Builds an entry that failed and needs review.
         *
         * @param reason  reason
         * @param details details
         * @return the outcome
         */
        static Outcome failed(CleanupReason reason, String details) {
            return new Outcome(CleanupEntryExecutionState.FAILED_REQUIRES_REVIEW, reason.code(), details, 0L);
        }

        /**
         * Builds a completed entry.
         *
         * @param reason  reason code
         * @param details details
         * @param bytes   bytes reclaimed
         * @return the outcome
         */
        static Outcome completed(String reason, String details, long bytes) {
            return new Outcome(CleanupEntryExecutionState.COMPLETED, reason, details, bytes);
        }
    }

    /**
     * One execution run: its journal, the records it has written, and the counters of its summary.
     */
    private static final class Run {

        /**
         * Execution run identifier.
         */
        private final String executionId;

        /**
         * Plan being executed.
         */
        private final String planId;

        /**
         * The run's journal.
         */
        private final CleanupExecutionJournal journal;

        /**
         * Records of the entries' results, in plan order.
         */
        private final List<CleanupExecutionRecord> records = new ArrayList<>();

        /**
         * Entries completed by this run.
         */
        private int completedCount;

        /**
         * Entries a previous run completed.
         */
        private int alreadyCompletedCount;

        /**
         * Entries skipped as stale.
         */
        private int skippedStaleCount;

        /**
         * Entries skipped as unsafe.
         */
        private int skippedUnsafeCount;

        /**
         * Entries that failed.
         */
        private int failedCount;

        /**
         * Bytes reclaimed by completed entries.
         */
        private long bytesReclaimed;

        /**
         * Creates a run.
         *
         * @param executionId execution run identifier
         * @param planId      plan identifier
         * @param journal     the run's journal
         */
        Run(String executionId, String planId, CleanupExecutionJournal journal) {
            this.executionId = executionId;
            this.planId = planId;
            this.journal = journal;
        }

        /**
         * Records an entry a previous run completed.
         *
         * @param entry plan entry
         * @param now   time
         * @throws IOException if the journal cannot be written
         */
        void alreadyCompleted(PersistedCleanupPlanEntry entry, long now) throws IOException {
            alreadyCompletedCount++;
            add(entry, now, new Outcome(CleanupEntryExecutionState.COMPLETED, CleanupReason.CLEANUP_ENTRY_ALREADY_COMPLETED.code(), "Already completed in previous execution run", 0L));
        }

        /**
         * Journals the outcome of an entry, adds it to the result, and counts it by state.
         *
         * @param entry   plan entry
         * @param now     time
         * @param outcome result
         * @throws IOException if the journal cannot be written
         */
        void record(PersistedCleanupPlanEntry entry, long now, Outcome outcome) throws IOException {
            switch (outcome.state()) {
                case COMPLETED -> {
                    completedCount++;
                    bytesReclaimed += outcome.bytes();
                }
                case SKIPPED_STALE -> skippedStaleCount++;
                case SKIPPED_UNSAFE -> skippedUnsafeCount++;
                case FAILED_REQUIRES_REVIEW -> failedCount++;
                default -> throw new IllegalArgumentException("Outcome state is not a result: " + outcome.state());
            }

            add(entry, now, outcome);
        }

        /**
         * Journals a step that is not a result of the entry and does not appear in the summary.
         *
         * @param entry   plan entry
         * @param now     time
         * @param outcome step
         * @throws IOException if the journal cannot be written
         */
        void journalOnly(PersistedCleanupPlanEntry entry, long now, Outcome outcome) throws IOException {
            journal.append(toRecord(entry, now, outcome));
        }

        /**
         * Returns the run's overall status: any failure needs review, any stale skip is partial.
         *
         * @return status code
         */
        String status() {
            if (failedCount > 0) {
                return "FAILED_REQUIRES_REVIEW";
            }

            return skippedStaleCount > 0 ? "PARTIAL_SUCCESS" : "SUCCESS";
        }

        /**
         * Journals a result and keeps it for the summary.
         *
         * @param entry   plan entry
         * @param now     time
         * @param outcome result
         * @throws IOException if the journal cannot be written
         */
        private void add(PersistedCleanupPlanEntry entry, long now, Outcome outcome) throws IOException {
            var record = toRecord(entry, now, outcome);
            journal.append(record);
            records.add(record);
        }

        /**
         * Builds the journal record of an outcome.
         *
         * @param entry   plan entry
         * @param now     time
         * @param outcome outcome
         * @return the record
         */
        private CleanupExecutionRecord toRecord(PersistedCleanupPlanEntry entry, long now, Outcome outcome) {
            return new CleanupExecutionRecord(executionId, planId, entry.resourceId(), entry.resourceType(), outcome.state(), outcome.reason(), now, outcome.bytes(), outcome.details());
        }
    }

    /**
     * Execution summary output.
     *
     * @param planId                plan identifier
     * @param executionId           execution run identifier
     * @param totalEntries          total entries evaluated
     * @param completedCount        count of newly completed entries
     * @param alreadyCompletedCount count of previously completed entries
     * @param skippedStaleCount     count of entries skipped due to staleness
     * @param skippedUnsafeCount    count of entries skipped due to safety/ineligibility
     * @param failedCount           count of failed entries
     * @param bytesReclaimed        total bytes reclaimed
     * @param resultStatus          overall execution status code
     * @param records               list of per-entry execution records
     */
    public record CleanupExecutionSummary(String planId, String executionId, int totalEntries, int completedCount, int alreadyCompletedCount, int skippedStaleCount, int skippedUnsafeCount, int failedCount,
                                          long bytesReclaimed, String resultStatus, List<CleanupExecutionRecord> records) {

        /**
         * Requires non-null plan ID, execution ID, result status, and records.
         */
        public CleanupExecutionSummary {
            Objects.requireNonNull(planId, "planId");
            Objects.requireNonNull(executionId, "executionId");
            Objects.requireNonNull(resultStatus, "resultStatus");
            Objects.requireNonNull(records, "records");
        }
    }
}
