package org.synesis.link.candidate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Owns bounded provider workers and gathers candidates without global threads.
 *
 * <p>Each operation runs at most {@link CandidateGatheringPolicy#maxProviders()} providers, each under its own
 * deadline, and the whole operation under the total deadline. Providers beyond the bound are recorded as skipped.
 * The first of completion, deadline and cancellation decides the result; later provider output is discarded.
 */
public final class CandidateGatherer implements AutoCloseable {

    // region Constants

    /**
     * Prefix of every thread this gatherer starts.
     */
    private static final String THREAD_PREFIX = "synesis-link-";

    /**
     * The provider ID of the diagnostics that describe the operation as a whole.
     */
    private static final String OPERATION_ID = "gathering";

    // endregion

    // region Fields

    /**
     * Bounds and privacy policy for every operation.
     */
    private final CandidateGatheringPolicy policy;

    /**
     * Runs provider calls, one thread per provider slot.
     */
    private final ExecutorService workers;

    /**
     * Fires operation deadlines.
     */
    private final ScheduledExecutorService timer;

    /**
     * Whether {@link #close()} has run.
     */
    private final AtomicBoolean closed = new AtomicBoolean();

    // endregion

    // region Constructors

    /**
     * Creates a gatherer with one bounded worker per configured provider slot.
     *
     * @param policy immutable gathering bounds and privacy policy
     */
    public CandidateGatherer(CandidateGatheringPolicy policy) {
        this.policy = policy;
        this.workers = Executors.newFixedThreadPool(policy.maxProviders(), runnable -> daemon("candidate-provider", runnable));
        this.timer = Executors.newSingleThreadScheduledExecutor(runnable -> daemon("candidate-deadline", runnable));
    }

    // endregion

    // region Public methods

    /**
     * Starts concurrent bounded gathering. Provider instances remain caller-owned.
     *
     * @param providers configured providers
     * @return cancellable operation
     * @throws IllegalStateException after this gatherer is closed
     */
    public CandidateGatheringOperation gather(Collection<CandidateProvider> providers) {
        if (closed.get()) {
            throw new IllegalStateException("gatherer is closed");
        }

        var operation = new Operation(List.copyOf(providers));
        operation.start();
        return operation.handle;
    }

    /**
     * Stops worker and timer resources; active operations complete as cancelled.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }

        workers.shutdownNow();
        timer.shutdownNow();
    }

    // endregion

    // region Private helpers

    /**
     * Creates a daemon thread, so an unclosed gatherer never keeps the JVM alive.
     *
     * @param name     thread name suffix
     * @param runnable thread body
     * @return the unstarted thread
     */
    private static Thread daemon(String name, Runnable runnable) {
        var thread = new Thread(runnable, THREAD_PREFIX + name);
        thread.setDaemon(true);
        return thread;
    }

    // endregion

    // region Operation

    /**
     * Tracks one cancellable candidate-gathering operation.
     *
     * <p>{@link #candidates} and {@link #diagnostics} are guarded by this object's monitor.
     */
    private final class Operation implements CandidateCancellation {

        /**
         * Providers in the caller's order.
         */
        private final List<CandidateProvider> providers;

        /**
         * Completes once with the result.
         */
        private final CompletableFuture<CandidateGatheringResult> result = new CompletableFuture<>();

        /**
         * Accepted candidates so far.
         */
        private final List<Candidate> candidates = new ArrayList<>();

        /**
         * Provider outcomes so far.
         */
        private final List<CandidateProviderDiagnostic> diagnostics = new ArrayList<>();

        /**
         * Submitted provider calls, interrupted on cancellation.
         */
        private final List<Future<?>> tasks = new ArrayList<>();

        /**
         * Whether the result has been decided.
         */
        private final AtomicBoolean done = new AtomicBoolean();

        /**
         * Running providers that have not finished yet.
         */
        private final AtomicInteger remaining;

        /**
         * The caller's handle.
         */
        private final CandidateGatheringOperation handle;

        /**
         * The total deadline, once scheduled.
         */
        private ScheduledFuture<?> deadline;

        /**
         * Creates the operation.
         *
         * @param providers providers in the caller's order
         */
        private Operation(List<CandidateProvider> providers) {
            this.providers = providers;
            this.remaining = new AtomicInteger(Math.min(providers.size(), policy.maxProviders()));
            this.handle = new CandidateGatheringOperation(result, this::cancel);
        }

        /**
         * Schedules the deadline, submits the providers within the bound and records the rest as skipped.
         */
        private void start() {
            if (providers.isEmpty()) {
                finish(false);
                return;
            }

            deadline = timer.schedule(() -> finish(true), policy.totalTimeout().toNanos(), TimeUnit.NANOSECONDS);
            var count = Math.min(providers.size(), policy.maxProviders());
            for (var index = 0; index < count; index++) {
                var provider = providers.get(index);
                tasks.add(workers.submit(() -> run(provider)));
            }
            // Under the monitor, because the providers just submitted may already be recording their own outcomes
            synchronized (this) {
                for (var index = count; index < providers.size(); index++) {
                    diagnostics.add(new CandidateProviderDiagnostic(providers.get(index).id(), CandidateProviderFailureCategory.RESOURCE_LIMIT_EXCEEDED, 0, 0, Duration.ZERO));
                }
            }
        }

        /**
         * Calls one provider and records its outcome; the last provider to finish completes the operation.
         *
         * @param provider the provider
         */
        private void run(CandidateProvider provider) {
            var started = System.nanoTime();
            try {
                var supplied = provider.gather(this).toCompletableFuture().get(policy.providerTimeout().toNanos(), TimeUnit.NANOSECONDS);
                if (supplied == null || supplied.size() > policy.maxCandidatesPerProvider()) {
                    diagnostic(provider, CandidateProviderFailureCategory.INVALID_RESULT, 0, 0, started);
                } else {
                    accept(provider, CandidateNormalizer.normalize(supplied, policy), started);
                }
            } catch (TimeoutException exception) {
                diagnostic(provider, CandidateProviderFailureCategory.TIMEOUT, 0, 0, started);
            } catch (CancellationException exception) {
                diagnostic(provider, CandidateProviderFailureCategory.CANCELLED, 0, 0, started);
            } catch (IllegalArgumentException exception) {
                diagnostic(provider, CandidateProviderFailureCategory.INVALID_RESULT, 0, 0, started);
            } catch (Exception exception) {
                diagnostic(provider, CandidateProviderFailureCategory.FAILED, 0, 0, started);
            } finally {
                if (remaining.decrementAndGet() == 0) {
                    finish(false);
                }
            }
        }

        /**
         * Keeps as many normalized candidates as the total bound has room for.
         *
         * @param provider   the provider
         * @param normalized its normalized candidates
         * @param started    when the provider call started, from {@link System#nanoTime()}
         */
        private synchronized void accept(CandidateProvider provider, List<Candidate> normalized, long started) {
            if (done.get()) {
                return;
            }

            var room = policy.maxTotalCandidates() - candidates.size();
            var accepted = Math.min(room, normalized.size());
            var rejected = normalized.size() - accepted;
            candidates.addAll(normalized.subList(0, accepted));
            var category = accepted == 0 && rejected > 0 ? CandidateProviderFailureCategory.RESOURCE_LIMIT_EXCEEDED : CandidateProviderFailureCategory.SUCCESS;
            diagnostic(provider, category, accepted, rejected, started);
        }

        /**
         * Records one provider outcome unless the result is already decided.
         *
         * @param provider the provider
         * @param category the outcome
         * @param accepted accepted candidate count
         * @param rejected rejected candidate count
         * @param started  when the provider call started, from {@link System#nanoTime()}
         */
        private synchronized void diagnostic(CandidateProvider provider, CandidateProviderFailureCategory category, int accepted, int rejected, long started) {
            if (done.get()) {
                return;
            }

            diagnostics.add(new CandidateProviderDiagnostic(provider.id(), category, accepted, rejected, Duration.ofNanos(Math.max(0, System.nanoTime() - started))));
        }

        /**
         * Completes the operation after all providers finished or the deadline passed.
         *
         * @param timedOut whether the deadline ended it
         */
        private void finish(boolean timedOut) {
            if (!decide()) {
                return;
            }

            complete(timedOut ? new CandidateProviderDiagnostic(OPERATION_ID, CandidateProviderFailureCategory.TIMEOUT, 0, 0, policy.totalTimeout()) : null, timedOut);
        }

        /**
         * Completes the operation as cancelled and interrupts running providers.
         */
        private void cancel() {
            if (!decide()) {
                return;
            }

            complete(new CandidateProviderDiagnostic(OPERATION_ID, CandidateProviderFailureCategory.CANCELLED, 0, 0, Duration.ZERO), false);
            tasks.forEach(task -> task.cancel(true));
        }

        /**
         * Claims the right to complete the operation and stops the deadline.
         *
         * @return whether this call won
         */
        private boolean decide() {
            if (!done.compareAndSet(false, true)) {
                return false;
            }

            if (deadline != null) {
                deadline.cancel(false);
            }
            return true;
        }

        /**
         * Completes the result with a snapshot taken under the monitor, so no provider is mid-way through recording.
         * The result is completed outside the monitor, so dependent stages never run while holding it.
         *
         * @param marker   the operation-level diagnostic to append, or {@code null}
         * @param timedOut whether the deadline ended the operation
         */
        private void complete(CandidateProviderDiagnostic marker, boolean timedOut) {
            CandidateGatheringResult snapshot;
            synchronized (this) {
                if (marker != null) {
                    diagnostics.add(marker);
                }
                snapshot = new CandidateGatheringResult(candidates, diagnostics, timedOut);
            }
            result.complete(snapshot);
        }

        /**
         * Returns whether providers should stop.
         *
         * @return true once the result is decided
         */
        @Override
        public boolean isCancelled() {
            return done.get();
        }
    }

    // endregion
}
