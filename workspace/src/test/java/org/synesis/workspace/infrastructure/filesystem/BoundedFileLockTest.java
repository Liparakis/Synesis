package org.synesis.workspace.infrastructure.filesystem;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies bounded cross-thread contention for process-safe file locks.
 */
final class BoundedFileLockTest {

    // region Fields

    /**
     * The temporary directory that holds the lock file of each test.
     */
    @TempDir
    Path tempDirectory;

    // endregion

    // region Tests

    /**
     * Proves that a second thread blocks while the first holds the lock and acquires it only after the owner releases
     * it.
     */
    @Test
    void secondThreadWaitsUntilCurrentOwnerReleasesTheLock() throws Exception {
        Path lockFile = tempDirectory.resolve("workspace.lock");
        var first = BoundedFileLock.acquire(lockFile, Duration.ofSeconds(2));
        var workers = Executors.newSingleThreadExecutor();
        var attempting = new CountDownLatch(1);
        try {
            var second = workers.submit(() -> {
                attempting.countDown();
                try (BoundedFileLock lock = BoundedFileLock.acquire(lockFile, Duration.ofSeconds(2))) {
                    return lock.isHeld();
                }
            });
            assertTrue(attempting.await(1, TimeUnit.SECONDS));
            Thread.sleep(100L);
            assertFalse(second.isDone());
            first.close();
            assertTrue(second.get(2, TimeUnit.SECONDS));
        } finally {
            first.close();
            workers.shutdownNow();
        }
    }

    /**
     * Proves that acquiring a held lock fails with an {@code IOException} once the configured wait bound has passed.
     */
    @Test
    void heldLockFailsAfterTheConfiguredBound() throws Exception {
        Path lockFile = tempDirectory.resolve("workspace.lock");
        try (BoundedFileLock lock = BoundedFileLock.acquire(lockFile, Duration.ofSeconds(1))) {
            assertTrue(lock.isHeld());
            assertThrows(IOException.class, () -> BoundedFileLock.acquire(lockFile, Duration.ofMillis(100)));
        }
    }

    // endregion
}
