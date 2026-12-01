package org.synesis.workspace.lifecycle.cleanup.execution;

import org.synesis.workspace.lifecycle.cleanup.inventory.LifecyclePathVerifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.lifecycle.ProjectAdministrativeLayout;

/**
 * Exercises lifecycle locks and concurrent cleanup coordination.
 */
class LockAndConcurrencyTest {

    // region Constants

    /**
     * Directory name of the initialised control checkout under the temporary directory.
     */
    private static final String CONTROL_REPO = "control-repo";

    /**
     * Plan id of the execution that takes the lock.
     */
    private static final String FIRST_PLAN = "plan-1";

    /**
     * Plan id of the execution that must be refused while the lock is held.
     */
    private static final String SECOND_PLAN = "plan-2";

    // endregion

    // region Tests

    /**
     * Proves a second acquisition fails while the lock is held and the lock file is gone after release.
     */
    @Test
    @SuppressWarnings("try")
    void locksExecutionAndFailsConcurrentAcquisition(@TempDir Path tempDir) throws Exception {
        var controlRoot = tempDir.resolve(CONTROL_REPO);
        Files.createDirectories(controlRoot);
        new ProjectApplicationService().init(controlRoot);

        try (CleanupExecutionLock _ = CleanupExecutionLock.acquire(controlRoot, FIRST_PLAN)) {
            // Concurrent acquire attempt must fail closed
            assertThrows(IOException.class, () -> CleanupExecutionLock.acquire(controlRoot, SECOND_PLAN));
        }

        // After lock1 closes, lock file should be released
        Path workspaceRoot = LifecyclePathVerifier.resolveWorkspaceRoot(controlRoot);
        var lockFile = workspaceRoot.resolve("admin/cleanup-execution.lock");
        assertFalse(Files.exists(lockFile));
    }

    /**
     * Proves a lock naming a dead process is taken over, rewritten, and again exclusive until released.
     */
    @Test
    @SuppressWarnings("try")
    void takesOverLockWhoseHolderProcessIsDead(@TempDir Path tempDir) throws Exception {
        Path controlRoot = initializedControlRoot(tempDir);
        Path lockFile = ProjectAdministrativeLayout.cleanupExecutionLock(controlRoot);
        Files.createDirectories(lockFile.getParent());
        Files.writeString(lockFile, "{\"pid\":9999999,\"processStartTime\":1,\"nonce\":\"dead\",\"acquiredAtEpochMillis\":2}");

        try (CleanupExecutionLock _ = CleanupExecutionLock.acquire(controlRoot, FIRST_PLAN)) {
            assertFalse(Files.readString(lockFile).contains("dead"));
            assertThrows(IOException.class, () -> CleanupExecutionLock.acquire(controlRoot, SECOND_PLAN));
        }
        assertFalse(Files.exists(lockFile));
    }

    /**
     * Proves a lock whose pid now belongs to a process that started later is taken over.
     */
    @Test
    @SuppressWarnings("try")
    void takesOverLockWhosePidNowBelongsToAnotherProcess(@TempDir Path tempDir) throws Exception {
        Path controlRoot = initializedControlRoot(tempDir);
        Path lockFile = ProjectAdministrativeLayout.cleanupExecutionLock(controlRoot);
        Files.createDirectories(lockFile.getParent());
        long pid = ProcessHandle.current().pid();
        Files.writeString(lockFile, "{\"pid\":" + pid + ",\"processStartTime\":1,\"nonce\":\"reused\",\"acquiredAtEpochMillis\":2}");

        try (CleanupExecutionLock _ = CleanupExecutionLock.acquire(controlRoot, FIRST_PLAN)) {
            assertFalse(Files.readString(lockFile).contains("reused"));
        }
    }

    /**
     * Proves a lock held by a live process, or one that is empty, malformed or without a usable pid, is never taken over and is left unchanged.
     */
    @Test
    void keepsBlockingWhenTheHolderIsAliveOrCannotBeDetermined(@TempDir Path tempDir) throws Exception {
        Path controlRoot = initializedControlRoot(tempDir);
        Path lockFile = ProjectAdministrativeLayout.cleanupExecutionLock(controlRoot);
        Files.createDirectories(lockFile.getParent());
        long pid = ProcessHandle.current().pid();
        long start = ProcessHandle.current().info().startInstant().orElseThrow().toEpochMilli();
        String[] contents = {
            "{\"pid\":" + pid + ",\"processStartTime\":" + start + ",\"acquiredAtEpochMillis\":" + (start + 5) + "}",
            "{\"pid\":" + pid + ",\"processStartTime\":7,\"acquiredAtEpochMillis\":7}",
            "{\"pid\":" + pid + "}",
            "",
            "not json",
            "{\"planId\":\"no-pid\"}",
            "{\"pid\":0}"
        };
        for (String content : contents) {
            Files.writeString(lockFile, content);
            assertThrows(IOException.class, () -> CleanupExecutionLock.acquire(controlRoot, FIRST_PLAN), content);
            assertEquals(content, Files.readString(lockFile));
        }
    }

    // endregion

    // region Helpers

    /**
     * Creates and initialises a control checkout under the temporary directory.
     */
    private static Path initializedControlRoot(Path tempDir) throws Exception {
        var controlRoot = tempDir.resolve(CONTROL_REPO);
        Files.createDirectories(controlRoot);
        new ProjectApplicationService().init(controlRoot);
        return controlRoot;
    }

    // endregion
}
