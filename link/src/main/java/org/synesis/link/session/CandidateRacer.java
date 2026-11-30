package org.synesis.link.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.synesis.link.candidate.CandidateCancellation;
import org.synesis.link.candidate.CandidatePair;
import org.synesis.link.candidate.ConnectionAttemptDiagnostic;
import org.synesis.link.candidate.ConnectionFailureCategory;
import org.synesis.link.candidate.ConnectionPolicy;

/**
 * Bounded staggered candidate race with atomic authenticated winner selection.
 *
 * <p>Attempts start one stagger delay apart, within the policy's attempt and concurrency bounds, each under its own
 * deadline and all under the race deadline. The first attempt that yields a usable session for the expected identity
 * wins; every other attempt is cancelled and a session that arrives late is closed, so a race never leaks a second
 * session.
 */
public final class CandidateRacer implements AutoCloseable {

    // region Fields

    /**
     * Race limits and deadlines.
     */
    private final ConnectionPolicy policy;

    /**
     * Runs launches and deadlines; a daemon, so an unclosed racer never keeps the JVM alive.
     */
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        var thread = new Thread(runnable, "synesis-link-candidate-race");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * Races not yet decided, cancelled on close.
     */
    private final Map<Operation, Boolean> active = new ConcurrentHashMap<>();

    /**
     * Whether {@link #close()} has run.
     */
    private final AtomicBoolean closed = new AtomicBoolean();

    // endregion

    // region Constructors

    /**
     * Creates a racer with bounded attempt scheduling.
     *
     * @param policy immutable race limits and deadlines
     */
    public CandidateRacer(ConnectionPolicy policy) {
        this.policy = policy;
    }

    // endregion

    // region Public methods

    /**
     * Starts one ranked race. The attempt factory must perform the existing full authenticated/control-ready handshake
     * before completing successfully.
     *
     * @param pairs                ranked candidate pairs
     * @param expectedRemoteNodeId expected authenticated remote identity
     * @param factory              attempt factory
     * @return cancellable race operation
     * @throws IllegalStateException after the racer is closed
     * @throws NullPointerException  when an argument is missing or the expected ID is blank
     */
    public Operation race(List<CandidatePair> pairs, String expectedRemoteNodeId, Function<CandidatePair, ConnectionAttempt> factory) {
        if (closed.get()) {
            throw new IllegalStateException("racer is closed");
        }

        if (pairs == null || expectedRemoteNodeId == null || expectedRemoteNodeId.isBlank() || factory == null) {
            throw new NullPointerException("pairs, expected remote ID, and factory");
        }

        var bounded = List.copyOf(pairs.subList(0, Math.min(policy.maxCandidatePairs(), pairs.size())));
        var operation = new Operation(bounded, expectedRemoteNodeId, factory);
        active.put(operation, Boolean.TRUE);
        operation.start();
        return operation;
    }

    /**
     * Cancels all races and releases the scheduler.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }

        active.keySet().forEach(Operation::cancel);
        scheduler.shutdownNow();
    }

    // endregion

    // region Operation

    /**
     * Handle for one race; completion is selected exactly once.
     *
     * <p>The launch counters, the attempt map's membership decisions and {@link #diagnostics} are guarded by this
     * object's monitor.
     */
    public final class Operation implements CandidateCancellation {

        /**
         * Ranked pairs, already bounded.
         */
        private final List<CandidatePair> pairs;

        /**
         * The identity the winner must have authenticated.
         */
        private final String expectedRemoteNodeId;

        /**
         * Creates one attempt per pair.
         */
        private final Function<CandidatePair, ConnectionAttempt> factory;

        /**
         * Completes once with the result.
         */
        private final CompletableFuture<DirectConnectionResult> completion = new CompletableFuture<>();

        /**
         * Running attempts by pair identifier.
         */
        private final Map<String, ConnectionAttempt> attempts = new ConcurrentHashMap<>();

        /**
         * Bounded per-attempt diagnostics.
         */
        private final List<ConnectionAttemptDiagnostic> diagnostics = new ArrayList<>();

        /**
         * Whether the result has been decided.
         */
        private final AtomicBoolean done = new AtomicBoolean();

        /**
         * Index of the next pair to launch.
         */
        private int next;

        /**
         * Attempts launched so far.
         */
        private int started;

        /**
         * Attempts launched and not yet finished.
         */
        private int running;

        /**
         * The race deadline, once scheduled.
         */
        private ScheduledFuture<?> deadline;

        /**
         * Creates the operation.
         *
         * @param pairs                ranked bounded pairs
         * @param expectedRemoteNodeId required winner identity
         * @param factory              attempt factory
         */
        private Operation(List<CandidatePair> pairs, String expectedRemoteNodeId, Function<CandidatePair, ConnectionAttempt> factory) {
            this.pairs = pairs;
            this.expectedRemoteNodeId = expectedRemoteNodeId;
            this.factory = factory;
        }

        /**
         * Returns one-winner completion.
         *
         * @return race completion stage
         */
        public CompletionStage<DirectConnectionResult> completion() {
            return completion;
        }

        /**
         * Cancels pending attempts.
         *
         * @return true only for the call that cancelled this race
         */
        public synchronized boolean cancel() {
            if (!done.compareAndSet(false, true)) {
                return false;
            }

            cancelAttempts();
            completion.complete(new DirectConnectionResult(null, null, ConnectionFailureCategory.CANCELLED, List.copyOf(diagnostics)));
            active.remove(this);
            return true;
        }

        /**
         * Returns whether attempts should stop.
         *
         * @return true once the result is decided
         */
        @Override
        public boolean isCancelled() {
            return done.get();
        }

        /**
         * Schedules the race deadline and the first launch.
         */
        private void start() {
            if (pairs.isEmpty()) {
                finish(ConnectionFailureCategory.NO_COMPATIBLE_CANDIDATE);
                return;
            }

            deadline = scheduler.schedule(() -> finish(ConnectionFailureCategory.CONNECTION_TIMEOUT), policy.globalRaceTimeout().toNanos(), TimeUnit.NANOSECONDS);
            scheduler.execute(this::launch);
        }

        /**
         * Launches the next attempt if the bounds allow, and schedules the one after it.
         */
        private synchronized void launch() {
            if (done.get() || running >= policy.maxConcurrentAttempts() || started >= policy.maxAttempts()) {
                return;
            }

            if (next >= pairs.size()) {
                if (running == 0) {
                    finish(ConnectionFailureCategory.DIRECT_CONNECTIVITY_UNAVAILABLE);
                }
                return;
            }

            var pair = pairs.get(next++);
            started++;
            running++;
            ConnectionAttempt attempt;
            try {
                attempt = factory.apply(pair);
            } catch (RuntimeException exception) {
                attempt = null;
            }
            if (attempt == null) {
                running--;
                addDiagnostic(pair, ConnectionFailureCategory.TRANSPORT_FAILURE);
                scheduler.execute(this::launch);
                return;
            }

            attempts.put(pair.identifier(), attempt);
            var launched = attempt;
            try {
                var result = attempt.connect(this);
                scheduler.schedule(() -> timeout(pair, launched), policy.perAttemptTimeout().toNanos(), TimeUnit.NANOSECONDS);
                result.whenComplete((session, failure) -> completed(pair, launched, session, failure));
            } catch (RuntimeException exception) {
                completed(pair, attempt, null, exception);
            }
            if (running < policy.maxConcurrentAttempts() && started < policy.maxAttempts() && next < pairs.size()) {
                scheduler.schedule(this::launch, policy.staggerDelay().toNanos(), TimeUnit.NANOSECONDS);
            }
        }

        /**
         * Fails an attempt that is still running at its deadline.
         *
         * @param pair    the attempt's pair
         * @param attempt the attempt
         */
        private void timeout(CandidatePair pair, ConnectionAttempt attempt) {
            synchronized (this) {
                if (done.get() || !attempts.containsKey(pair.identifier())) {
                    return;
                }
            }
            completed(pair, attempt, null, new TimeoutException());
        }

        /**
         * Records an attempt's outcome: the first usable session for the expected identity wins the race, anything
         * else is a diagnostic and frees a slot.
         *
         * @param pair    the attempt's pair
         * @param attempt the attempt
         * @param session the session, or {@code null}
         * @param failure the failure, or {@code null}
         */
        private synchronized void completed(CandidatePair pair, ConnectionAttempt attempt, PeerSession session, Throwable failure) {
            if (done.get() || attempts.remove(pair.identifier()) == null) {
                if (session != null) {
                    closeLate(session);
                }
                return;
            }

            running--;
            if (failure == null && session != null && session.isUsable() && expectedRemoteNodeId.equals(session.remoteNodeId())) {
                done.set(true);
                if (deadline != null) {
                    deadline.cancel(false);
                }
                cancelOtherAttempts(attempt);
                completion.complete(new DirectConnectionResult(session, pair, null, List.copyOf(diagnostics)));
                active.remove(this);
                return;
            }

            if (failure == null && session != null) {
                closeLate(session);
            }
            // An attempt that timed out may still be dialing, and must not connect once the race stopped waiting for it
            cancel(attempt);
            addDiagnostic(pair, failure == null ? ConnectionFailureCategory.NOT_CONTROL_READY : category(failure));
            if (running == 0 && (next >= pairs.size() || started >= policy.maxAttempts())) {
                finish(ConnectionFailureCategory.DIRECT_CONNECTIVITY_UNAVAILABLE);
            } else {
                scheduler.schedule(this::launch, policy.staggerDelay().toNanos(), TimeUnit.NANOSECONDS);
            }
        }

        /**
         * Completes the race without a winner. Synchronized, so the deadline cannot snapshot the diagnostics while an
         * attempt is recording one.
         *
         * @param category the failure category
         */
        private synchronized void finish(ConnectionFailureCategory category) {
            if (!done.compareAndSet(false, true)) {
                return;
            }

            if (deadline != null) {
                deadline.cancel(false);
            }
            cancelAttempts();
            completion.complete(new DirectConnectionResult(null, null, category, List.copyOf(diagnostics)));
            active.remove(this);
        }

        /**
         * Cancels every attempt but the winner.
         *
         * @param winner the winning attempt
         */
        private void cancelOtherAttempts(ConnectionAttempt winner) {
            for (var attempt : attempts.values()) {
                if (attempt != winner) {
                    cancel(attempt);
                }
            }
            attempts.clear();
        }

        /**
         * Cancels every running attempt.
         */
        private void cancelAttempts() {
            attempts.values().forEach(this::cancel);
            attempts.clear();
        }

        /**
         * Cancels one attempt, isolating its failure from the race.
         *
         * @param attempt the attempt
         */
        private void cancel(ConnectionAttempt attempt) {
            try {
                attempt.cancel();
            } catch (RuntimeException ignored) {
                // A failing cancel must not stop the race from completing
            }
        }

        /**
         * Closes a session the race does not keep.
         *
         * @param session the session
         */
        private void closeLate(PeerSession session) {
            try {
                session.closeGracefully(SessionCloseReason.LOCAL_REQUEST);
            } catch (RuntimeException ignored) {
                // A failing close must not stop the race from completing
            }
        }

        /**
         * Records a diagnostic while the bound has room.
         *
         * @param pair     the attempt's pair
         * @param category its outcome
         */
        private void addDiagnostic(CandidatePair pair, ConnectionFailureCategory category) {
            if (diagnostics.size() < policy.maxDiagnostics()) {
                diagnostics.add(new ConnectionAttemptDiagnostic(pair.identifier(), category));
            }
        }

        /**
         * Maps an attempt failure to its category.
         *
         * @param failure the failure, possibly wrapped
         * @return timeout, cancelled or transport failure
         */
        private static ConnectionFailureCategory category(Throwable failure) {
            var cause = failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
            if (cause instanceof TimeoutException) {
                return ConnectionFailureCategory.CONNECTION_TIMEOUT;
            }

            if (cause instanceof CancellationException) {
                return ConnectionFailureCategory.CANCELLED;
            }

            return ConnectionFailureCategory.TRANSPORT_FAILURE;
        }
    }

    // endregion
}
