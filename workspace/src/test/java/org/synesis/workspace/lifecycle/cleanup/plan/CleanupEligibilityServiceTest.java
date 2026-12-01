package org.synesis.workspace.lifecycle.cleanup.plan;

import org.synesis.workspace.lifecycle.cleanup.inventory.LifecycleInventoryService;

import org.synesis.workspace.lifecycle.cleanup.inventory.LifecyclePathVerifier;

import org.synesis.workspace.lifecycle.cleanup.inventory.LifecycleResourceType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.workspace.infrastructure.process.ProcessInspector;
import org.synesis.workspace.lifecycle.cleanup.inventory.CleanupReason;

/**
 * Exercises cleanup eligibility decisions and safety evidence.
 */
class CleanupEligibilityServiceTest {

    // region Constants

    /**
     * Directory name of the control checkout under the temporary directory.
     */
    private static final String CONTROL_REPO = "control-repo";

    /**
     * Project file the eligibility service reads to resolve the workspace root.
     */
    private static final String PROJECT_FILE = ".synesis/project.json";

    /**
     * Content of the project file.
     */
    private static final String PROJECT_JSON = "{\"projectId\":\"test-project\"}";

    /**
     * Fixed instant of the retention clock.
     */
    private static final Instant NOW = Instant.parse("2026-07-25T12:00:00Z");

    // endregion

    // region Tests

    /**
     * Proves a worker worktree last modified 48 hours ago, past its 24-hour retention, is classified as eligible for cleanup because it is finalized and clean.
     */
    @Test
    void classifiesFinalizedCleanWorktreeAfterRetentionAsCleanupEligible(@TempDir Path tempDir)
            throws Exception {
        var controlRoot = tempDir.resolve(CONTROL_REPO);
        Files.createDirectories(controlRoot.resolve(".synesis"));
        Files.writeString(controlRoot.resolve(PROJECT_FILE),
                PROJECT_JSON);

        Path workspaceRoot = LifecyclePathVerifier.resolveWorkspaceRoot(controlRoot);
        var wtPath = workspaceRoot.resolve("worktrees/session-old");
        Files.createDirectories(wtPath);

        Instant now = NOW;
        Clock fixedClock = Clock.fixed(now, ZoneId.of("UTC"));
        var policy = new RetentionPolicy(
                fixedClock,
                Duration.ofHours(24),
                Duration.ofHours(24),
                Duration.ofHours(24),
                Duration.ofDays(7),
                Duration.ofHours(1),
                3,
                2L * 1024 * 1024 * 1024
        );

        long lastMod = now.minus(Duration.ofHours(48))
                .toEpochMilli();

        var resource = new LifecycleInventoryService.DiscoveredResource(
                LifecycleResourceType.WORKER_WORKTREE,
                "worktree-session-old",
                wtPath,
                List.of("session-old"),
                1024L,
                "main",
                lastMod,
                null
        );

        var service = new CleanupEligibilityService(new LifecyclePathVerifier(),
                policy,
                ProcessInspector.system());

        CleanupPlanEntry entry = service.evaluateResource(controlRoot, resource);

        assertEquals(CleanupClassification.CLEANUP_ELIGIBLE, entry.classification());
        assertTrue(entry.eligible());
        assertTrue(entry.reasons()
                .contains(CleanupReason.FINALIZED_AND_CLEAN.code()));
    }

    /**
     * Proves a worker worktree modified two hours ago is retained for diagnostics because its retention window is still active.
     */
    @Test
    void classifiesRecentWorkerWorktreeAsDiagnosticRetained(@TempDir Path tempDir) throws Exception {
        var controlRoot = tempDir.resolve(CONTROL_REPO);
        Files.createDirectories(controlRoot.resolve(".synesis"));
        Files.writeString(controlRoot.resolve(PROJECT_FILE),
                PROJECT_JSON);

        Path workspaceRoot = LifecyclePathVerifier.resolveWorkspaceRoot(controlRoot);
        var wtPath = workspaceRoot.resolve("worktrees/session-recent");
        Files.createDirectories(wtPath);

        Instant now = NOW;
        Clock fixedClock = Clock.fixed(now, ZoneId.of("UTC"));
        var policy = new RetentionPolicy(
                fixedClock,
                Duration.ofHours(24),
                Duration.ofHours(24),
                Duration.ofHours(24),
                Duration.ofDays(7),
                Duration.ofHours(1),
                3,
                2L * 1024 * 1024 * 1024
        );

        long lastMod = now.minus(Duration.ofHours(2))
                .toEpochMilli();

        var resource = new LifecycleInventoryService.DiscoveredResource(
                LifecycleResourceType.WORKER_WORKTREE,
                "worktree-session-recent",
                wtPath,
                List.of("session-recent"),
                1024L,
                "main",
                lastMod,
                null
        );

        var service = new CleanupEligibilityService(new LifecyclePathVerifier(),
                policy,
                ProcessInspector.system());

        CleanupPlanEntry entry = service.evaluateResource(controlRoot, resource);

        assertEquals(CleanupClassification.DIAGNOSTIC_RETAINED, entry.classification());
        assertFalse(entry.eligible());
        assertTrue(entry.reasons()
                .contains(CleanupReason.RETENTION_WINDOW_ACTIVE.code()));
    }

    /**
     * Proves an unlinked external workspace is classified as orphaned and not eligible because its durable record is missing.
     */
    @Test
    void classifiesUnlinkedWorkspaceAsOrphaned(@TempDir Path tempDir) throws Exception {
        var controlRoot = tempDir.resolve(CONTROL_REPO);
        Files.createDirectories(controlRoot.resolve(".synesis"));
        Files.writeString(controlRoot.resolve(PROJECT_FILE),
                PROJECT_JSON);

        Path workspaceRoot = LifecyclePathVerifier.resolveWorkspaceRoot(controlRoot);
        var unlinkedPath = workspaceRoot.resolve("worktrees/unlinked-999");
        Files.createDirectories(unlinkedPath);

        var resource = new LifecycleInventoryService.DiscoveredResource(
                LifecycleResourceType.UNLINKED_EXTERNAL_WORKSPACE,
                "unlinked-999",
                unlinkedPath,
                List.of("unlinked-999"),
                2048L,
                null,
                System.currentTimeMillis(),
                null
        );

        var service = new CleanupEligibilityService(new LifecyclePathVerifier(),
                new RetentionPolicy(),
                ProcessInspector.system());

        CleanupPlanEntry entry = service.evaluateResource(controlRoot, resource);

        assertEquals(CleanupClassification.ORPHANED, entry.classification());
        assertFalse(entry.eligible());
        assertTrue(entry.reasons()
                .contains(CleanupReason.DURABLE_RECORD_MISSING.code()));
    }

    /**
     * Proves a task snapshot is classified as protected and not eligible because snapshot cleanup is not supported.
     */
    @Test
    void classifiesSnapshotsAsProtectedAndNotDeletable(@TempDir Path tempDir) throws Exception {
        var controlRoot = tempDir.resolve(CONTROL_REPO);
        Files.createDirectories(controlRoot.resolve(".synesis"));
        Files.writeString(controlRoot.resolve(PROJECT_FILE),
                PROJECT_JSON);

        var snapPath = controlRoot.resolve(".synesis/local/snapshots/task-123.json");
        Files.createDirectories(snapPath.getParent());
        Files.writeString(snapPath, "{}");

        var resource = new LifecycleInventoryService.DiscoveredResource(
                LifecycleResourceType.TASK_SNAPSHOT,
                "task-123.json",
                snapPath,
                List.of("task-123.json"),
                512L,
                null,
                System.currentTimeMillis(),
                null
        );

        var service = new CleanupEligibilityService(new LifecyclePathVerifier(),
                new RetentionPolicy(),
                ProcessInspector.system());

        CleanupPlanEntry entry = service.evaluateResource(controlRoot, resource);

        assertEquals(CleanupClassification.PROTECTED, entry.classification());
        assertFalse(entry.eligible());
        assertTrue(entry.reasons()
                .contains(CleanupReason.SNAPSHOT_CLEANUP_NOT_SUPPORTED.code()));
    }

    // endregion
}
