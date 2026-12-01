package org.synesis.coordination.domain.prediction;

import org.synesis.coordination.domain.speculation.SpeculationGateResult;
import org.synesis.coordination.exception.CoordinationNullException;

/**
 * Combines prediction resolution with the existing Git speculation gate.
 */
public final class PredictionIntegrationGate {

    /**
     * Status token of a gate that lets the integration proceed.
     */
    private static final String ACCEPTED = "INTEGRATION_GATE=ACCEPTED";

    /**
     * Status token of a gate that refuses the integration.
     */
    private static final String REJECTED = "INTEGRATION_GATE=REJECTED";

    /**
     * Creates no instances; all gate evaluation is stateless.
     */
    private PredictionIntegrationGate() {
    }

    /**
     * Evaluates whether a Git result may integrate a prediction.
     *
     * @param predictionResolved whether the owner implementation is available
     * @param gitResult          underlying Git gate result
     * @return integration result
     */
    public static PredictionIntegrationResult evaluate(boolean predictionResolved, SpeculationGateResult gitResult) {
        CoordinationNullException.requireNonNull(gitResult, "git result");
        if (!predictionResolved) {
            return new PredictionIntegrationResult(IntegrationGateStatus.REJECTED, IntegrationGateReason.UNRESOLVED_PREDICTION, REJECTED, IntegrationGateReason.UNRESOLVED_PREDICTION.name());
        }

        if (!gitResult.accepted()) {
            return new PredictionIntegrationResult(IntegrationGateStatus.REJECTED, IntegrationGateReason.SPECULATION_REJECTED, REJECTED, gitResult.diagnostics());
        }

        return new PredictionIntegrationResult(IntegrationGateStatus.ACCEPTED, IntegrationGateReason.PREDICTION_RESOLVED, ACCEPTED, IntegrationGateReason.PREDICTION_RESOLVED.name());
    }
}
