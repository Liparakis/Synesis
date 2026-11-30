package org.synesis.workspace.application.integration;

import java.util.Objects;

/**
 * Shared application adapter for pre-merge readiness checks.
 */
public final class WorkspaceIntegrationReadinessService {

    // region Fields

    /**
     * Checks the changed paths of a candidate against the control checkout.
     */
    private final IntegrationCompatibilityService compatibilityService = new IntegrationCompatibilityService();

    // endregion

    // region Constructors

    /**
     * Creates the readiness adapter.
     */
    public WorkspaceIntegrationReadinessService() {
    }

    // endregion

    // region Public methods

    /**
     * Checks an immutable integration candidate.
     *
     * @param request explicit compatibility facts
     * @return deterministic actionable result
     */
    public IntegrationCompatibilityService.CheckResult check(IntegrationCompatibilityService.CheckRequest request) {
        return compatibilityService.check(Objects.requireNonNull(request, "request"));
    }

    // endregion
}
