package org.synesis.link.onboarding;

/**
 * Stable classifications for bounded terminal onboarding failures.
 */
public enum OnboardingFailureCode {
    /**
     * The local identity could not be loaded or created.
     */
    IDENTITY_FAILED,
    /**
     * The supplied invitation is malformed, invalid, or expired.
     */
    INVITE_INVALID,
    /**
     * The supplied answer is malformed, mismatched, expired, or reused.
     */
    ANSWER_INVALID,
    /**
     * The invitation's authenticated host identity did not match.
     */
    HOST_IDENTITY_MISMATCH,
    /**
     * The invitation was created by the identity that is trying to join it.
     */
    OWN_INVITATION,
    /**
     * Candidate gathering or pairing produced no usable route.
     */
    NO_USABLE_CANDIDATE,
    /**
     * The host wait exceeded its bounded deadline.
     */
    HOST_TIMEOUT,
    /**
     * A bounded connection attempt failed.
     */
    CONNECTION_FAILED,
    /**
     * An unexpected onboarding fault occurred.
     */
    INTERNAL,
    /**
     * The other computer's compatibility number differs from this build's, found in its invitation,
     * its answer, or its handshake. Appended last; the failure carries both numbers.
     */
    INCOMPATIBLE_VERSION
}
