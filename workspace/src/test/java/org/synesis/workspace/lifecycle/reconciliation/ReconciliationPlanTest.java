package org.synesis.workspace.lifecycle.reconciliation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.lifecycle.cleanup.inventory.LifecyclePathVerifier;

/**
 * Exercises reconciliation-plan integrity and lifecycle bounds.
 */
class ReconciliationPlanTest {

    // region Constants

    /**
     * Directory name of the initialised control checkout under the temporary directory.
     */
    private static final String CONTROL_REPO = "control-repo";

    // endregion

    // region Tests

    /**
     * Proves a saved plan has a recplan id, is stored outside the control checkout, and loads back with the same id and content hash.
     */
    @Test
    void persistsAndLoadsImmutableReconciliationPlanOutsideControlCheckout(@TempDir Path tempDir)
            throws Exception {
        var controlRoot = tempDir.resolve(CONTROL_REPO);
        Files.createDirectories(controlRoot);
        new ProjectApplicationService().init(controlRoot);

        var store = new ReconciliationPlanStore();
        ReconciliationPlan plan = store.createAndSave(
                controlRoot, "proj-rec", 1,
                List.of(new ReconciliationPlanEntry(
                        1, "rec-1", ReconciliationAction.MARK_SESSION_SUSPENDED, "sess-1",
                        true, List.of("session_recovery_eligible"), "Process death verified"
                ))
        );

        assertNotNull(plan.planId());
        assertTrue(plan.planId()
                .startsWith("recplan-"));

        Path workspaceRoot = LifecyclePathVerifier.resolveWorkspaceRoot(controlRoot);
        var planFile = workspaceRoot.resolve("admin/reconciliation-plans")
                .resolve(plan.planId() + ".json");
        assertTrue(Files.exists(planFile));
        assertFalse(planFile.startsWith(controlRoot));

        ReconciliationPlan loaded = store.load(controlRoot, plan.planId());
        assertEquals(plan.planId(), loaded.planId());
        assertEquals(plan.contentHash(), loaded.contentHash());
    }

    /**
     * Proves a plan file whose inspected count was edited after saving fails to load.
     */
    @Test
    void rejectsTamperedReconciliationPlan(@TempDir Path tempDir) throws Exception {
        var controlRoot = tempDir.resolve(CONTROL_REPO);
        Files.createDirectories(controlRoot);
        new ProjectApplicationService().init(controlRoot);

        var store = new ReconciliationPlanStore();
        ReconciliationPlan plan = store.createAndSave(
                controlRoot, "proj-rec", 1,
                List.of(new ReconciliationPlanEntry(
                        1, "rec-1", ReconciliationAction.MARK_SESSION_SUSPENDED, "sess-1",
                        true, List.of("session_recovery_eligible"), "Process death verified"
                ))
        );

        Path workspaceRoot = LifecyclePathVerifier.resolveWorkspaceRoot(controlRoot);
        var planFile = workspaceRoot.resolve("admin/reconciliation-plans")
                .resolve(plan.planId() + ".json");

        String content = Files.readString(planFile);
        String tampered = content.replace("totalInspectedCount\":1", "totalInspectedCount\":999");
        Files.writeString(planFile, tampered);

        assertThrows(Exception.class, () -> store.load(controlRoot, plan.planId()));
    }

    // endregion
}
