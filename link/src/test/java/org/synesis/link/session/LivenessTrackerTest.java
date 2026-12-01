package org.synesis.link.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;


/**
 * Deterministic tests for liveness timing and terminal transitions.
 */
final class LivenessTrackerTest {

    // region Constants

    /**
     * The config.
     */
    private static final LivenessConfiguration CONFIG = new LivenessConfiguration(Duration.ofSeconds(1), Duration.ofSeconds(3), Duration.ofSeconds(5), true);

    // endregion

    // region Helpers

    /**
     * Returns a sink that runs the given callbacks.
     */
    private static LivenessTracker.Sink sink(Runnable heartbeat, Runnable expiry) {
        return new LivenessTracker.Sink() {
            @Override
            public void heartbeatDue() {
                heartbeat.run();
            }

            @Override
            public void expired() {
                expiry.run();
            }
        };
    }

    /**
     * Returns the tracker.
     */
    private static LivenessTracker tracker(ManualClock clock, ManualScheduler scheduler, List<LivenessTransition> events) {
        return new LivenessTracker(CONFIG, clock, scheduler, sink(() -> {
        }, () -> {
        }), events::add, action -> {
            action.run();
            return true;
        });
    }

    // endregion

    // region Tests

    /**
     * Proves that a configuration with a zero interval or timeouts that do not grow in order is refused.
     */
    @Test
    void timingRelationshipsAreValidated() {
        assertThrows(IllegalArgumentException.class, () -> new LivenessConfiguration(Duration.ZERO, Duration.ofSeconds(2), Duration.ofSeconds(3), true));
        assertThrows(IllegalArgumentException.class, () -> new LivenessConfiguration(Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(3), true));
        assertThrows(IllegalArgumentException.class, () -> new LivenessConfiguration(Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(2), true));
    }

    /**
     * Proves that starting the tracker twice makes the session live once, records one transition and schedules one
     * heartbeat.
     */
    @Test
    void readinessStartsLiveOnceAndSchedulesOneHeartbeat() {
        var clock = new ManualClock();
        var scheduler = new ManualScheduler(clock);
        List<LivenessTransition> events = new ArrayList<>();
        LivenessTracker tracker = tracker(clock, scheduler, events);

        tracker.start();
        tracker.start();

        assertEquals(LivenessState.LIVE, tracker.state());
        assertEquals(1, events.size());
        assertEquals(LivenessState.LIVE, events.getFirst().to());
        assertEquals(1, scheduler.pending());
    }

    /**
     * Proves that a suspect session becomes live again when the peer shows valid activity before it expires.
     */
    @Test
    void suspectRecoversFromFreshPeerActivityBeforeExpiry() {
        var clock = new ManualClock();
        var scheduler = new ManualScheduler(clock);
        List<LivenessTransition> events = new ArrayList<>();
        LivenessTracker tracker = tracker(clock, scheduler, events);
        tracker.start();

        clock.advance(Duration.ofSeconds(3));
        scheduler.runDue();
        assertEquals(LivenessState.SUSPECT, tracker.state());
        tracker.validPeerActivity();

        assertEquals(LivenessState.LIVE, tracker.state());
        assertEquals(1, tracker.metrics().suspectToLiveCount());
    }

    /**
     * Proves that a session that is not heard from for long passes through suspect to expired once, that later
     * activity does not revive it, and that the expiry callback runs once.
     */
    @Test
    void delayedCallbackEmitsSuspectThenIrreversibleExpiryExactlyOnce() {
        var clock = new ManualClock();
        var scheduler = new ManualScheduler(clock);
        List<LivenessTransition> events = new ArrayList<>();
        int[] expiries = {0};
        var tracker = new LivenessTracker(CONFIG, clock, scheduler, sink(() -> {
        }, () -> expiries[0]++), events::add, action -> {
            action.run();
            return true;
        });
        tracker.start();

        clock.advance(Duration.ofSeconds(10));
        scheduler.runDue();
        tracker.validPeerActivity();
        scheduler.runDue();

        assertEquals(LivenessState.EXPIRED, tracker.state());
        assertEquals(1, expiries[0]);
        assertEquals(1, tracker.metrics().suspectToExpiredCount());
        assertEquals(List.of(LivenessState.LIVE, LivenessState.SUSPECT, LivenessState.EXPIRED), events.stream().map(LivenessTransition::to).toList());
        assertFalse(tracker.isRunning());
    }

    /**
     * Proves that stopping the tracker cancels its schedule, that a second stop and later activity change nothing,
     * and that one terminal transition is counted.
     */
    @Test
    void terminalStopCancelsScheduleAndLateActivityCannotRecover() {
        var clock = new ManualClock();
        var scheduler = new ManualScheduler(clock);
        List<LivenessTransition> events = new ArrayList<>();
        LivenessTracker tracker = tracker(clock, scheduler, events);
        tracker.start();
        tracker.stop(LivenessState.CLOSED_GRACEFULLY);
        tracker.stop(LivenessState.FAILED);
        tracker.validPeerActivity();

        assertEquals(LivenessState.CLOSED_GRACEFULLY, tracker.state());
        assertEquals(0, scheduler.pending());
        assertEquals(1, events.stream().filter(event -> event.to() == LivenessState.CLOSED_GRACEFULLY).count());
        assertEquals(1, tracker.metrics().terminalTransitionCount());
    }

    // endregion

    // region Nested types

    /**
     * Provides deterministic monotonic time to liveness tests.
     */
    private static final class ManualClock implements MonotonicClock {

        /**
         * The nanos.
         */
        private long nanos;

        /**
         * Returns the nano time.
         */
        @Override
        public long nanoTime() {
            return nanos;
        }

        /**
         * Advances the amount.
         */
        private void advance(Duration amount) {
            nanos += amount.toNanos();
        }
    }

    /**
     * Runs scheduled liveness callbacks under test control.
     */
    private static final class ManualScheduler implements LivenessScheduler {

        /**
         * The clock.
         */
        private final ManualClock clock;

        /**
         * The tasks.
         */
        private final List<Task> tasks = new ArrayList<>();

        /**
         * Creates the manual scheduler.
         */
        private ManualScheduler(ManualClock clock) {
            this.clock = clock;
        }

        /**
         * Schedules the action.
         */
        @Override
        public Cancellable schedule(Runnable action, Duration delay) {
            var task = new Task(clock.nanoTime() + delay.toNanos(), action);
            tasks.add(task);
            return task;
        }

        /**
         * Runs the due.
         */
        private void runDue() {
            List<Task> due = tasks.stream().filter(task -> !task.cancelled && task.at <= clock.nanoTime()).toList();
            tasks.removeAll(due);
            due.forEach(task -> task.action.run());
        }

        /**
         * Returns the pending.
         */
        private int pending() {
            return (int) tasks.stream().filter(task -> !task.cancelled).count();
        }

        /**
         * Represents one cancellable scheduled liveness callback.
         */
        private static final class Task implements Cancellable {

            /**
             * The at.
             */
            private final long at;

            /**
             * The action.
             */
            private final Runnable action;

            /**
             * The cancelled.
             */
            private boolean cancelled;

            /**
             * Creates the task.
             */
            private Task(long at, Runnable action) {
                this.at = at;
                this.action = action;
            }

            /**
             * Cancels.
             */
            @Override
            public void cancel() {
                cancelled = true;
            }
        }
    }

    // endregion
}
