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
 * Exercises worker cleanup eligibility and bounded deletion behavior.
 */
class WorkerCleanupTest {

    // region Constants

    /**
     * Directory name of the control checkout under the temporary directory.
     */
    private static final String CONTROL_REPO = "control-repo";

    // endregion

    // region Tests

    /**
     * Proves executing a plan with one eligible clean worker worktree removes its directory with no failure.
     */
    @Test
    void removesFinalizedCleanWorktreeSafely(@TempDir Path tempDir) throws Exception {
        var controlRoot = tempDir.resolve(CONTROL_REPO);
        Files.createDirectories(controlRoot);
        runGit(controlRoot, "init");
        runGit(controlRoot, "config", "user.name", "Test");
        runGit(controlRoot, "config", "user.email", "test@test.com");
        Files.writeString(controlRoot.resolve("README.md"), "# Control\n");
        runGit(controlRoot, "add", "README.md");
        runGit(controlRoot, "commit", "-m", "init");

        new ProjectApplicationService().init(controlRoot);

        Path workspaceRoot = LifecyclePathVerifier.resolveWorkspaceRoot(controlRoot);
        var wtPath = workspaceRoot.resolve("worktrees/session-clean");
        Files.createDirectories(wtPath.getParent());

        runGit(controlRoot, "worktree", "add", "-b", "feature-clean", wtPath.toString(), "HEAD");
        String head = runGitOutput(wtPath, "rev-parse", "HEAD");
        String commonDir = runGitOutput(wtPath, "rev-parse", "--git-common-dir");

        var rawPlan = new CleanupPlan(
                "test-project",
                System.currentTimeMillis(),
                1, 0, 0, 0, 0, 1, 0, 4096L, false,
                List.of(new CleanupPlanEntry(
                        LifecycleResourceType.WORKER_WORKTREE,
                        "wt-clean",
                        wtPath,
                        CleanupClassification.CLEANUP_ELIGIBLE,
                        true,
                        List.of("finalized_and_clean"),
                        4096L,
                        "Clean",
                        List.of("session-clean"),
                        "REGISTERED",
                        false,
                        "path_verified",
                        ProcessEvidenceState.NOT_OBSERVED,
                        new LifecycleResourceFingerprint("wt-clean", 1000L, head, commonDir, "clean", "h1"),
                        "DELETE_WORKTREE_DIRECTORY"
                ))
        );

        var store = new CleanupPlanStore();
        PersistedCleanupPlan saved = store.createAndSave(controlRoot, rawPlan);

        var service = new CleanupExecutionService();
        CleanupExecutionService.CleanupExecutionSummary summary = service.executePlan(controlRoot,
                saved.planId());

        assertEquals(1, summary.completedCount());
        assertEquals(0, summary.failedCount());
        assertFalse(Files.exists(wtPath));
    }

    // endregion

    // region Helpers

    /**
     * Runs a Git command in the root and fails the test on a non-zero exit.
     */
    private static void runGit(Path root, String... args) throws Exception {
        org.synesis.workspace.test.TestGit.run(root, args);
    }

    /**
     * Runs a Git command in the root and returns its output.
     */
    private static String runGitOutput(Path root, String... args) throws Exception {
        return org.synesis.workspace.test.TestGit.output(root, args);
    }

    // endregion
}
