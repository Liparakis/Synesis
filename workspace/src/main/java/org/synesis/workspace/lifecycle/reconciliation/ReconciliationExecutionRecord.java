package org.synesis.workspace.lifecycle.reconciliation;

import java.util.Objects;

/**
 * Single journal record capturing action execution state in an append-only JSONL journal.
 *
 * @param executionId          unique execution run identifier
 * @param planId               persisted plan identifier
 * @param actionId             action identifier
 * @param action               reconciliation action
 * @param targetResourceId     target resource identifier
 * @param state                action execution state string (e.g. COMPLETED, SKIPPED_STALE,
 *                             FAILED_REQUIRES_REVIEW)
 * @param preconditionReason   precondition evaluation reason code
 * @param timestampEpochMillis timestamp in epoch milliseconds
 * @param diagnosticDetails    human-readable diagnostic summary
 * @since 1.0
 */
public record ReconciliationExecutionRecord(String executionId, String planId, String actionId, ReconciliationAction action, String targetResourceId, String state, String preconditionReason, long timestampEpochMillis,
                                            String diagnosticDetails) {

    // Persisted values of state; the journal's completed-ids reader matches COMPLETED.
    /**
     * Status of an entry that ran to completion.
     */
    static final String COMPLETED = "COMPLETED";

    /**
     * Status of an entry whose evidence changed since the plan.
     */
    static final String SKIPPED_STALE = "SKIPPED_STALE";

    /**
     * Status of an entry whose evidence is ambiguous at execution time.
     */
    static final String SKIPPED_AMBIGUOUS = "SKIPPED_AMBIGUOUS";

    /**
     * Status of an entry that failed and needs review.
     */
    static final String FAILED_REQUIRES_REVIEW = "FAILED_REQUIRES_REVIEW";

    /**
     * Requires non-null execution, plan, action, target, state, reason, and diagnostic values.
     */
    public ReconciliationExecutionRecord {
        Objects.requireNonNull(executionId, "executionId");
        Objects.requireNonNull(planId, "planId");
        Objects.requireNonNull(actionId, "actionId");
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(targetResourceId, "targetResourceId");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(preconditionReason, "preconditionReason");
        Objects.requireNonNull(diagnosticDetails, "diagnosticDetails");
    }
}
