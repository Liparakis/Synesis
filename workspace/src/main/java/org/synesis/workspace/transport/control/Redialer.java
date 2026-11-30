package org.synesis.workspace.transport.control;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Dials a peer again after a session to it ended, with a delay that doubles from {@code first} up to {@code cap}
 * between attempts, for as long as the caller still wants the peer (ADR-0098: laptops sleep, and a dropped link
 * must come back without a person creating a new invitation).
 *
 * <p>One loop runs at a time. {@link #start()} while it runs asks for another loop to follow it, so a session that
 * ends while its own dial is still being handed over is not forgotten. A dial that succeeds ends the loop: the new
 * session ends in turn, and its owner calls {@link #start()} again. The caller's {@code wanted} rule is read
 * before every attempt; once it says no the loop ends and nothing dials until {@link #start()} is called again,
 * so a peer that is no longer the leader or a member is never dialed.
 *
 * <p>Thread-safe. Attempts run one at a time on a thread of their own, which a dial may block.
 */
final class Redialer implements AutoCloseable {

    // region Fields

    /**
     * Whether the peer is still to be redialed, read before every attempt.
     */
    private final BooleanSupplier wanted;

    /**
     * One redial attempt.
     */
    private final Dial dial;

    /**
     * The delay before the first attempt.
     */
    private final Duration first;

    /**
     * The longest delay between attempts.
     */
    private final Duration cap;

    /**
     * Receives one line per outcome.
     */
    private final Consumer<String> journal;

    /**
     * Runs attempts one at a time on a daemon thread, which a dial may block.
     */
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        var thread = new Thread(runnable, "synesis-link-redial");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * Whether a round of attempts is under way. Guarded by this object's monitor.
     */
    private boolean running;

    /**
     * Whether another round was asked for while one ran. Guarded by this object's monitor.
     */
    private boolean again;

    /**
     * Set once by {@link #close()}. Guarded by this object's monitor.
     */
    private boolean closed;

    /**
     * The delay before the next attempt, doubling up to {@link #cap}. Guarded by this object's monitor.
     */
    private Duration delay;

    /**
     * The attempts made in this round; only the attempt thread changes it during a round.
     */
    private int attempts;

    // endregion

    // region Constructors

    /**
     * Creates a redialer that does nothing until started.
     *
     * @param wanted  whether the peer is still to be redialed
     * @param dial    one attempt
     * @param first   the delay before the first attempt
     * @param cap     the longest delay between attempts
     * @param journal receives one line per outcome
     */
    Redialer(BooleanSupplier wanted, Dial dial, Duration first, Duration cap, Consumer<String> journal) {
        this.wanted = wanted;
        this.dial = dial;
        this.first = first;
        this.cap = cap;
        this.journal = journal;
    }

    // endregion

    // region Public methods

    /**
     * Stops redialing for good and ends the attempt thread.
     */
    @Override
    public void close() {
        synchronized (this) {
            closed = true;
        }
        scheduler.shutdownNow();
    }

    // endregion

    // region Package methods

    /**
     * Begins redialing, or asks for another round of it when one is running.
     */
    synchronized void start() {
        if (closed) {
            return;
        }
        if (running) {
            again = true;
            return;
        }
        running = true;
        delay = first;
        attempts = 0;
        schedule();
    }

    // endregion

    // region Helpers

    /**
     * Schedules the next attempt after the current delay.
     */
    private void schedule() {
        scheduler.schedule(this::attempt, delay.toNanos(), TimeUnit.NANOSECONDS);
    }

    /**
     * Makes one attempt, unless the peer is no longer wanted, and schedules the next on failure.
     */
    private void attempt() {
        if (!isWanted()) {
            journal.accept("REDIAL_STOPPED reason=no longer wanted");
            finish();
            return;
        }
        attempts++;
        try {
            dial.dial();
        } catch (Exception failure) {
            retry(failure);
            return;
        }
        journal.accept("REDIAL_OK attempts=" + attempts);
        finish();
    }

    /**
     * Doubles the delay, up to the cap, and schedules another attempt; only the first failure of a round is journaled.
     *
     * @param failure why the attempt failed
     */
    private synchronized void retry(Exception failure) {
        if (attempts == 1) {
            journal.accept("REDIAL_FAILED attempt=1 cause=" + describe(failure));
        }
        if (closed) {
            return;
        }
        Duration doubled = delay.multipliedBy(2);
        delay = doubled.compareTo(cap) > 0 ? cap : doubled;
        schedule();
    }

    /**
     * Ends the round, starting another when one was asked for meanwhile.
     */
    private synchronized void finish() {
        running = false;
        if (again) {
            again = false;
            start();
        }
    }

    /**
     * Tells whether the peer is still to be redialed.
     *
     * @return {@code false} once closed or when the rule no longer names the peer
     */
    private boolean isWanted() {
        synchronized (this) {
            if (closed) {
                return false;
            }
        }
        try {
            return wanted.getAsBoolean();
        } catch (RuntimeException unreadable) {
            // The rule is read from settings; one that cannot be read right now is retried, not obeyed.
            return true;
        }
    }

    /**
     * Describes a failure in one line: the cause's type and the first line of its message.
     *
     * @param failure the failure
     * @return the description
     */
    private static String describe(Exception failure) {
        Throwable cause = failure.getCause() != null ? failure.getCause() : failure;
        String message = cause.getMessage();
        return cause.getClass().getSimpleName() + (message == null ? "" : ": " + message.lines().findFirst().orElse(""));
    }

    // endregion

    // region Types

    /**
     * One attempt: makes and hands over a new session or throws.
     */
    interface Dial {
        /**
         * Makes and hands over a new session.
         *
         * @throws Exception when the attempt fails
         */
        void dial() throws Exception;
    }

    // endregion
}
