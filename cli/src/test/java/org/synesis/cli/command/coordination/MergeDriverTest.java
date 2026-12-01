package org.synesis.cli.command.coordination;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * A member's entry makes the leader run one integration pass shortly after, with no agent calling in, and never two
 * at once.
 */
final class MergeDriverTest {

    // region Tests

    /**
     * Proves that three member entries in a burst run exactly one pass, and not before the delay has passed.
     */
    @Test
    void aBurstOfMemberEntriesRunsOnePassAfterTheDelay() throws Exception {
        AtomicInteger passes = new AtomicInteger();
        CountDownLatch ran = new CountDownLatch(1);
        try (var driver = new MergeDriver(() -> {
            passes.incrementAndGet();
            ran.countDown();
        }, 150)) {
            var begin = System.nanoTime();
            driver.onMemberEntry();
            driver.onMemberEntry();
            driver.onMemberEntry();
            assertEquals(0, passes.get(), "the pass waits for the delay");

            assertTrue(ran.await(10, TimeUnit.SECONDS));
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin) >= 100);
            Thread.sleep(400);

            assertEquals(1, passes.get());
        }
    }

    /**
     * Proves that entries arriving during a pass are coalesced into one further pass that starts only after the first
     * ends.
     */
    @Test
    void anEntryDuringAPassRunsOneMorePassAfterItAndNeverTwoAtOnce() throws Exception {
        AtomicInteger passes = new AtomicInteger();
        AtomicInteger running = new AtomicInteger();
        AtomicInteger overlap = new AtomicInteger();
        CountDownLatch inFirstPass = new CountDownLatch(1);
        CountDownLatch finishFirstPass = new CountDownLatch(1);
        CountDownLatch secondPass = new CountDownLatch(1);
        try (var driver = new MergeDriver(() -> {
            if (running.incrementAndGet() > 1) {
                overlap.incrementAndGet();
            }
            try {
                if (passes.incrementAndGet() == 1) {
                    inFirstPass.countDown();
                    finishFirstPass.await(10, TimeUnit.SECONDS);
                } else {
                    secondPass.countDown();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                running.decrementAndGet();
            }
        }, 20)) {
            driver.onMemberEntry();
            assertTrue(inFirstPass.await(10, TimeUnit.SECONDS));

            driver.onMemberEntry();
            driver.onMemberEntry();
            finishFirstPass.countDown();

            assertTrue(secondPass.await(10, TimeUnit.SECONDS));
            Thread.sleep(300);
            assertEquals(2, passes.get());
            assertEquals(0, overlap.get());
        }
    }

    /**
     * Proves that a repeating driver runs passes on its own, with no member entry.
     */
    @Test
    void aRepeatingDriverRunsPassesWithNoMemberEntry() throws Exception {
        CountDownLatch twoPasses = new CountDownLatch(2);
        try (MergeDriver _ = new MergeDriver(twoPasses::countDown, 10).repeatEvery(50)) {
            assertTrue(twoPasses.await(10, TimeUnit.SECONDS), "accepted member work is merged although no member entry follows it");
        }
    }

    /**
     * Proves that an entry reported after the driver is closed is ignored without failing and runs no pass.
     */
    @Test
    void anEntryAfterCloseIsIgnoredRatherThanFailingTheLogThatReportsIt() {
        AtomicInteger passes = new AtomicInteger();
        var driver = new MergeDriver(passes::incrementAndGet, 1);
        driver.close();

        org.junit.jupiter.api.Assertions.assertDoesNotThrow(driver::onMemberEntry, "the log and the code exchange outlive the driver by a moment and must not fail");
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(driver::onMemberEntry);
        assertEquals(0, passes.get());
    }

    /**
     * Proves that closing the driver waits for a running pass to end, even one that ignores interrupts.
     */
    @Test
    void closeReturnsOnlyAfterAPassThatIsRunningHasEnded() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        AtomicInteger ended = new AtomicInteger();
        var driver = new MergeDriver(() -> {
            started.countDown();
            var until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300);
            while (System.nanoTime() < until) {
                Thread.onSpinWait(); // a pass that does not stop at an interrupt, as one inside a Git call may not
            }
            ended.incrementAndGet();
        }, 1);
        driver.onMemberEntry();
        assertTrue(started.await(10, TimeUnit.SECONDS));

        driver.close();

        assertEquals(1, ended.get(), "a pass still writing to the project after close races whoever removes or reuses the folder");
    }

    // endregion
}