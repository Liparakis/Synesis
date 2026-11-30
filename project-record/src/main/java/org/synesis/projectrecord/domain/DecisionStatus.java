package org.synesis.projectrecord.domain;

/**
 * The closed lifecycle states for a signed decision. The ordinal is the wire value, so constants may only be appended.
 */
public enum DecisionStatus {
    /**
     * The decision is still being proposed.
     */
    PROPOSED,
    /**
     * The decision has been accepted by its signer.
     */
    ACCEPTED,
    /**
     * The decision has been rejected by its signer.
     */
    REJECTED,
    /**
     * The decision has been replaced by a later decision.
     */
    SUPERSEDED
}
