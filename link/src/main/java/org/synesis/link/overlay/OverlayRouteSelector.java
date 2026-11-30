package org.synesis.link.overlay;

import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import org.synesis.link.identity.NodeIdentity;

/**
 * Deterministic route selector for direct, peer-transit, and relay paths.
 *
 * <p>A direct peer wins, then the shortest peer-transit path through authorized members over advertised adjacencies
 * (ties broken by node ID order), then the configured relay. Only members are ever used as hops.
 */
public final class OverlayRouteSelector {

    // region Constructors

    /**
     * Not instantiable: the class holds static operations.
     */
    private OverlayRouteSelector() {
    }

    // endregion

    // region Public methods

    /**
     * Selects the preferred currently available route.
     *
     * @param localNodeId       local member node ID
     * @param destinationNodeId final destination node ID
     * @param membership        current verified membership
     * @param directNeighbors   currently usable direct peer IDs
     * @param topology          signed topology view
     * @param now               current time
     * @param relayNodeId       live configured relay identity or endpoint label
     * @return deterministic route result
     * @throws GeneralSecurityException if membership is not currently valid
     */
    public static OverlayRoute select(String localNodeId, String destinationNodeId, OverlayMembershipSnapshot membership, Set<String> directNeighbors, OverlayTopologyView topology,
            Instant now, String relayNodeId) throws GeneralSecurityException {
        Objects.requireNonNull(membership, "membership");
        Objects.requireNonNull(directNeighbors, "direct neighbors");
        Objects.requireNonNull(topology, "topology");
        Objects.requireNonNull(now, "now");
        OverlayCodecSupport.requireNodeId(localNodeId);
        OverlayCodecSupport.requireNodeId(destinationNodeId);
        if (!membership.isUsableAt(now) || !membership.allows(localNodeId)) {
            throw new GeneralSecurityException("local membership is not valid for route selection");
        }

        if (!membership.allows(destinationNodeId)) {
            return OverlayRoute.unreachable(destinationNodeId);
        }

        if (directNeighbors.stream().anyMatch(value -> !NodeIdentity.isNodeId(value) || !membership.allows(value))) {
            throw new GeneralSecurityException("direct adjacency contains an unauthorized node");
        }

        if (directNeighbors.contains(destinationNodeId)) {
            return OverlayRoute.direct(destinationNodeId);
        }

        var peerPath = shortestPath(localNodeId, destinationNodeId, directNeighbors, topology.adjacencyGraph(membership, now), membership);
        if (!peerPath.isEmpty()) {
            return OverlayRoute.peerTransit(peerPath);
        }

        if (relayNodeId != null && !relayNodeId.isBlank()) {
            return OverlayRoute.organizationRelay(destinationNodeId, relayNodeId);
        }

        return OverlayRoute.unreachable(destinationNodeId);
    }

    // endregion

    // region Private helpers

    /**
     * Finds the shortest path from a direct neighbor to the destination by breadth-first search, visiting neighbors
     * in node ID order so the result is deterministic.
     *
     * @param localNodeId       this node, never revisited
     * @param destinationNodeId the destination
     * @param directNeighbors   this node's direct peers
     * @param advertised        advertised adjacencies
     * @param membership        current membership
     * @return the hops ending at the destination, at most {@link OverlayForwardingFrame#MAX_HOPS}, or empty
     */
    private static List<String> shortestPath(String localNodeId, String destinationNodeId, Set<String> directNeighbors, Map<String, List<String>> advertised,
            OverlayMembershipSnapshot membership) {
        var pending = new ArrayDeque<List<String>>();
        for (var neighbor : new TreeSet<>(directNeighbors)) {
            if (membership.allows(neighbor)) {
                pending.addLast(List.of(neighbor));
            }
        }
        var visited = new HashSet<String>();
        visited.add(localNodeId);
        while (!pending.isEmpty()) {
            var path = pending.removeFirst();
            var current = path.getLast();
            if (!visited.add(current)) {
                continue;
            }

            if (current.equals(destinationNodeId)) {
                return path;
            }

            if (path.size() >= OverlayForwardingFrame.MAX_HOPS) {
                continue;
            }

            for (var neighbor : new TreeSet<>(advertised.getOrDefault(current, List.of()))) {
                if (membership.allows(neighbor) && !visited.contains(neighbor)) {
                    var extended = new ArrayList<>(path);
                    extended.add(neighbor);
                    pending.addLast(List.copyOf(extended));
                }
            }
        }
        return List.of();
    }

    // endregion
}
