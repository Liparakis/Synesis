package org.synesis.link.candidate;

import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Handle for one cancellable candidate gathering operation.
 *
 * <p>Cancellation is selected once: only the first {@link #cancel()} runs the cancel action.
 */
public final class CandidateGatheringOperation {

    // region Fields

    /**
     * Completes once with the bounded gathering result.
     */
    private final CompletionStage<CandidateGatheringResult> completion;

    /**
     * Stops provider work and completes the result with cancellation diagnostics.
     */
    private final Runnable cancelAction;

    /**
     * Whether a cancel call has already won.
     */
    private final AtomicBoolean cancelled = new AtomicBoolean();

    // endregion

    // region Constructors

    /**
     * Creates the handle for one operation.
     *
     * @param completion   the result stage
     * @param cancelAction the action the first cancel runs
     */
    CandidateGatheringOperation(CompletionStage<CandidateGatheringResult> completion, Runnable cancelAction) {
        this.completion = completion;
        this.cancelAction = cancelAction;
    }

    // endregion

    // region Public methods

    /**
     * Returns exactly-once completion of the bounded gathering result.
     *
     * @return gathering completion stage
     */
    public CompletionStage<CandidateGatheringResult> completion() {
        return completion;
    }

    // endregion

    // region Package-private

    /**
     * Cancels provider work and completes with bounded cancellation diagnostics.
     *
     * @return true only for the call that selected cancellation
     */
    boolean cancel() {
        if (!cancelled.compareAndSet(false, true)) {
            return false;
        }

        cancelAction.run();
        return true;
    }

    // endregion
}
