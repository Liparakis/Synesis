package org.synesis.workspace.lifecycle.cleanup.execution;

import org.synesis.workspace.lifecycle.cleanup.plan.CleanupClassification;

import org.synesis.workspace.lifecycle.cleanup.plan.PersistedCleanupPlanEntry;

import org.synesis.workspace.lifecycle.cleanup.inventory.LifecyclePathVerifier;

import org.synesis.workspace.lifecycle.cleanup.inventory.LifecycleResourceFingerprint;

import org.synesis.workspace.lifecycle.cleanup.inventory.LifecycleResourceType;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.workspace.application.ProjectApplicationService;

/**
 * Exercises quarantine of unsafe or ambiguous lifecycle state.
 */
class QuarantineTest {

    // region Constants

    /**
     * Directory name of the initialised control checkout under the temporary directory.
     */
    private static final String CONTROL_REPO = "control-repo";

    // endregion

    // region Tests

    /**
     * Proves an orphaned unlinked workspace is moved whole into a quarantine directory with a manifest, leaving nothing at the original path.
     */
    @Test
    void quarantinesUnregisteredOrphanDirectoryAtomically(@TempDir Path tempDir) throws Exception {
        var controlRoot = tempDir.resolve(CONTROL_REPO);
        Files.createDirectories(controlRoot);
        new ProjectApplicationService().init(controlRoot);

        Path workspaceRoot = LifecyclePathVerifier.resolveWorkspaceRoot(controlRoot);
        var orphanDir = workspaceRoot.resolve("worktrees/unlinked-1");
        Files.createDirectories(orphanDir);
        Files.writeString(orphanDir.resolve("leftover.txt"), "leftover");

        var entry = new PersistedCleanupPlanEntry(
                1,
                LifecycleResourceType.UNLINKED_EXTERNAL_WORKSPACE,
                "unlinked-1",
                orphanDir.toString(),
                CleanupClassification.ORPHANED,
                true,
                List.of("durable_record_missing"),
                100L,
                "path_verified",
                new LifecycleResourceFingerprint("unlinked-1", 1000L, "NONE", "NONE", "", "h1"),
                "REQUIRES_DOCTOR_RECONCILIATION"
        );

        var quarantineService = new LifecycleQuarantineService();
        String qId = quarantineService.quarantineResource(controlRoot, entry);

        assertTrue(qId.startsWith("quarantine-"));
        assertFalse(Files.exists(orphanDir));

        var qTarget = workspaceRoot.resolve("admin/quarantine")
                .resolve(qId);
        assertTrue(Files.exists(qTarget));
        assertTrue(Files.exists(qTarget.resolve("unlinked-1/leftover.txt")));
        assertTrue(Files.exists(qTarget.resolve("quarantine-manifest.json")));
    }

    // endregion
}
