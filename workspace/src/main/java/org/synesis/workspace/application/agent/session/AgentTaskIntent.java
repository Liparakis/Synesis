package org.synesis.workspace.application.agent.session;

import java.util.List;
import java.util.UUID;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.WorkIntent;

/**
 * Caller-provided task goal, acceptance, and advisory scope for session admission.
 *
 * @param goal                  concise goal
 * @param acceptance            acceptance criteria
 * @param likelyScopes          descriptive scopes only; they do not acquire claims
 * @param knownDependencies     explicitly declared capability dependencies
 * @param workGroupId           optional logical work-group identifier
 * @param role                  semantic producer or reviewer role
 * @param reviewTargetSelectors non-ownership selectors identifying producer work this reviewer may review
 * @param intentId              exact current intent required for a scope extension
 * @param claimEpoch            exact current claim epoch required for a scope extension
 */
public record AgentTaskIntent(String goal,
        String acceptance,
        List<String> likelyScopes,
        List<String> knownDependencies,
        UUID workGroupId,
        WorkIntent.Role role,
        List<ResourceSelector> reviewTargetSelectors,
        UUID intentId,
        Long claimEpoch) {

    // region Constants

    /**
     * The longest goal or acceptance text, in characters.
     */
    private static final int MAX_TEXT = 4096;

    /**
     * The most advisory scopes or declared dependencies.
     */
    private static final int MAX_ITEMS = 50;

    /**
     * The longest declared dependency identifier, in characters.
     */
    private static final int MAX_DEPENDENCY = 128;

    /**
     * The most review target selectors.
     */
    private static final int MAX_REVIEW_TARGETS = 128;

    // endregion

    // region Constructors

    /**
     * Validates task text, dependency identifiers, and selector bounds.
     */
    public AgentTaskIntent {
        if (goal != null && goal.length() > MAX_TEXT) {
            throw new IllegalArgumentException("goal exceeds " + MAX_TEXT + " characters");
        }

        if (acceptance != null && acceptance.length() > MAX_TEXT) {
            throw new IllegalArgumentException("acceptance exceeds " + MAX_TEXT + " characters");
        }

        if (likelyScopes != null && likelyScopes.size() > MAX_ITEMS) {
            throw new IllegalArgumentException("likelyScopes exceeds " + MAX_ITEMS + " items");
        }

        if (knownDependencies == null) {
            knownDependencies = List.of();
        }

        if (knownDependencies.size() > MAX_ITEMS) {
            throw new IllegalArgumentException("knownDependencies exceeds " + MAX_ITEMS + " items");
        }

        if (knownDependencies.stream().anyMatch(value -> value == null || value.isBlank() || value.length() > MAX_DEPENDENCY)) {
            throw new IllegalArgumentException("knownDependencies entries must be bounded strings");
        }

        knownDependencies = List.copyOf(knownDependencies);
        role = role == null ? WorkIntent.Role.PRODUCER : role;
        reviewTargetSelectors = reviewTargetSelectors == null ? List.of() : List.copyOf(reviewTargetSelectors);
        if (reviewTargetSelectors.size() > MAX_REVIEW_TARGETS) {
            throw new IllegalArgumentException("reviewTargetSelectors exceeds " + MAX_REVIEW_TARGETS + " items");
        }

        if ((intentId == null) != (claimEpoch == null) || claimEpoch != null && claimEpoch < 1) {
            throw new IllegalArgumentException("intentId and positive claimEpoch must be supplied together");
        }
    }

    /**
     * Creates a producer intent without an explicit work group or review target.
     *
     * @param goal              concise task goal
     * @param acceptance        conditions that define completion
     * @param likelyScopes      advisory scopes that do not acquire claims
     * @param knownDependencies explicitly declared capability dependencies
     */
    public AgentTaskIntent(String goal, String acceptance, List<String> likelyScopes, List<String> knownDependencies) {
        this(goal, acceptance, likelyScopes, knownDependencies, null, WorkIntent.Role.PRODUCER, List.of(), null, null);
    }

    // endregion
}
