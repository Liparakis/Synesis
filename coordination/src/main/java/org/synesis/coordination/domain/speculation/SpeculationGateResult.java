package org.synesis.coordination.domain.speculation;

import org.synesis.coordination.exception.CoordinationNullException;

/**
 * Result of the fail-closed speculation gate.
 *
 * @param outcome     semantic speculation decision
 * @param statusToken stable status token exposed to existing callers
 * @param diagnostics bounded diagnostic details for the caller
 */
public record SpeculationGateResult(SpeculationGateStatus outcome, String statusToken, String diagnostics) {

    // region Constructors

    /**
     * Preserves the existing provider-facing result constructor.
     *
     * @param accepted    whether integration was accepted
     * @param status      projected status
     * @param diagnostics diagnostics explaining the gate result
     */
    public SpeculationGateResult(boolean accepted, String status, String diagnostics) {
        this(accepted ? SpeculationGateStatus.PASSED : SpeculationGateStatus.REJECTED, status, diagnostics);
    }

    /**
     * Validates bounded gate output.
     */
    public SpeculationGateResult {
        CoordinationNullException.requireNonNull(outcome, "outcome");
        CoordinationNullException.requireNonNull(statusToken, "status");
        CoordinationNullException.requireNonNull(diagnostics, "diagnostics");
    }

    // region Public methods

    /**
     * Returns whether the typed outcome permits speculation.
     *
     * @return true when the outcome is {@link SpeculationGateStatus#PASSED}
     */
    public boolean accepted() {
        return outcome == SpeculationGateStatus.PASSED;
    }

    /**
     * Returns the existing status token used by provider adapters.
     *
     * @return the status token
     */
    public String status() {
        return statusToken;
    }
}
