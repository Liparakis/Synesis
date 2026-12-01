package org.synesis.workspace.lifecycle.cleanup.execution;

import org.synesis.workspace.lifecycle.cleanup.plan.CleanupClassification;

import org.synesis.workspace.lifecycle.cleanup.plan.PersistedCleanupPlan;

import org.synesis.workspace.lifecycle.cleanup.plan.CleanupPlan;

import org.synesis.workspace.lifecycle.cleanup.plan.CleanupPlanStore;

import org.synesis.workspace.lifecycle.cleanup.plan.CleanupPlanEntry;

import org.synesis.workspace.lifecycle.cleanup.inventory.LifecyclePathVerifier;

import org.synesis.workspace.lifecycle.cleanup.inventory.LifecycleResourceFingerprint;

import org.synesis.workspace.lifecycle.cleanup.inventory.LifecycleResourceType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.infrastructure.process.ProcessEvidenceState;

/**
 * Exercises safe cleanup of lifecycle temporary files.
 */
class TemporaryFileCleanupTest {

    // region Constants

    /**
     * Directory name of the initialised control checkout under the temporary directory.
     */
    private static final String CONTROL_REPO = "control-repo";

    // endregion

    // region Tests

    /**
     * Proves executing a plan with one expired temporary file removes the file and its now-empty parent directory.
     */
    @Test
    void removesExpiredTemporaryFileAndEmptyParentDir(@TempDir Path tempDir) throws Exception {
        var controlRoot = tempDir.resolve(CONTROL_REPO);
        Files.createDirectories(controlRoot);
        new ProjectApplicationService().init(controlRoot);

        Path workspaceRoot = LifecyclePathVerifier.resolveWorkspaceRoot(controlRoot);
        var tempDirSub = workspaceRoot.resolve("tmp-dir");
        Files.createDirectories(tempDirSub);
        var tempFile = tempDirSub.resolve("file.tmp-1");
        Files.writeString(tempFile, "temp content");

        var rawPlan = new CleanupPlan(
                "test-project",
                System.currentTimeMillis(),
                1, 0, 0, 0, 0, 1, 0, 12L, false,
                List.of(new CleanupPlanEntry(
                        LifecycleResourceType.TEMPORARY_FILE,
                        "file.tmp-1",
                        tempFile,
                        CleanupClassification.CLEANUP_ELIGIBLE,
                        true,
                        List.of("temporary_file_expired"),
                        12L,
                        "Expired",
                        List.of("temp"),
                        "NOT_APPLICABLE",
                        false,
                        "path_verified",
                        ProcessEvidenceState.NOT_OBSERVED,
                        new LifecycleResourceFingerprint("file.tmp-1", 1000L, "NONE", "NONE", "", "h1"),
                        "DELETE_TEMPORARY_FILE"
                ))
        );

        var store = new CleanupPlanStore();
        PersistedCleanupPlan saved = store.createAndSave(controlRoot, rawPlan);

        var service = new CleanupExecutionService();
        CleanupExecutionService.CleanupExecutionSummary summary = service.executePlan(controlRoot,
                saved.planId());

        assertEquals(1, summary.completedCount());
        assertFalse(Files.exists(tempFile));
        assertFalse(Files.exists(tempDirSub));
    }

    // endregion
}
