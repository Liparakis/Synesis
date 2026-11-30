package org.synesis.link.candidate;

import java.time.Duration;

/**
 * Immutable bounds and privacy policy for one candidate gathering operation.
 *
 * @param maxProviders             maximum concurrently considered providers
 * @param maxCandidatesPerProvider maximum accepted values from one provider
 * @param maxTotalCandidates       maximum retained candidates
 * @param providerTimeout          per-provider deadline
 * @param totalTimeout             global gathering deadline
 * @param allowLoopback            whether loopback addresses are usable
 * @param allowPrivate             whether private IPv4 addresses are usable
 * @param allowGlobalIpv6          whether global IPv6 addresses are usable
 * @param allowMappedIpv4          whether mapped IPv4 candidates are usable
 * @param allowServerReflexive     whether server-reflexive candidates are usable
 */
public record CandidateGatheringPolicy(int maxProviders, int maxCandidatesPerProvider, int maxTotalCandidates, Duration providerTimeout, Duration totalTimeout,
        boolean allowLoopback, boolean allowPrivate, boolean allowGlobalIpv6, boolean allowMappedIpv4, boolean allowServerReflexive) {

    // region Constants

    /**
     * Default number of providers considered.
     */
    private static final int DEFAULT_MAX_PROVIDERS = 8;

    /**
     * Default number of candidates accepted from one provider.
     */
    private static final int DEFAULT_MAX_PER_PROVIDER = 16;

    /**
     * Default number of candidates retained in total.
     */
    private static final int DEFAULT_MAX_TOTAL = 32;

    /**
     * Default deadline for one provider.
     */
    private static final Duration DEFAULT_PROVIDER_TIMEOUT = Duration.ofSeconds(2);

    /**
     * Default deadline for the whole operation.
     */
    private static final Duration DEFAULT_TOTAL_TIMEOUT = Duration.ofSeconds(5);

    // endregion

    // region Constructors

    /**
     * Validates positive bounds and ordered deadlines.
     */
    public CandidateGatheringPolicy {
        if (maxProviders < 1 || maxCandidatesPerProvider < 1 || maxTotalCandidates < 1) {
            throw new IllegalArgumentException("candidate bounds must be positive");
        }

        if (maxCandidatesPerProvider > maxTotalCandidates) {
            throw new IllegalArgumentException("per-provider bound exceeds total bound");
        }

        if (providerTimeout.isZero() || providerTimeout.isNegative() || totalTimeout.isZero() || totalTimeout.isNegative() || totalTimeout.compareTo(providerTimeout) < 0) {
            throw new IllegalArgumentException("candidate timeouts are invalid");
        }
    }

    // endregion

    // region Factories

    /**
     * Returns conservative direct-connectivity defaults with no reflexive service.
     *
     * @return immutable default policy
     */
    public static CandidateGatheringPolicy defaults() {
        return withDefaultBounds(false);
    }

    /**
     * Returns bounded defaults for an explicitly configured direct-traversal operation.
     *
     * <p>Server-reflexive candidates are accepted only when a caller supplies an actual provider, such as
     * {@link StunCandidateProvider}; no discovery service is enabled implicitly.
     *
     * @return immutable traversal gathering policy
     */
    public static CandidateGatheringPolicy directTraversalDefaults() {
        return withDefaultBounds(true);
    }

    /**
     * Returns the default bounds, which refuse loopback and accept private, global IPv6 and mapped IPv4 addresses.
     *
     * @param allowServerReflexive whether server-reflexive candidates are usable
     * @return the policy
     */
    private static CandidateGatheringPolicy withDefaultBounds(boolean allowServerReflexive) {
        return new CandidateGatheringPolicy(DEFAULT_MAX_PROVIDERS, DEFAULT_MAX_PER_PROVIDER, DEFAULT_MAX_TOTAL, DEFAULT_PROVIDER_TIMEOUT, DEFAULT_TOTAL_TIMEOUT,
                false, true, true, true, allowServerReflexive);
    }

    // endregion
}
