package org.synesis.link.session;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Small synchronized liveness state machine with one one-shot schedule.
 *
 * <p>The transport invokes {@link #validPeerActivity()} only after validating the current session and heartbeat
 * sequence. Local writes never call it. Delayed callbacks derive state from elapsed monotonic time, so scheduler pauses
 * cannot leave an expired session in SUSPECT. Transitions are selected under the lock and delivered outside it,
 * through the dispatcher, so a listener can never block the state machine.</p>
 */
public final class LivenessTracker {

    // region Fields

    /**
     * Timing policy.
     */
    private final LivenessConfiguration configuration;

    /**
     * Monotonic time source.
     */
    private final MonotonicClock clock;

    /**
     * Schedules the next tick.
     */
    private final LivenessScheduler scheduler;

    /**
     * Receives heartbeat and expiry actions.
     */
    private final Sink sink;

    /**
     * Delivers transitions to listeners.
     */
    private final LivenessEventDispatcher dispatcher;

    /**
     * Transition listeners.
     */
    private final List<LivenessListener> listeners = new CopyOnWriteArrayList<>();

    /**
     * Guards every mutable field below.
     */
    private final Object lock = new Object();

    /**
     * The current state.
     */
    private LivenessState state = LivenessState.CONNECTING;

    /**
     * Whether ticks are scheduled.
     */
    private boolean running;

    /**
     * When valid peer activity was last seen, from the clock.
     */
    private long lastActivity;

    /**
     * The pending tick, or {@code null}.
     */
    private Cancellable scheduled;

    /**
     * Heartbeats accepted for transport write.
     */
    private long heartbeatSent;

    /**
     * Newest valid heartbeats received.
     */
    private long heartbeatReceived;

    /**
     * Newest valid acknowledgements received.
     */
    private long heartbeatAcknowledged;

    /**
     * Duplicate or stale sequence observations.
     */
    private long duplicateOrStale;

    /**
     * Failed heartbeat writes.
     */
    private long sendFailures;

    /**
     * LIVE to SUSPECT transitions.
     */
    private long liveToSuspect;

    /**
     * SUSPECT to LIVE recoveries.
     */
    private long suspectToLive;

    /**
     * SUSPECT to EXPIRED transitions.
     */
    private long suspectToExpired;

    /**
     * Terminal transitions selected.
     */
    private long terminalTransitions;

    /**
     * Events the dispatcher dropped.
     */
    private long dropped;

    /**
     * The latest round-trip sample, in nanoseconds.
     */
    private long rttNanos;

    // endregion

    // region Constructors

    /**
     * Creates a tracker from plain callbacks, for tests.
     *
     * @param configuration liveness configuration parameters
     * @param clock         monotonic time source
     * @param scheduler     liveness scheduler
     * @param heartbeat     runs when a heartbeat is due
     * @param expiry        runs when the session expires
     * @param event         optional transition consumer
     * @param dispatch      event dispatcher returning whether it accepted the event
     */
    LivenessTracker(LivenessConfiguration configuration, MonotonicClock clock, LivenessScheduler scheduler, Runnable heartbeat, Runnable expiry, Consumer<LivenessTransition> event,
            Function<Runnable, Boolean> dispatch) {
        this(configuration, clock, scheduler, new Sink() {
            @Override
            public void heartbeatDue() {
                heartbeat.run();
            }

            @Override
            public void expired() {
                expiry.run();
            }
        }, event, dispatch::apply);
    }

    /**
     * Creates a new liveness tracker.
     *
     * @param configuration liveness configuration parameters
     * @param clock         monotonic time source
     * @param scheduler     liveness scheduler
     * @param sink          liveness sink callbacks
     * @param event         optional transition consumer
     * @param dispatcher    event dispatcher
     */
    public LivenessTracker(LivenessConfiguration configuration, MonotonicClock clock, LivenessScheduler scheduler, Sink sink, Consumer<LivenessTransition> event,
            LivenessEventDispatcher dispatcher) {
        this.configuration = configuration;
        this.clock = clock;
        this.scheduler = scheduler;
        this.sink = sink;
        this.dispatcher = dispatcher;
        if (event != null) {
            listeners.add(event::accept);
        }
    }

    // endregion

    // region State machine

    /**
     * Starts tracking session liveness.
     */
    public void start() {
        LivenessTransition transition;
        synchronized (lock) {
            if (running || state != LivenessState.CONNECTING) {
                return;
            }

            running = true;
            lastActivity = clock.nanoTime();
            transition = transitionLocked(LivenessState.LIVE, 0);
            scheduleLocked();
        }
        emit(transition);
    }

    /**
     * Records valid peer activity.
     */
    public void validPeerActivity() {
        LivenessTransition transition = null;
        synchronized (lock) {
            if (!running || isTerminal(state)) {
                return;
            }

            lastActivity = clock.nanoTime();
            if (state == LivenessState.SUSPECT) {
                transition = transitionLocked(LivenessState.LIVE, 0);
            }
        }
        if (transition != null) {
            emit(transition);
        }
    }

    /**
     * Stops tracking session liveness and transitions to a terminal state.
     *
     * @param terminal terminal liveness state
     * @throws IllegalArgumentException when {@code terminal} is not terminal and the tracker is not already stopped
     */
    public void stop(LivenessState terminal) {
        LivenessTransition transition;
        synchronized (lock) {
            if (isTerminal(state)) {
                return;
            }

            if (!isTerminal(terminal)) {
                throw new IllegalArgumentException("stop requires terminal state");
            }

            running = false;
            if (scheduled != null) {
                scheduled.cancel();
            }
            scheduled = null;
            transition = transitionLocked(terminal, 0);
        }
        emit(transition);
    }

    // endregion

    // region Listeners

    /**
     * Adds a listener for liveness state transitions; after a terminal state there is nothing left to hear.
     *
     * @param listener liveness transition listener
     */
    public void addListener(LivenessListener listener) {
        if (listener == null) {
            throw new NullPointerException("listener");
        }

        synchronized (lock) {
            if (!isTerminal(state)) {
                listeners.add(listener);
            }
        }
    }

    /**
     * Removes a listener for liveness state transitions.
     *
     * @param listener liveness transition listener
     */
    public void removeListener(LivenessListener listener) {
        listeners.remove(listener);
    }

    // endregion

    // region Metrics

    /**
     * Records a sent heartbeat message.
     */
    public void recordHeartbeatSent() {
        synchronized (lock) {
            heartbeatSent++;
        }
    }

    /**
     * Records a received heartbeat message.
     *
     * @param newest whether this is the newest expected heartbeat
     */
    public void recordHeartbeatReceived(boolean newest) {
        synchronized (lock) {
            if (newest) {
                heartbeatReceived++;
            } else {
                duplicateOrStale++;
            }
        }
    }

    /**
     * Records an acknowledged heartbeat message.
     *
     * @param newest whether this is the newest expected acknowledgment
     */
    public void recordAcknowledged(boolean newest) {
        synchronized (lock) {
            if (newest) {
                heartbeatAcknowledged++;
            } else {
                duplicateOrStale++;
            }
        }
    }

    /**
     * Records a send failure event.
     */
    public void recordSendFailure() {
        synchronized (lock) {
            sendFailures++;
        }
    }

    /**
     * Records a round-trip time sample in nanoseconds; a negative sample is ignored.
     *
     * @param nanos round-trip time in nanoseconds
     */
    public void recordRtt(long nanos) {
        synchronized (lock) {
            if (nanos >= 0) {
                rttNanos = nanos;
            }
        }
    }

    /**
     * Returns the current liveness state.
     *
     * @return current liveness state
     */
    public LivenessState state() {
        synchronized (lock) {
            return state;
        }
    }

    /**
     * Returns whether liveness tracking is currently active.
     *
     * @return true if running, false otherwise
     */
    public boolean isRunning() {
        synchronized (lock) {
            return running;
        }
    }

    /**
     * Returns snapshot metrics of session liveness.
     *
     * @return snapshot metrics
     */
    public LivenessMetrics metrics() {
        synchronized (lock) {
            var age = running ? Math.max(0, clock.nanoTime() - lastActivity) : 0;
            return new LivenessMetrics(heartbeatSent, heartbeatReceived, heartbeatAcknowledged, duplicateOrStale, sendFailures, Duration.ofNanos(age),
                    Duration.ofNanos(Math.max(0, rttNanos)), liveToSuspect, suspectToLive, suspectToExpired, dropped, terminalTransitions);
        }
    }

    // endregion

    // region Private helpers

    /**
     * Returns whether a state ends the session.
     *
     * @param value the state
     * @return true for expiry, every closure and failure
     */
    private static boolean isTerminal(LivenessState value) {
        return switch (value) {
            case EXPIRED, CLOSED_GRACEFULLY, CLOSED_BY_PEER, CLOSED_BY_PROTOCOL, FAILED -> true;
            case CONNECTING, LIVE, SUSPECT -> false;
        };
    }

    /**
     * Derives the state from elapsed silence, then either expires the session or schedules the next tick and asks for a
     * heartbeat.
     */
    private void tick() {
        LivenessTransition first = null;
        LivenessTransition second = null;
        var expire = false;
        var heartbeat = false;
        synchronized (lock) {
            scheduled = null;
            if (!running) {
                return;
            }

            var elapsed = Math.max(0, clock.nanoTime() - lastActivity);
            if (elapsed >= configuration.expiryTimeout().toNanos()) {
                if (state == LivenessState.LIVE) {
                    first = transitionLocked(LivenessState.SUSPECT, elapsed);
                }
                if (state == LivenessState.SUSPECT) {
                    second = transitionLocked(LivenessState.EXPIRED, elapsed);
                }
                running = false;
                expire = true;
            } else {
                if (elapsed >= configuration.suspicionTimeout().toNanos() && state == LivenessState.LIVE) {
                    first = transitionLocked(LivenessState.SUSPECT, elapsed);
                }
                scheduleLocked();
                heartbeat = true;
            }
        }
        if (first != null) {
            emit(first);
        }
        if (second != null) {
            emit(second);
        }
        if (expire) {
            sink.expired();
        }
        if (heartbeat) {
            sink.heartbeatDue();
        }
    }

    /**
     * Schedules the next tick one heartbeat interval from now.
     */
    private void scheduleLocked() {
        scheduled = scheduler.schedule(this::tick, configuration.heartbeatInterval());
    }

    /**
     * Moves to the next state and counts the transition.
     *
     * @param next    the new state
     * @param elapsed peer silence at selection, in nanoseconds
     * @return the transition to emit
     */
    private LivenessTransition transitionLocked(LivenessState next, long elapsed) {
        var previous = state;
        state = next;
        if (previous == LivenessState.LIVE && next == LivenessState.SUSPECT) {
            liveToSuspect++;
        }
        if (previous == LivenessState.SUSPECT && next == LivenessState.LIVE) {
            suspectToLive++;
        }
        if (previous == LivenessState.SUSPECT && next == LivenessState.EXPIRED) {
            suspectToExpired++;
        }
        if (isTerminal(next)) {
            terminalTransitions++;
        }
        return new LivenessTransition(previous, next, Duration.ofNanos(Math.max(0, elapsed)));
    }

    /**
     * Dispatches a transition to every listener, isolating listener failures and counting dropped events.
     *
     * @param transition the transition
     */
    private void emit(LivenessTransition transition) {
        for (var listener : listeners) {
            var accepted = dispatcher.dispatch(() -> {
                try {
                    listener.onTransition(transition);
                } catch (RuntimeException ignored) {
                    // A throwing listener must not reach protocol state
                }
            });
            if (!accepted) {
                synchronized (lock) {
                    dropped++;
                }
            }
        }
    }

    // endregion

    /**
     * Callback sink for liveness actions.
     */
    public interface Sink {

        /**
         * Invoked when a heartbeat is due.
         */
        void heartbeatDue();

        /**
         * Invoked when the session has expired.
         */
        void expired();
    }
}
