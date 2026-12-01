package org.synesis.workspace.transport.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A dropped link is dialed again with a delay that doubles to a ceiling, for as long as the peer is wanted and not a
 * moment longer (ADR-0098).
 */
@Timeout(60)
final class RedialerTest {

    // region Constants

    /**
     * The delay before the first redial.
     */
    private static final Duration FIRST = Duration.ofMillis(20);

    /**
     * The ceiling that the doubling delay never exceeds.
     */
    private static final Duration CAP = Duration.ofMillis(80);

    // endregion

    // region Fields

    /**
     * The {@link System#nanoTime} of every dial attempt, in order.
     */
    private final List<Long> attemptTimes = new CopyOnWriteArrayList<>();

    /**
     * The lines the redialer wrote to its journal.
     */
    private final List<String> journal = new CopyOnWriteArrayList<>();

    // endregion

    // region Tests

    /**
     * Proves that the delay doubles from the first value up to the ceiling and stays there while the peer is wanted,
     * and that only the first failure is journalled.
     */
    @Test
    void theDelayDoublesFromTheFirstUpToTheCeilingAndStaysThereWhileThePeerIsWanted() throws Exception {
        try (Redialer redialer = redialer(() -> true, () -> {
            throw new IllegalStateException("no route");
        })) {
            redialer.start();
            await(() -> attemptTimes.size() >= 7);
        }

        var gapsMillis = new long[attemptTimes.size() - 1];
        for (int index = 0; index < gapsMillis.length; index++) {
            gapsMillis[index] = TimeUnit.NANOSECONDS.toMillis(attemptTimes.get(index + 1) - attemptTimes.get(index));
        }
        // 20 ms, then 40, then 80 and 80 again: never shorter than the delay set, never much longer than the ceiling.
        assertTrue(gapsMillis[0] >= 35, "second delay doubled: " + gapsMillis[0]);
        assertTrue(gapsMillis[1] >= 75, "third delay doubled again: " + gapsMillis[1]);
        for (int index = 2; index < gapsMillis.length; index++) {
            assertTrue(gapsMillis[index] >= 75 && gapsMillis[index] < 1_000, "capped delay: " + gapsMillis[index]);
        }
        assertEquals(1, journal.stream().filter(line -> line.startsWith("REDIAL_FAILED")).count(), "only the first failure is written");
    }

    /**
     * Proves that the redialer stops as soon as the peer is no longer wanted, journals the stop and dials nothing
     * more.
     */
    @Test
    void itStopsAtOnceWhenThePeerIsNoLongerWantedAndDialsNothingMore() throws Exception {
        var wanted = new AtomicBoolean(true);
        try (Redialer redialer = redialer(wanted::get, () -> {
            throw new IllegalStateException("no route");
        })) {
            redialer.start();
            await(() -> attemptTimes.size() >= 2);
            wanted.set(false);
            await(() -> journal.stream().anyMatch(line -> line.startsWith("REDIAL_STOPPED")));
            int dialed = attemptTimes.size();
            Thread.sleep(300);

            assertEquals(dialed, attemptTimes.size());
        }
    }

    /**
     * Proves that a peer that is not wanted from the start is never dialed.
     */
    @Test
    void aPeerNotWantedFromTheStartIsNeverDialed() throws Exception {
        try (Redialer redialer = redialer(() -> false, () -> {
            throw new AssertionError("must not dial");
        })) {
            redialer.start();
            await(() -> !journal.isEmpty());
            Thread.sleep(100);

            assertEquals(0, attemptTimes.size());
        }
    }

    /**
     * Proves that a successful dial ends the loop, and that a start requested during that dial triggers exactly one
     * more dial.
     */
    @Test
    void aSuccessfulDialEndsTheLoopAndAStartWhileItRunsFollowsItWithAFreshOne() throws Exception {
        var dials = new AtomicInteger();
        Redialer[] holder = new Redialer[1];
        try (Redialer redialer = redialer(() -> true, () -> {
            if (dials.incrementAndGet() == 1) {
                // The new session ended while its own dial was still being handed over.
                holder[0].start();
            }
        })) {
            holder[0] = redialer;
            redialer.start();
            await(() -> dials.get() == 2);
            Thread.sleep(300);

            assertEquals(2, dials.get(), "one dial per request, none after");
        }
    }

    /**
     * Proves that closing the redialer cancels pending attempts, allowing at most one already in flight.
     */
    @Test
    void closingStopsAnythingStillScheduled() throws Exception {
        Redialer redialer = redialer(() -> true, () -> {
            throw new IllegalStateException("no route");
        });
        redialer.start();
        await(() -> attemptTimes.size() >= 1);
        redialer.close();
        int dialed = attemptTimes.size();
        Thread.sleep(300);

        assertTrue(attemptTimes.size() <= dialed + 1);
    }

    // endregion

    // region Helpers

    /**
     * Polls for up to twenty seconds until {@code condition} holds and then asserts it.
     */
    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(condition.getAsBoolean(), "condition not reached");
    }

    /**
     * Builds a redialer that records each attempt before calling {@code dial}.
     */
    private Redialer redialer(BooleanSupplier wanted, Redialer.Dial dial) {
        return new Redialer(wanted, () -> {
            attemptTimes.add(System.nanoTime());
            dial.dial();
        }, FIRST, CAP, journal::add);
    }

    // endregion
}
