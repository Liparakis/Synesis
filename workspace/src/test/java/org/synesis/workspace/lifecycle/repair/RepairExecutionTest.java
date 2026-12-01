package org.synesis.workspace.lifecycle.repair;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.doctor.DoctorFindingCode;
import org.synesis.workspace.infrastructure.digest.Sha256;
import org.synesis.workspace.lifecycle.ProjectAdministrativeLayout;

/**
 * Exercises what repair execution records as done, refused, or failed.
 */
class RepairExecutionTest {

    // region Constants

    /**
     * Project id of the hand-built repair plans.
     */
    private static final String PROJECT_ID = "project-a";

    /**
     * Doctor report fingerprint of the hand-built repair plans.
     */
    private static final String DOCTOR_FINGERPRINT = "doctor-fp";

    /**
     * Lock file content naming a process id that cannot be alive.
     */
    private static final String STALE_LOCK = "{ \"pid\": 9999999 }";

    // endregion

    // region Tests

    /**
     * Proves a planned removal is skipped as stale, and the file left as changed, when the target changed between planning and execution.
     */
    @Test
    void refusesAnActionWhoseTargetChangedAfterPlanning(@TempDir Path tempDir) throws Exception {
        Path root = initialized(tempDir);
        Path lockFile = ProjectAdministrativeLayout.cleanupExecutionLock(root);
        Files.writeString(lockFile, STALE_LOCK);
        var service = new RepairService();
        RepairPlan plan = service.preparePlan(root);

        var changed = "{ \"pid\": 9999998 }";
        Files.writeString(lockFile, changed);
        RepairService.ExecutionResult result = service.executePlan(root, plan.planId());

        assertEquals(0, result.completedCount());
        assertEquals(1, result.skippedStaleCount());
        assertEquals(changed, Files.readString(lockFile));
        assertTrue(result.journalRecords().getFirst().details().contains("changed since the plan"));
    }

    /**
     * Proves a repair whose archive target is a directory is recorded as failed with nothing archived and the target left in place.
     */
    @Test
    void archivingAPlanDirectoryDoesNotClaimToHaveArchivedAnything(@TempDir Path tempDir) throws Exception {
        Path root = initialized(tempDir);
        Path corrupt = ProjectAdministrativeLayout.cleanupPlans(root).resolve("broken.json");
        Files.createDirectories(corrupt.getParent());
        Files.writeString(corrupt, "{ not json");
        var service = new RepairService();
        RepairPlan plan = service.preparePlan(root);
        assertTrue(plan.entries().stream().anyMatch(e -> e.action() == RepairAction.ARCHIVE_CORRUPT_ADMIN_PLAN && e.executable()));

        RepairService.ExecutionResult result = service.executePlan(root, plan.planId());

        assertEquals(0, result.completedCount());
        assertEquals(1, result.failedCount());
        assertTrue(result.journalRecords().getFirst().details().contains("Nothing archived"));
        assertTrue(Files.exists(corrupt));
    }

    /**
     * Proves the repair lock held by the running executor is skipped as unsupported rather than removed.
     */
    @Test
    void doesNotRemoveTheRepairLockTheExecutorHolds(@TempDir Path tempDir) throws Exception {
        Path root = initialized(tempDir);
        Files.writeString(ProjectAdministrativeLayout.repairExecutionLock(root), STALE_LOCK);
        var service = new RepairService();
        RepairPlan plan = service.preparePlan(root);
        assertTrue(plan.entries().stream().anyMatch(e -> e.action() == RepairAction.REMOVE_VERIFIED_STALE_REPAIR_LOCK && e.executable()));

        RepairService.ExecutionResult result = service.executePlan(root, plan.planId());

        assertEquals(0, result.completedCount());
        assertEquals(0, result.failedCount());
        assertEquals(1, result.skippedUnsupportedCount());
        assertTrue(result.journalRecords().getFirst().details().contains("held by this executor"));
    }

    /**
     * Proves an action the executor does not implement is journaled as skipped unsupported, never completed.
     */
    @Test
    void anActionWithNoImplementationIsNotRecordedAsCompleted(@TempDir Path tempDir) throws Exception {
        Path root = initialized(tempDir);
        Path target = ProjectAdministrativeLayout.adminDirectory(root).resolve("derived.idx");
        Files.writeString(target, "x");
        var entry = new RepairPlanEntry(1, "entry-1", DoctorFindingCode.STALE_CLEANUP_EXECUTION_LOCK, RepairAction.REBUILD_DERIVED_ADMIN_INDEX, target.toString(), Sha256.hex(target), true,
                List.of("repair_supported"), "rebuild", false);
        RepairPlan plan = new RepairPlanStore().createAndSave(root, PROJECT_ID, DOCTOR_FINGERPRINT, List.of(entry));

        RepairService.ExecutionResult result = new RepairService().executePlan(root, plan.planId());

        assertEquals(0, result.completedCount());
        assertEquals(1, result.skippedUnsupportedCount());
        assertEquals("SKIPPED_UNSUPPORTED", result.journalRecords().getFirst().status());
    }

    /**
     * Proves a plan entry naming a file outside the administrative directory is skipped as stale and the file is kept.
     */
    @Test
    void doesNotRemoveAStaleLockEntryNamingAFileOutsideTheAdministrativeDirectory(@TempDir Path tempDir) throws Exception {
        Path root = initialized(tempDir);
        var outside = Files.writeString(tempDir.resolve("outside.lock"), STALE_LOCK);
        var entry = new RepairPlanEntry(1, "entry-1", DoctorFindingCode.STALE_CLEANUP_EXECUTION_LOCK, RepairAction.REMOVE_VERIFIED_STALE_CLEANUP_LOCK, outside.toString(), Sha256.hex(outside), true,
                List.of("repair_supported"), "remove", false);
        RepairPlan plan = new RepairPlanStore().createAndSave(root, PROJECT_ID, DOCTOR_FINGERPRINT, List.of(entry));

        RepairService.ExecutionResult result = new RepairService().executePlan(root, plan.planId());

        assertEquals(0, result.completedCount());
        assertEquals(1, result.skippedStaleCount());
        assertEquals("SKIPPED_STALE", result.journalRecords().getFirst().status());
        assertTrue(Files.exists(outside));
    }

    /**
     * Proves a second acquisition of the repair lock in the same JVM fails while it is held, and the lock file is gone after release.
     */
    @Test
    @SuppressWarnings("try")
    void reacquiringTheRepairLockInTheSameJvmReportsItAsHeld(@TempDir Path tempDir) throws Exception {
        Path root = initialized(tempDir);

        try (RepairExecutionLock _ = RepairExecutionLock.acquire(root, "plan-1")) {
            assertThrows(IOException.class, () -> RepairExecutionLock.acquire(root, "plan-2"));
        }

        assertFalse(Files.exists(ProjectAdministrativeLayout.repairExecutionLock(root)));
        RepairExecutionLock.acquire(root, "plan-3").close();
    }

    // endregion

    // region Helpers

    /**
     * Initialises a project at the directory and creates its administrative directory.
     */
    private static Path initialized(Path tempDir) throws Exception {
        new ProjectApplicationService().init(tempDir);
        Files.createDirectories(ProjectAdministrativeLayout.adminDirectory(tempDir));
        return tempDir;
    }

    // endregion
}
