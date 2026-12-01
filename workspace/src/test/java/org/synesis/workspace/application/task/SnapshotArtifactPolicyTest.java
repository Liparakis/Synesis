package org.synesis.workspace.application.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * Verifies that only currently supported provider administration paths receive runtime-artifact
 * treatment during snapshot classification.
 */
class SnapshotArtifactPolicyTest {

    // region Fields

    /**
     * The policy under test.
     */
    private final SnapshotArtifactPolicy policy = new SnapshotArtifactPolicy();

    // endregion

    // region Tests

    /**
     * AGENTS.md is the user's own source file: Synesis stopped managing it (ADR-0103 decision 9), so a
     * change to it travels with the lane. The project file stays the one managed contract.
     */
    @Test
    void agentsMdIsSourceAndTheProjectFileIsTheOnlyManagedContract() {
        assertEquals(SnapshotArtifactPolicy.Classification.SOURCE, policy.classify("AGENTS.md"));
        assertEquals(SnapshotArtifactPolicy.Classification.MANAGED_CONTRACT,
                policy.classify(".synesis/project.json"));
    }

    /**
     * Keeps the removed provider-era path in the ordinary source set while retaining the supported
     * Codex and Claude path classifications.
     */
    @Test
    void removedProviderPathIsNotSilentlyDroppedFromSnapshots() {
        assertEquals(SnapshotArtifactPolicy.Classification.SOURCE,
                policy.classify(".agents/hooks.json"));
        assertEquals(SnapshotArtifactPolicy.Classification.ALLOWED_RUNTIME_ARTIFACT,
                policy.classify(".codex/hooks.json"));
        assertEquals(SnapshotArtifactPolicy.Classification.ALLOWED_RUNTIME_ARTIFACT,
                policy.classify(".claude/settings.json"));
    }

    /**
     * A path whose last segment climbs out of its folder names the folder above, so it is refused like any other
     * escaping path.
     */
    @Test
    void trailingParentSegmentIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> policy.classify("src/.."));
        assertThrows(IllegalArgumentException.class, () -> policy.classify("src\\.."));
        assertEquals(SnapshotArtifactPolicy.Classification.SOURCE, policy.classify("src/app..min.js"));
    }

    // endregion
}
