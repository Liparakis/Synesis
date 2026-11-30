package org.synesis.link.overlay;

import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Bounded local store of the newest verified topology advertisement per node.
 *
 * <p>The view is deliberately a local read model. It does not gossip by itself, elect an authority, or turn an
 * advertisement into a direct socket. An advertisement replaces the stored one of its origin only when it is for a
 * newer membership revision, or the same revision with a higher sequence; two different advertisements with one
 * sequence are a conflict.
 */
public final class OverlayTopologyView {

    // region Constants

    /**
     * Default advertisement lifetime.
     */
    private static final Duration DEFAULT_LIFETIME = Duration.ofMinutes(10);

    // endregion

    // region Fields

    /**
     * The most origins stored.
     */
    private final int maxOrigins;

    /**
     * The newest advertisement per origin.
     */
    private final Map<String, OverlayTopologyAdvertisement> advertisements = new LinkedHashMap<>();

    // endregion

    // region Constructors

    /**
     * Creates a view bounded to the current project-member limit.
     */
    public OverlayTopologyView() {
        this(OverlayMembershipSnapshot.MAX_MEMBERS);
    }

    /**
     * Creates a view with an explicit origin bound.
     *
     * @param maxOrigins maximum stored origin advertisements
     * @throws IllegalArgumentException when the bound is outside 1 through the member limit
     */
    public OverlayTopologyView(int maxOrigins) {
        if (maxOrigins < 1 || maxOrigins > OverlayMembershipSnapshot.MAX_MEMBERS) {
            throw new IllegalArgumentException("topology origin bound is outside project limits");
        }

        this.maxOrigins = maxOrigins;
    }

    // endregion

    // region Public methods

    /**
     * Returns the default advertisement lifetime used by callers that need a bounded policy value.
     *
     * @return default lifetime
     */
    public static Duration defaultLifetime() {
        return DEFAULT_LIFETIME;
    }

    /**
     * Accepts one verified advertisement if it advances the origin sequence.
     *
     * @param advertisement candidate advertisement
     * @param membership    current verified membership snapshot
     * @param now           current time
     * @return acceptance result
     * @throws GeneralSecurityException if the candidate is not authenticated or conflicts with the stored one
     */
    public synchronized Acceptance accept(OverlayTopologyAdvertisement advertisement, OverlayMembershipSnapshot membership, Instant now) throws GeneralSecurityException {
        Objects.requireNonNull(advertisement, "advertisement");
        Objects.requireNonNull(now, "now");
        pruneExpired(now);
        advertisement.verifyAgainst(membership, now);
        var current = advertisements.get(advertisement.originNodeId());
        if (current == null && advertisements.size() >= maxOrigins) {
            return Acceptance.CAPACITY_REJECTED;
        }

        if (current != null && advertisement.membershipRevision() == current.membershipRevision()) {
            if (advertisement.sequence() == current.sequence()) {
                if (Arrays.equals(advertisement.encoded(), current.encoded())) {
                    return Acceptance.DUPLICATE;
                }
                throw new GeneralSecurityException("conflicting topology sequence");
            }

            if (advertisement.sequence() < current.sequence()) {
                return Acceptance.STALE;
            }
        }
        if (current != null && advertisement.membershipRevision() < current.membershipRevision()) {
            return Acceptance.STALE;
        }

        advertisements.put(advertisement.originNodeId(), advertisement);
        return Acceptance.ACCEPTED;
    }

    /**
     * Returns the current advertisement for one origin.
     *
     * @param originNodeId origin node ID
     * @return current advertisement, if present
     */
    public synchronized Optional<OverlayTopologyAdvertisement> advertisement(String originNodeId) {
        return Optional.ofNullable(advertisements.get(Objects.requireNonNull(originNodeId, "origin node ID")));
    }

    /**
     * Withdraws the local read-model advertisement for one physically stale origin.
     *
     * <p>This removes only cached topology state. It does not change signed project membership or revoke the origin's
     * identity.
     *
     * @param originNodeId node whose cached advertisement is stale
     * @return {@code true} when an advertisement was removed
     */
    public synchronized boolean removeOrigin(String originNodeId) {
        return advertisements.remove(Objects.requireNonNull(originNodeId, "origin node ID")) != null;
    }

    /**
     * Builds the graph for one current membership revision.
     *
     * @param membership current verified membership snapshot
     * @param now        current time
     * @return immutable graph with current-revision neighbor lists
     */
    public synchronized Map<String, List<String>> adjacencyGraph(OverlayMembershipSnapshot membership, Instant now) {
        Objects.requireNonNull(membership, "membership");
        Objects.requireNonNull(now, "now");
        pruneExpired(now);
        var result = new LinkedHashMap<String, List<String>>();
        advertisements.values()
                .stream()
                .filter(advertisement -> advertisement.membershipRevision() == membership.revision())
                .sorted(Comparator.comparing(OverlayTopologyAdvertisement::originNodeId))
                .forEach(advertisement -> result.put(advertisement.originNodeId(), List.copyOf(advertisement.adjacentNodeIds())));
        return Map.copyOf(result);
    }

    // endregion

    // region Private helpers

    /**
     * Forgets expired advertisements.
     *
     * @param now current time
     */
    private void pruneExpired(Instant now) {
        advertisements.values().removeIf(value -> value.isExpiredAt(now));
    }

    // endregion

    /**
     * Result when a newer advertisement replaces the stored one.
     */
    enum Acceptance {
        /**
         * A newer valid advertisement was stored.
         */
        ACCEPTED,
        /**
         * The exact advertisement was already stored.
         */
        DUPLICATE,
        /**
         * The origin sequence was not newer than the stored value.
         */
        STALE,
        /**
         * The bounded store cannot admit another origin.
         */
        CAPACITY_REJECTED
    }
}
