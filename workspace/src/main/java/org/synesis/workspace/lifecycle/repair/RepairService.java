package org.synesis.workspace.lifecycle.repair;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.synesis.workspace.doctor.DoctorFindingCode;
import org.synesis.workspace.doctor.DoctorReport;
import org.synesis.workspace.doctor.DoctorService;
import org.synesis.workspace.infrastructure.digest.Sha256;
import org.synesis.workspace.lifecycle.AdministrativeStateLocator;
import org.synesis.workspace.lifecycle.ProjectAdministrativeLayout;
import org.synesis.workspace.lifecycle.command.ProjectCommandDiagnostics;
import org.synesis.workspace.lifecycle.repair.RepairExecutionJournal.RepairExecutionRecord;

/**
 * Primary administrative repair service preparing and executing reviewed repair plans.
 *
 * <p>An entry runs only when its target is still exactly what the plan fingerprinted, and only on the administrative
 * path its action names: a stale lock entry may delete only that lock file, and an archive entry may move only a file
 * inside the administrative directory. A file an entry changes is backed up first when the plan asks for it.</p>
 *
 * @since 1.0
 */
public final class RepairService {

    // region Constants

    /**
     * Schema version of the plan entries this service writes.
     */
    private static final int ENTRY_SCHEMA_VERSION = 1;

    // region Fields

    /**
     * Source of the findings a plan is prepared from.
     */
    private final DoctorService doctorService;

    /**
     * Persists and verifies plans.
     */
    private final RepairPlanStore planStore;

    /**
     * Backs up files before an entry changes them.
     */
    private final RepairBackupService backupService;

    // region Constructors

    /**
     * Creates repair service with default dependencies.
     */
    public RepairService() {
        this(new DoctorService(), new RepairPlanStore(), new RepairBackupService());
    }

    /**
     * Creates repair service with explicit dependencies.
     *
     * @param doctorService doctor service
     * @param planStore     repair plan store
     * @param backupService backup service
     */
    RepairService(DoctorService doctorService, RepairPlanStore planStore, RepairBackupService backupService) {
        this.doctorService = Objects.requireNonNull(doctorService, "doctorService");
        this.planStore = Objects.requireNonNull(planStore, "planStore");
        this.backupService = Objects.requireNonNull(backupService, "backupService");
    }

    // region Public methods

    /**
     * Performs read-only discovery of repair candidates.
     *
     * @param controlRoot control project root path
     * @return doctor report findings
     */
    public DoctorReport dryRun(Path controlRoot) {
        return doctorService.diagnose(controlRoot);
    }

    /**
     * Prepares and persists an immutable repair plan based on fresh doctor diagnostics.
     *
     * @param controlRoot control project root path
     * @return persisted repair plan
     * @throws IOException if plan preparation or saving fails
     */
    public RepairPlan preparePlan(Path controlRoot) throws IOException {
        Objects.requireNonNull(controlRoot, "controlRoot");
        var root = controlRoot.toAbsolutePath().normalize();
        var report = doctorService.diagnose(root);
        var entries = new ArrayList<RepairPlanEntry>();
        var index = 1;
        for (var finding : report.findings()) {
            if (finding.code() == DoctorFindingCode.HEALTHY) {
                continue;
            }

            var action = actionFor(finding.code());
            var executable = action != RepairAction.REBUILD_DERIVED_ADMIN_INDEX;
            var targetPath = targetFor(root, finding.code(), action).toString();
            var backupRequired = isLockRemoval(action);
            var reasons = executable ? List.of("repair_supported") : List.of("repair_unsupported");
            entries.add(new RepairPlanEntry(ENTRY_SCHEMA_VERSION, "entry-" + index++, finding.code(), action, targetPath, targetFingerprint(Path.of(targetPath)), executable, reasons, finding.summary(), backupRequired));
        }

        var doctorReportFingerprint = Sha256.hex(report.reportId() + report.timestampEpochMillis());
        return planStore.createAndSave(root, report.projectId(), doctorReportFingerprint, entries);
    }

    /**
     * Loads a persisted repair plan for inspection.
     *
     * @param controlRoot control project root path
     * @param planId      repair plan ID
     * @return persisted repair plan
     * @throws IOException if loading fails
     */
    public RepairPlan showPlan(Path controlRoot, String planId) throws IOException {
        return planStore.load(controlRoot, planId);
    }

    /**
     * Executes a prepared repair plan safely under single execution lock.
     *
     * @param controlRoot control project root path
     * @param planId      repair plan ID
     * @return execution result
     * @throws IOException if the command namespace is unsafe, or lock acquisition or plan execution fails
     */
    public ExecutionResult executePlan(Path controlRoot, String planId) throws IOException {
        Objects.requireNonNull(controlRoot, "controlRoot");
        Objects.requireNonNull(planId, "planId");
        var root = controlRoot.toAbsolutePath().normalize();
        var commandNamespace = ProjectCommandDiagnostics.inspect(AdministrativeStateLocator.applicationStateRoot().resolve("commands"));
        if (commandNamespace.present() && (commandNamespace.newerObjectCount() > 0 || commandNamespace.corruptObjectCount() > 0)) {
            throw new IOException("COMMAND_NAMESPACE_UNSAFE_REPAIR_BLOCKED");
        }

        try (var lock = RepairExecutionLock.acquire(root, planId)) {
            Objects.requireNonNull(lock);
            var plan = planStore.load(root, planId);
            var executionId = "reparexec-" + UUID.randomUUID().toString().replace("-", "");
            var run = new Run(executionId, planId, RepairExecutionJournal.open(root, executionId));
            for (var entry : plan.entries()) {
                run.record(entry, execute(root, executionId, entry));
            }

            return new ExecutionResult(planId, executionId, plan.entries().size(), run.completed, run.skippedStale, run.skippedUnsupported, run.failed, run.records);
        }
    }

    /**
     * Rolls back a previous repair execution.
     *
     * @param controlRoot control project root path
     * @param executionId execution ID
     * @throws IOException if rollback fails
     */
    public void rollback(Path controlRoot, String executionId) throws IOException {
        backupService.rollbackExecution(controlRoot, executionId);
    }

    // region Execution

    /**
     * Runs one entry after re-verifying it.
     *
     * @param root        control root
     * @param executionId execution ID
     * @param entry       plan entry
     * @return the journaled status and details
     */
    private Outcome execute(Path root, String executionId, RepairPlanEntry entry) {
        if (!entry.executable()) {
            return new Outcome(RepairExecutionRecord.SKIPPED_UNSUPPORTED, "Action unsupported for automatic repair");
        }

        // This executor holds the repair lock and acquiring it rewrote the file, so whatever is on disk now is the
        // executor's own lock and never another holder's stale one
        if (entry.action() == RepairAction.REMOVE_VERIFIED_STALE_REPAIR_LOCK) {
            return new Outcome(RepairExecutionRecord.SKIPPED_UNSUPPORTED, "Repair lock is held by this executor and cannot be removed");
        }

        var targetFile = Path.of(entry.targetPath()).toAbsolutePath().normalize();
        if (!Files.exists(targetFile) && entry.action() != RepairAction.CREATE_MISSING_ADMIN_DIRECTORY) {
            return new Outcome(RepairExecutionRecord.SKIPPED_STALE, "Target path no longer present");
        }

        // The target came from the plan file, so an edited plan could name any file for deletion or archiving
        if (!isActionTarget(root, entry.action(), targetFile)) {
            return new Outcome(RepairExecutionRecord.SKIPPED_STALE, "Target is not the administrative path the action names");
        }

        try {
            if (!targetFingerprint(targetFile).equals(entry.targetFingerprint())) {
                return new Outcome(RepairExecutionRecord.SKIPPED_STALE, "Target changed since the plan was prepared");
            }

            if (entry.backupRequired() && Files.exists(targetFile)) {
                backupService.createBackup(root, executionId, targetFile);
            }

            return switch (entry.action()) {
                case REMOVE_VERIFIED_STALE_CLEANUP_LOCK, REMOVE_VERIFIED_STALE_RECONCILIATION_LOCK, REMOVE_VERIFIED_STALE_REPAIR_LOCK -> {
                    Files.deleteIfExists(targetFile);
                    yield new Outcome(RepairExecutionRecord.COMPLETED, "Successfully removed verified stale administrative lock");
                }
                case CREATE_MISSING_ADMIN_DIRECTORY -> {
                    Files.createDirectories(targetFile);
                    yield new Outcome(RepairExecutionRecord.COMPLETED, "Successfully created administrative directory");
                }
                case ARCHIVE_CORRUPT_ADMIN_PLAN, ARCHIVE_CORRUPT_ADMIN_JOURNAL -> {
                    archive(root, executionId, targetFile);
                    yield new Outcome(RepairExecutionRecord.COMPLETED, "Successfully archived corrupt administrative file");
                }
                default -> new Outcome(RepairExecutionRecord.SKIPPED_UNSUPPORTED, "Action unsupported for automatic repair");
            };
        } catch (Exception ex) {
            return new Outcome(RepairExecutionRecord.FAILED_REQUIRES_REVIEW, "Repair execution failed: " + ex.getMessage());
        }
    }

    /**
     * Moves a corrupt administrative file into the execution's backups.
     *
     * @param root        control root
     * @param executionId execution ID
     * @param targetFile  the corrupt file
     * @throws IOException if the target is not a single file or cannot be moved
     */
    private static void archive(Path root, String executionId, Path targetFile) throws IOException {
        // A plan records the directory holding a corrupt plan, not which file is corrupt
        if (!Files.isRegularFile(targetFile)) {
            throw new IOException("Nothing archived: target is not a single file");
        }

        var backupDir = ProjectAdministrativeLayout.repairBackups(root, executionId).resolve("corrupt");
        Files.createDirectories(backupDir);
        Files.move(targetFile, backupDir.resolve(targetFile.getFileName()), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    // region Plan helpers

    /**
     * Maps a doctor finding to the action that repairs it.
     *
     * @param code finding code
     * @return the action, {@link RepairAction#REBUILD_DERIVED_ADMIN_INDEX} for a finding with no automatic repair
     */
    private static RepairAction actionFor(DoctorFindingCode code) {
        return switch (code) {
            case STALE_CLEANUP_EXECUTION_LOCK -> RepairAction.REMOVE_VERIFIED_STALE_CLEANUP_LOCK;
            case STALE_RECONCILIATION_EXECUTION_LOCK -> RepairAction.REMOVE_VERIFIED_STALE_RECONCILIATION_LOCK;
            case STALE_REPAIR_LOCK -> RepairAction.REMOVE_VERIFIED_STALE_REPAIR_LOCK;
            case CORRUPT_CLEANUP_PLAN, CORRUPT_RECONCILIATION_PLAN -> RepairAction.ARCHIVE_CORRUPT_ADMIN_PLAN;
            default -> RepairAction.REBUILD_DERIVED_ADMIN_INDEX;
        };
    }

    /**
     * Returns the path a finding's repair works on, as the plan records it. An archive of a corrupt plan records the
     * plan directory of its kind, and a finding without an automatic repair the administrative directory.
     *
     * @param root   control root
     * @param code   finding code
     * @param action the finding's action
     * @return its target
     */
    private static Path targetFor(Path root, DoctorFindingCode code, RepairAction action) {
        return switch (code) {
            case CORRUPT_CLEANUP_PLAN -> ProjectAdministrativeLayout.cleanupPlans(root);
            case CORRUPT_RECONCILIATION_PLAN -> ProjectAdministrativeLayout.reconciliationPlans(root);
            default -> isLockRemoval(action) ? lockFile(root, action) : ProjectAdministrativeLayout.adminDirectory(root);
        };
    }

    /**
     * Returns the lock file a lock removal deletes.
     *
     * @param root   control root
     * @param action a lock removal
     * @return the lock file
     */
    private static Path lockFile(Path root, RepairAction action) {
        return switch (action) {
            case REMOVE_VERIFIED_STALE_CLEANUP_LOCK -> ProjectAdministrativeLayout.cleanupExecutionLock(root);
            case REMOVE_VERIFIED_STALE_RECONCILIATION_LOCK -> ProjectAdministrativeLayout.reconciliationExecutionLock(root);
            default -> ProjectAdministrativeLayout.repairExecutionLock(root);
        };
    }

    /**
     * Tells whether a target is one the action may change: the exact lock file for a lock removal, and a path inside
     * the administrative directory otherwise.
     *
     * @param root   control root
     * @param action action
     * @param target normalized target
     * @return whether the action may touch it
     */
    private static boolean isActionTarget(Path root, RepairAction action, Path target) {
        if (isLockRemoval(action)) {
            return target.equals(lockFile(root, action).toAbsolutePath().normalize());
        }

        return target.startsWith(ProjectAdministrativeLayout.adminDirectory(root).toAbsolutePath().normalize());
    }

    /**
     * Tells whether an action removes a stale lock.
     *
     * @param action action
     * @return whether it is a lock removal
     */
    private static boolean isLockRemoval(RepairAction action) {
        return action == RepairAction.REMOVE_VERIFIED_STALE_CLEANUP_LOCK || action == RepairAction.REMOVE_VERIFIED_STALE_RECONCILIATION_LOCK || action == RepairAction.REMOVE_VERIFIED_STALE_REPAIR_LOCK;
    }

    /**
     * Fingerprints the current state of a repair target: the content of a file, the names and content of the files in
     * a directory, or a fixed value for an absent path. Plan preparation and execution use the same function, so an
     * entry is stale exactly when its target changed.
     *
     * @param target target path
     * @return fingerprint
     * @throws IOException if the target cannot be read
     */
    private static String targetFingerprint(Path target) throws IOException {
        if (Files.isRegularFile(target)) {
            return Sha256.hex(target);
        }

        if (Files.isDirectory(target)) {
            var listing = new StringBuilder("dir");
            try (var children = Files.list(target)) {
                for (var child : children.sorted().toList()) {
                    listing.append('\n').append(child.getFileName()).append(':').append(Files.isRegularFile(child) ? Sha256.hex(child) : "-");
                }
            }

            return Sha256.hex(listing.toString());
        }

        return Sha256.hex("absent");
    }

    // region Nested types

    /**
     * What happened to one entry.
     *
     * @param status  journaled status
     * @param details explanation
     */
    private record Outcome(String status, String details) {

    }

    /**
     * One execution run: its journal, the records it wrote, and its counters.
     */
    private static final class Run {

        /**
         * Execution ID.
         */
        private final String executionId;

        /**
         * Plan being executed.
         */
        private final String planId;

        /**
         * The run's journal.
         */
        private final RepairExecutionJournal journal;

        /**
         * Records written, in plan order.
         */
        private final List<RepairExecutionRecord> records = new ArrayList<>();

        /**
         * Time stamped on every record of the run, as earlier builds did.
         */
        private final long startedAt = System.currentTimeMillis();

        /**
         * Entries completed.
         */
        private int completed;

        /**
         * Entries skipped as stale.
         */
        private int skippedStale;

        /**
         * Entries skipped as unsupported.
         */
        private int skippedUnsupported;

        /**
         * Entries that failed.
         */
        private int failed;

        /**
         * Creates a run.
         *
         * @param executionId execution ID
         * @param planId      plan ID
         * @param journal     the run's journal
         */
        private Run(String executionId, String planId, RepairExecutionJournal journal) {
            this.executionId = executionId;
            this.planId = planId;
            this.journal = journal;
        }

        /**
         * Journals an entry's outcome and counts it.
         *
         * @param entry   plan entry
         * @param outcome outcome
         * @throws IOException if the journal cannot be written
         */
        private void record(RepairPlanEntry entry, Outcome outcome) throws IOException {
            switch (outcome.status()) {
                case RepairExecutionRecord.COMPLETED -> completed++;
                case RepairExecutionRecord.SKIPPED_STALE -> skippedStale++;
                case RepairExecutionRecord.SKIPPED_UNSUPPORTED -> skippedUnsupported++;
                default -> failed++;
            }

            var record = new RepairExecutionRecord(executionId, planId, entry.entryId(), entry.action().name(), entry.targetPath(), outcome.status(), startedAt, outcome.details());
            journal.append(record);
            records.add(record);
        }
    }

    /**
     * Execution result record.
     *
     * @param planId                  repair plan ID
     * @param executionId             repair execution ID
     * @param entriesRequestedCount   count of entries requested
     * @param completedCount          count of completed repairs
     * @param skippedStaleCount       count of skipped stale entries
     * @param skippedUnsupportedCount count of skipped unsupported entries
     * @param failedCount             count of failed entries
     * @param journalRecords          list of journal records
     */
    public record ExecutionResult(String planId, String executionId, int entriesRequestedCount, int completedCount, int skippedStaleCount, int skippedUnsupportedCount, int failedCount,
                                  List<RepairExecutionRecord> journalRecords) {

        /**
         * Validates non-null field invariants.
         */
        public ExecutionResult {
            Objects.requireNonNull(planId, "planId");
            Objects.requireNonNull(executionId, "executionId");
            Objects.requireNonNull(journalRecords, "journalRecords");
        }
    }
}
