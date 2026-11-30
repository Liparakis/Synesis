package org.synesis.link.onboarding;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.synesis.link.candidate.Candidate;
import org.synesis.link.candidate.CandidateGatherer;
import org.synesis.link.candidate.CandidateGatheringPolicy;
import org.synesis.link.candidate.CandidateProvider;
import org.synesis.link.candidate.LocalInterfaceCandidateProvider;

/**
 * Bounded local candidate gathering shared by every host and join path of {@link Onboarding}.
 *
 * <p>This is separate from {@link Onboarding} because the gathering policy selection and the ten-second bound do not
 * depend on which onboarding flow is running or on any facade state. Server-reflexive candidates are accepted only
 * when the caller supplies an optional provider for them.
 */
final class LocalCandidateGathering {

    // region Constants

    /**
     * The longest the whole gathering may take, in seconds.
     */
    private static final long BOUND_SECONDS = 10;

    // endregion

    // region Constructors

    /**
     * Not instantiable: the class holds one static operation.
     */
    private LocalCandidateGathering() {
    }

    // endregion

    // region Gathering

    /**
     * Gathers the local interface candidates and those of the optional providers.
     *
     * @param id                provider ID of the local interface provider
     * @param port              the local UDP port
     * @param optionalProviders extra providers, such as STUN
     * @return the normalized candidates
     * @throws Exception when gathering fails or exceeds its bound
     */
    static List<Candidate> gather(String id, int port, List<CandidateProvider> optionalProviders) throws Exception {
        var providers = new ArrayList<CandidateProvider>();
        providers.add(new LocalInterfaceCandidateProvider(id, port, 0));
        providers.addAll(optionalProviders);
        var policy = optionalProviders.isEmpty() ? CandidateGatheringPolicy.defaults() : CandidateGatheringPolicy.directTraversalDefaults();
        try (var gatherer = new CandidateGatherer(policy)) {
            return gatherer.gather(providers).completion().toCompletableFuture().get(BOUND_SECONDS, TimeUnit.SECONDS).candidates();
        }
    }

    // endregion
}
