package org.synesis.cli.command.coordination;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Proves closing the merge driver lets a running pass finish its writes instead of interrupting it, and drops a pass
 * that has not started.
 */
final class MergeDriverProposalFixTest {

    /**
     * How long the test pass works, long enough for close to arrive while it runs.
     */
    private static final long PASS_MILLIS = 300;

    /**
     * A pass that stops at an interrupt, as a file write or Git call can, ends normally when the driver closes.
     *
     * @throws Exception when the pass does not start
     */
    @Test
    void closeDoesNotInterruptARunningPass() throws Exception {
        var started = new CountDownLatch(1);
        var interrupted = new AtomicBoolean();
        var ended = new AtomicInteger();
        var driver = new MergeDriver(() -> {
            started.countDown();
            try {
                Thread.sleep(PASS_MILLIS);
                ended.incrementAndGet();
            } catch (InterruptedException stopped) {
                interrupted.set(true);
            }
        }, 1);
        driver.onMemberEntry();
        assertTrue(started.await(10, TimeUnit.SECONDS));

        driver.close();

        assertFalse(interrupted.get(), "close interrupted a pass that was mid-write");
        assertEquals(1, ended.get());
    }

    /**
     * A pass still waiting out its delay is dropped, so close does not wait for it or run it.
     */
    @Test
    void closeDropsAPassThatHasNotStarted() {
        var passes = new AtomicInteger();
        var driver = new MergeDriver(passes::incrementAndGet, TimeUnit.MINUTES.toMillis(1));
        driver.onMemberEntry();

        var before = System.nanoTime();
        driver.close();

        assertTrue(System.nanoTime() - before < TimeUnit.SECONDS.toNanos(10), "close waited for a pass that had not started");
        assertEquals(0, passes.get());
    }
}
