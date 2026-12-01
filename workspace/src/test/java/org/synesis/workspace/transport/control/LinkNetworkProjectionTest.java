package org.synesis.workspace.transport.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import org.synesis.link.identity.NodeIdentity;
import org.synesis.link.overlay.OverlayMembershipSnapshot;
import org.synesis.link.overlay.OverlayMembershipView;
import org.synesis.link.overlay.OverlayTopologyAdvertisement;
import org.synesis.link.overlay.OverlayTopologyView;
import org.synesis.link.protocol.HandshakeProof;
import org.synesis.link.protocol.ProtocolVersion;
import org.synesis.link.protocol.HandshakeRole;
import org.synesis.link.protocol.HandshakeTranscript;
import org.synesis.link.session.LivenessListener;
import org.synesis.link.session.LivenessMetrics;
import org.synesis.link.session.LivenessState;
import org.synesis.link.session.PeerSession;
import org.synesis.link.session.ReplayGuard;
import org.synesis.link.session.SessionAuthenticator;
import org.synesis.link.session.SessionCloseReason;

import org.synesis.workspace.transport.control.network.LinkNetworkProjection;
import org.synesis.workspace.transport.control.network.LinkState;
import org.synesis.workspace.transport.control.network.NetworkPeer;
import org.synesis.workspace.transport.control.network.NetworkRoute;
import org.synesis.workspace.transport.control.network.NetworkSnapshot;
import org.synesis.workspace.transport.control.network.RelayState;

/**
 * Proves that the control-plane network adapter consumes real Link overlay objects rather than
 * accepting only pre-shaped HTTP DTOs.
 */
class LinkNetworkProjectionTest {

    // region Tests

    /**
     * Proves that real Link sessions, membership and topology are projected into peers, direct and desired edges, a
     * peer-transit route to the destination and the relay identity.
     */
    @Test
    void mapsAuthenticatedPeerMembershipTopologyAndSelectedRoutes() throws Exception {
        var local = NodeIdentity.generate();
        var transit = NodeIdentity.generate();
        var destination = NodeIdentity.generate();
        var projectId = UUID.randomUUID();
        var now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        var membership = OverlayMembershipSnapshot.create(projectId, 4, now.minusSeconds(1), now.plusSeconds(300), List.of(member(local), member(transit), member(destination)), local);
        var topology = new OverlayTopologyView();
        topology.accept(OverlayTopologyAdvertisement.create(projectId, membership.revision(), 1, now.plusSeconds(60), List.of(destination.nodeId()), transit), membership, now);
        PeerSession session = authenticatedLiveSession(local, transit, now);

        var projection = new LinkNetworkProjection(() -> new LinkState(local.nodeId(),
                List.of(session),
                Optional.of(new OverlayMembershipView(membership)),
                Optional.of(topology),
                Set.of(transit.nodeId()),
                new RelayState("CONNECTED", "127.0.0.1:48124", 2, true, true, "relay-node", true, 0)));

        NetworkSnapshot result = projection.get();

        assertEquals("HEALTHY", result.status());
        assertEquals(List.of(transit.nodeId()), result.peers().stream().map(NetworkPeer::nodeId).toList());
        assertEquals("DIRECT", result.overlay().directEdges().getFirst().status());
        assertTrue(result.overlay().desiredEdges().stream().anyMatch(edge -> edge.fromNodeId().equals(local.nodeId())));
        NetworkRoute route = result.routes().stream().filter(value -> value.destinationNodeId().equals(destination.nodeId())).findFirst().orElseThrow();
        assertEquals("PEER_TRANSIT", route.kind());
        assertEquals(List.of(transit.nodeId(), destination.nodeId()), route.path());
        assertEquals("relay-node", result.relay().relayIdentity());
    }

    /**
     * Proves that a destination with no direct or advertised route is reached through the organisation relay.
     */
    @Test
    void fallsBackToRelayWhenNoDirectOrAdvertisedPeerRouteExists() throws Exception {
        var local = NodeIdentity.generate();
        var destination = NodeIdentity.generate();
        var projectId = UUID.randomUUID();
        var now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        var membership = OverlayMembershipSnapshot.create(projectId, 1, now.minusSeconds(1), now.plusSeconds(300), List.of(member(local), member(destination)), local);
        var projection = new LinkNetworkProjection(() -> new LinkState(local.nodeId(),
                List.of(),
                Optional.of(new OverlayMembershipView(membership)),
                Optional.of(new OverlayTopologyView()),
                Set.of(),
                new RelayState("CONNECTED", "127.0.0.1:48124", 1, true, true, "relay-node", true, 1)));

        NetworkRoute route = projection.get().routes().stream().filter(value -> value.destinationNodeId().equals(destination.nodeId())).findFirst().orElseThrow();

        assertEquals("ORGANIZATION_RELAY", route.kind());
        assertEquals("relay-node", route.relayNodeId());
    }

    // endregion

    // region Helpers

    /**
     * Builds a membership entry that is active for {@code identity}.
     */
    private static OverlayMembershipSnapshot.Member member(NodeIdentity identity) {
        return new OverlayMembershipSnapshot.Member(identity.nodeId(), OverlayMembershipSnapshot.STATUS_ACTIVE, identity.publicKeyEncoded());
    }

    /**
     * Establishes a live, authenticated session between two identities with a control binding that is always ready.
     */
    private static PeerSession authenticatedLiveSession(NodeIdentity local, NodeIdentity remote, Instant now) throws Exception {
        var transcript = HandshakeTranscript.forIdentities(ProtocolVersion.V1, UUID.randomUUID(), 1, 1, new byte[]{1}, new byte[]{2}, local, remote);
        HandshakeProof localProof = SessionAuthenticator.createProof(local, transcript, HandshakeRole.INITIATOR);
        HandshakeProof remoteProof = SessionAuthenticator.createProof(remote, transcript, HandshakeRole.RESPONDER);
        PeerSession session = SessionAuthenticator.establish(local, remote.nodeId(), transcript, localProof, remoteProof, new ReplayGuard(), now);
        session.attachControl(new PeerSession.ControlBinding() {
            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public CompletionStage<Void> closeGracefully(SessionCloseReason reason) {
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public CompletionStage<Void> terminalCompletion() {
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public SessionCloseReason closeReason() {
                return null;
            }

            @Override
            public LivenessState livenessState() {
                return LivenessState.LIVE;
            }

            @Override
            public LivenessMetrics livenessMetrics() {
                return new LivenessMetrics(0, 0, 0, 0, 0, Duration.ZERO, Duration.ZERO, 0, 0, 0, 0, 0);
            }

            @Override
            public void addLivenessListener(LivenessListener listener) {
            }

            @Override
            public void removeLivenessListener(LivenessListener listener) {
            }
        });
        return session;
    }

    // endregion
}
