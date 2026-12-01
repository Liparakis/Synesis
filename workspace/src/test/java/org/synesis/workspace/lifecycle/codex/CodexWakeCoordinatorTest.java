package org.synesis.workspace.lifecycle.codex;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies bounded event-driven wake relay lifetime and durable-event detection.
 */
class CodexWakeCoordinatorTest {

    // region Fields

    /**
     * Temporary directory holding the watched events directory.
     */
    @TempDir
    Path temp;

    // endregion

    // region Tests

    /**
     * Proves the relay scans once on start and again when a durable event file appears, stays alive meanwhile, and stops when closed.
     */
    @Test
    void durableEventTriggersOneScanAndCloseStopsRelay() throws Exception {
        var scans = new AtomicInteger();
        var events = Files.createDirectories(temp.resolve("events"));
        var coordinator = new CodexWakeCoordinator(temp, events,
                scans::incrementAndGet);
        coordinator.start();
        try {
            awaitAtLeast(scans, 1);
            Files.writeString(events.resolve("00000000000000000001.sce"), "event");
            awaitAtLeast(scans, 2);
            assertTrue(coordinator.isAlive());
        } finally {
            coordinator.close();
        }
        assertFalse(coordinator.isAlive());
    }

    // endregion

    // region Helpers

    /**
     * Waits up to three seconds for the scan counter to reach the expected count and fails the test if it does not.
     */
    private static void awaitAtLeast(AtomicInteger scans, int expected) throws Exception {
        long deadline = System.nanoTime() + 3_000_000_000L;
        while (scans.get() < expected && System.nanoTime() < deadline) {
            Thread.sleep(10L);
        }
        assertTrue(scans.get() >= expected, "timed out waiting for relay scan");
    }

    // endregion
}
