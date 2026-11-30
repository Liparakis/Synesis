package org.synesis.link.overlay;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.synesis.link.identity.NodeIdentity;

/**
 * Immutable logical route decision independent of any physical transport.
 *
 * <p>Each kind has one shape: a direct route's path is the destination alone; a peer-transit path has two to
 * {@link OverlayForwardingFrame#MAX_HOPS} distinct node IDs ending at the destination; a relay route names a relay and
 * no path; an unreachable route has neither.
 */
public final class OverlayRoute {

    // region Fields

    /**
     * The route kind.
     */
    private final Kind kind;

    /**
     * The final destination.
     */
    private final String destinationNodeId;

    /**
     * The peer path, excluding the local node.
     */
    private final List<String> path;

    /**
     * The relay of a relay route, otherwise {@code null}.
     */
    private final String relayNodeId;

    // endregion

    // region Constructors

    /**
     * Creates a route and checks its shape.
     *
     * @param kind              the kind
     * @param destinationNodeId the destination
     * @param path              the peer path
     * @param relayNodeId       the relay, or {@code null}
     * @throws IllegalArgumentException when the shape does not fit the kind
     */
    private OverlayRoute(Kind kind, String destinationNodeId, List<String> path, String relayNodeId) {
        this.kind = Objects.requireNonNull(kind, "route kind");
        OverlayCodecSupport.requireNodeId(destinationNodeId);
        this.destinationNodeId = destinationNodeId;
        this.path = List.copyOf(Objects.requireNonNull(path, "route path"));
        this.relayNodeId = relayNodeId;
        switch (kind) {
            case DIRECT -> require(this.path.equals(List.of(destinationNodeId)) && relayNodeId == null, "direct route shape is invalid");
            case PEER_TRANSIT -> require(isPeerPath(this.path, destinationNodeId) && relayNodeId == null, "peer-transit route shape is invalid");
            case ORGANIZATION_RELAY -> require(relayNodeId != null && !relayNodeId.isBlank() && this.path.isEmpty(), "relay route shape is invalid");
            case UNREACHABLE -> require(this.path.isEmpty() && relayNodeId == null, "unreachable route shape is invalid");
        }
    }

    // endregion

    // region Factories

    /**
     * Creates a direct route.
     *
     * @param destinationNodeId destination node ID
     * @return direct route
     */
    public static OverlayRoute direct(String destinationNodeId) {
        return new OverlayRoute(Kind.DIRECT, destinationNodeId, List.of(destinationNodeId), null);
    }

    /**
     * Creates an unreachable result.
     *
     * @param destinationNodeId destination node ID
     * @return unreachable route
     */
    public static OverlayRoute unreachable(String destinationNodeId) {
        return new OverlayRoute(Kind.UNREACHABLE, destinationNodeId, List.of(), null);
    }

    /**
     * Creates a peer-transit route.
     *
     * @param path next-hop through final destination, excluding the local node
     * @return peer-transit route
     * @throws IllegalArgumentException when the path is empty or malformed
     */
    static OverlayRoute peerTransit(List<String> path) {
        Objects.requireNonNull(path, "route path");
        if (path.isEmpty()) {
            throw new IllegalArgumentException("peer-transit route requires a path");
        }

        return new OverlayRoute(Kind.PEER_TRANSIT, path.getLast(), path, null);
    }

    /**
     * Creates a live relay route.
     *
     * @param destinationNodeId destination node ID
     * @param relayNodeId       configured relay identity or endpoint label
     * @return relay route
     */
    static OverlayRoute organizationRelay(String destinationNodeId, String relayNodeId) {
        return new OverlayRoute(Kind.ORGANIZATION_RELAY, destinationNodeId, List.of(), Objects.requireNonNull(relayNodeId, "relay node ID"));
    }

    // endregion

    // region Public methods

    /**
     * Returns the route class.
     *
     * @return route class
     */
    public Kind kind() {
        return kind;
    }

    /**
     * Returns the final destination.
     *
     * @return destination node ID
     */
    public String destinationNodeId() {
        return destinationNodeId;
    }

    /**
     * Returns the peer path, excluding the local node.
     *
     * @return immutable peer path
     */
    public List<String> path() {
        return path;
    }

    /**
     * Returns the next physical peer or relay endpoint.
     *
     * @return next hop when one exists
     */
    public Optional<String> nextHop() {
        return switch (kind) {
            case PEER_TRANSIT -> Optional.of(path.getFirst());
            case DIRECT -> Optional.of(destinationNodeId);
            case ORGANIZATION_RELAY, UNREACHABLE -> Optional.ofNullable(relayNodeId);
        };
    }

    /**
     * Returns the configured relay identity or endpoint label.
     *
     * @return relay ID when this is a relay route
     */
    public Optional<String> relayNodeId() {
        return Optional.ofNullable(relayNodeId);
    }

    // endregion

    // region Private helpers

    /**
     * Returns whether a path is a valid peer-transit path.
     *
     * @param path              the path
     * @param destinationNodeId the destination it must end at
     * @return whether it has 2 to {@link OverlayForwardingFrame#MAX_HOPS} distinct node IDs ending at the destination
     */
    private static boolean isPeerPath(List<String> path, String destinationNodeId) {
        return path.size() >= 2 && path.size() <= OverlayForwardingFrame.MAX_HOPS && path.getLast().equals(destinationNodeId) && path.stream().allMatch(NodeIdentity::isNodeId)
                && path.size() == new HashSet<>(path).size();
    }

    /**
     * Fails when a shape condition does not hold.
     *
     * @param condition the condition
     * @param message   the failure message
     * @throws IllegalArgumentException when it does not hold
     */
    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }

    // endregion

    /**
     * Route classes ordered by the default selector preference.
     */
    public enum Kind {
        /**
         * A usable direct physical peer session exists.
         */
        DIRECT,
        /**
         * One or more authorized project peers must forward the frame.
         */
        PEER_TRANSIT,
        /**
         * A configured live organization relay is the fallback.
         */
        ORGANIZATION_RELAY,
        /**
         * No currently usable route exists.
         */
        UNREACHABLE
    }
}
