package org.synesis.link.overlay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.synesis.link.identity.NodeIdentity;

/**
 * Exercises the signed overlay records, opaque forwarding, and hop-budget enforcement without opening a physical socket.
 */
final class OverlayProtocolTest {

    // region Helpers

    /**
     * Returns the membership.
     */
    private static OverlayMembershipSnapshot membership(UUID projectId, NodeIdentity authority, NodeIdentity... additionalMembers) throws GeneralSecurityException {
        return membership(projectId, 1, authority, additionalMembers);
    }

    /**
     * Returns the membership.
     */
    private static OverlayMembershipSnapshot membership(UUID projectId, long revision, NodeIdentity authority, NodeIdentity... additionalMembers) throws GeneralSecurityException {
        List<OverlayMembershipSnapshot.Member> members = new java.util.ArrayList<>();
        members.add(new OverlayMembershipSnapshot.Member(authority.nodeId(), OverlayMembershipSnapshot.STATUS_ACTIVE, authority.publicKeyEncoded()));
        Arrays.stream(additionalMembers).map(identity -> new OverlayMembershipSnapshot.Member(identity.nodeId(), OverlayMembershipSnapshot.STATUS_ACTIVE, identity.publicKeyEncoded())).forEach(members::add);
        var issuedAt = Instant.now().minusSeconds(1).truncatedTo(ChronoUnit.MILLIS);
        return OverlayMembershipSnapshot.create(projectId, revision, issuedAt, issuedAt.plusSeconds(300), members, authority);
    }

    /**
     * Receives the propagation.
     */
    private static CompletionStage<Void> receive(OverlayTopologyPropagation propagation, String senderNodeId, OverlayTopologyPropagationFrame frame, Instant now) {
        try {
            return propagation.receive(senderNodeId, frame, now);
        } catch (GeneralSecurityException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    /**
     * Receives the propagation.
     */
    private static CompletionStage<Void> receive(OverlayMembershipPropagation propagation, String senderNodeId, OverlayMembershipPropagationFrame frame, Instant now) {
        try {
            return propagation.receive(senderNodeId, frame, now);
        } catch (GeneralSecurityException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    /**
     * Returns an envelope a forwarding node can only pass on: its ciphertext is fixed bytes no node can open.
     */
    private static OverlayEnvelope opaqueEnvelope(UUID projectId, NodeIdentity origin, NodeIdentity destination) {
        return OverlayEnvelope.sealed(projectId, UUID.randomUUID(), origin.nodeId(), destination.nodeId(), UUID.randomUUID(), 0, new byte[OverlayCodecSupport.AEAD_TAG_BYTES]);
    }

    /**
     * Tells whether connected.
     */
    private static boolean isConnected(Map<String, List<String>> graph) {
        String start = graph.keySet().iterator().next();
        Set<String> seen = new HashSet<>();
        ArrayDeque<String> pending = new ArrayDeque<>();
        pending.add(start);
        while (!pending.isEmpty()) {
            String current = pending.removeFirst();
            if (!seen.add(current)) {
                continue;
            }
            graph.getOrDefault(current, List.of()).forEach(pending::addLast);
        }
        return seen.size() == graph.size();
    }

    // endregion

    // region Tests

    /**
     * Proves that a membership snapshot decodes to the same bytes and verifies, that it admits its authority and
     * peer, and that a tampered copy fails verification.
     */
    @Test
    void membershipRoundTripAndTamperAreVisible() throws Exception {
        NodeIdentity authority = NodeIdentity.generate();
        NodeIdentity peer = NodeIdentity.generate();
        var projectId = UUID.randomUUID();
        OverlayMembershipSnapshot snapshot = membership(projectId, authority, peer);

        assertTrue(snapshot.verify());
        assertTrue(snapshot.allows(authority.nodeId()));
        assertTrue(snapshot.allows(peer.nodeId()));

        OverlayMembershipSnapshot decoded = OverlayMembershipSnapshot.decode(snapshot.encoded());
        assertArrayEquals(snapshot.encoded(), decoded.encoded());
        assertTrue(decoded.verify());

        byte[] tamperedBytes = snapshot.encoded();
        tamperedBytes[tamperedBytes.length - 1] ^= 1;
        OverlayMembershipSnapshot tampered = OverlayMembershipSnapshot.decode(tamperedBytes);
        assertFalse(tampered.verify());
    }

    /**
     * Proves that a refreshed membership is accepted once, then reported as a duplicate, and an older one as stale;
     * that it replaces the origin's stale topology and reaches the other peers once without reflooding; and that the
     * new member can then be bound as a peer.
     */
    @Test
    void membershipRefreshReplacesStaleTopologyAndAddsAuthorizedPeerBinding() throws Exception {
        NodeIdentity authority = NodeIdentity.generate();
        NodeIdentity origin = NodeIdentity.generate();
        NodeIdentity existingPeer = NodeIdentity.generate();
        NodeIdentity newcomer = NodeIdentity.generate();
        var projectId = UUID.randomUUID();
        var now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        OverlayMembershipSnapshot initial = membership(projectId, 1, authority, origin, existingPeer);
        OverlayMembershipSnapshot refreshed = membership(projectId, 2, authority, origin, existingPeer, newcomer);
        var membershipView = new OverlayMembershipView(initial);
        assertEquals(OverlayMembershipView.Acceptance.ACCEPTED, membershipView.accept(refreshed, now));
        assertEquals(OverlayMembershipView.Acceptance.DUPLICATE, membershipView.accept(refreshed, now));
        assertEquals(OverlayMembershipView.Acceptance.STALE, membershipView.accept(initial, now));

        var authorityMembership = new OverlayMembershipView(initial);
        var originMembership = new OverlayMembershipView(initial);
        var existingPeerMembership = new OverlayMembershipView(initial);
        AtomicReference<OverlayMembershipPropagation> authorityPropagationRef = new AtomicReference<>();
        AtomicReference<OverlayMembershipPropagation> originPropagationRef = new AtomicReference<>();
        AtomicReference<OverlayMembershipPropagation> existingPeerPropagationRef = new AtomicReference<>();
        var existingPeerReceives = new AtomicInteger();
        OverlayPeerRegistry<OverlayMembershipPropagation.PeerTransport> authorityPeers = new OverlayPeerRegistry<>();
        OverlayPeerRegistry<OverlayMembershipPropagation.PeerTransport> originPeers = new OverlayPeerRegistry<>();
        OverlayPeerRegistry<OverlayMembershipPropagation.PeerTransport> existingPeerPeers = new OverlayPeerRegistry<>();
        authorityPeers.bind(origin.nodeId(), frame -> receive(originPropagationRef.get(), authority.nodeId(), frame, now));
        originPeers.bind(authority.nodeId(), frame -> receive(authorityPropagationRef.get(), origin.nodeId(), frame, now));
        originPeers.bind(existingPeer.nodeId(), frame -> {
            existingPeerReceives.incrementAndGet();
            return receive(existingPeerPropagationRef.get(), origin.nodeId(), frame, now);
        });
        existingPeerPeers.bind(origin.nodeId(), frame -> receive(originPropagationRef.get(), existingPeer.nodeId(), frame, now));
        var authorityPropagation = new OverlayMembershipPropagation(authority.nodeId(), authorityMembership, authorityPeers);
        var originPropagation = new OverlayMembershipPropagation(origin.nodeId(), originMembership, originPeers);
        var existingPeerPropagation = new OverlayMembershipPropagation(existingPeer.nodeId(), existingPeerMembership, existingPeerPeers);
        authorityPropagationRef.set(authorityPropagation);
        originPropagationRef.set(originPropagation);
        existingPeerPropagationRef.set(existingPeerPropagation);
        OverlayMembershipPropagationFrame encodedPropagation = OverlayMembershipPropagationFrame.create(refreshed, 2);
        assertArrayEquals(encodedPropagation.encoded(), OverlayMembershipPropagationFrame.decode(encodedPropagation.encoded()).encoded());
        authorityPropagation.publish(refreshed, now).toCompletableFuture().join();
        assertEquals(2, authorityMembership.current().revision());
        assertEquals(2, originMembership.current().revision());
        assertEquals(2, existingPeerMembership.current().revision());
        assertTrue(existingPeerMembership.current().allows(newcomer.nodeId()));
        assertEquals(1, existingPeerReceives.get());
        originPropagation.receive(authority.nodeId(), encodedPropagation, now).toCompletableFuture().join();
        assertEquals(1, existingPeerReceives.get(), "duplicate membership snapshots must not reflood");

        var topology = new OverlayTopologyView();
        OverlayTopologyAdvertisement oldAdvertisement = OverlayTopologyAdvertisement.create(projectId, 1, 1, now.plusSeconds(60), List.of(existingPeer.nodeId()), origin);
        assertEquals(OverlayTopologyView.Acceptance.ACCEPTED, topology.accept(oldAdvertisement, initial, now));
        OverlayTopologyAdvertisement refreshedAdvertisement = OverlayTopologyAdvertisement.create(projectId, 2, 1, now.plusSeconds(60), List.of(newcomer.nodeId()), origin);
        assertEquals(OverlayTopologyView.Acceptance.ACCEPTED, topology.accept(refreshedAdvertisement, refreshed, now));
        assertEquals(List.of(newcomer.nodeId()), topology.adjacencyGraph(refreshed, now).get(origin.nodeId()));

        OverlayPeerRegistry<String> peers = new OverlayPeerRegistry<>();
        peers.bind(existingPeer.nodeId(), "existing");
        peers.bind(newcomer.nodeId(), "new");
        assertEquals(Set.of(existingPeer.nodeId(), newcomer.nodeId()), peers.nodeIds());
        assertEquals("new", peers.unbind(newcomer.nodeId()));
        assertFalse(peers.contains(newcomer.nodeId()));
    }

    /**
     * Proves that forwarding frame is opaque and consumes its budget.
     */
    @Test
    void forwardingFrameIsOpaqueAndConsumesItsBudget() throws Exception {
        NodeIdentity authority = NodeIdentity.generate();
        NodeIdentity destination = NodeIdentity.generate();
        NodeIdentity origin = NodeIdentity.generate();
        var projectId = UUID.randomUUID();
        OverlayMembershipSnapshot snapshot = membership(projectId, authority, destination, origin);
        OverlayForwardingFrame frame = OverlayForwardingFrame.create(projectId, destination.nodeId(), UUID.randomUUID(), 3, opaqueEnvelope(projectId, origin, destination).encoded());

        OverlayForwardingFrame decoded = OverlayForwardingFrame.decode(frame.encoded());
        assertEquals(frame.innerRecord().length, decoded.innerRecord().length);
        assertArrayEquals(frame.innerRecord(), decoded.innerRecord());
        OverlayForwardingFrame next = decoded.forwardOneHop();
        assertEquals(2, next.remainingHops());
        assertEquals(1, decoded.forwardOneHop().forwardOneHop().remainingHops());
        assertEquals(0, decoded.forwardOneHop().forwardOneHop().forwardOneHop().remainingHops());
        assertThrows(IllegalStateException.class, () -> decoded.forwardOneHop().forwardOneHop().forwardOneHop().forwardOneHop());
    }

    /**
     * Proves that a topology advertisement is signed and sequenced, so a duplicate and an older one are not accepted
     * and a tampered one is refused, and that routing goes through the transit peer when the direct edge is
     * unavailable, over a relay when allowed and not at all otherwise.
     */
    @Test
    void topologyIsSignedSequencedAndRoutesAroundAForcedTransit() throws Exception {
        NodeIdentity authority = NodeIdentity.generate();
        NodeIdentity transit = NodeIdentity.generate();
        NodeIdentity origin = NodeIdentity.generate();
        var projectId = UUID.randomUUID();
        OverlayMembershipSnapshot snapshot = membership(projectId, authority, transit, origin);
        var now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        OverlayTopologyAdvertisement advertisement = OverlayTopologyAdvertisement.create(projectId, snapshot.revision(), 1, now.plusSeconds(60), List.of(authority.nodeId(), origin.nodeId()), transit);
        OverlayTopologyAdvertisement decoded = OverlayTopologyAdvertisement.decode(advertisement.encoded());
        decoded.verifyAgainst(snapshot, now);

        var view = new OverlayTopologyView();
        assertEquals(OverlayTopologyView.Acceptance.ACCEPTED, view.accept(decoded, snapshot, now));
        assertEquals(OverlayTopologyView.Acceptance.DUPLICATE, view.accept(decoded, snapshot, now));

        OverlayTopologyAdvertisement newer = OverlayTopologyAdvertisement.create(projectId, snapshot.revision(), 2, now.plusSeconds(60), List.of(authority.nodeId(), origin.nodeId()), transit);
        assertEquals(OverlayTopologyView.Acceptance.ACCEPTED, view.accept(newer, snapshot, now));
        assertEquals(OverlayTopologyView.Acceptance.STALE, view.accept(decoded, snapshot, now));
        assertTrue(view.removeOrigin(transit.nodeId()));
        assertTrue(view.advertisement(transit.nodeId()).isEmpty());
        assertFalse(view.removeOrigin(transit.nodeId()));

        byte[] tamperedBytes = advertisement.encoded();
        tamperedBytes[tamperedBytes.length - 1] ^= 1;
        OverlayTopologyAdvertisement tampered = OverlayTopologyAdvertisement.decode(tamperedBytes);
        assertThrows(GeneralSecurityException.class, () -> tampered.verifyAgainst(snapshot, now));

        var forcedTransit = new OverlayTopologyView();
        OverlayTopologyAdvertisement transitToBoth = OverlayTopologyAdvertisement.create(projectId, snapshot.revision(), 1, now.plusSeconds(60), List.of(authority.nodeId(), origin.nodeId()), transit);
        forcedTransit.accept(transitToBoth, snapshot, now);
        OverlayRoute forward = OverlayRouteSelector.select(authority.nodeId(), origin.nodeId(), snapshot, Set.of(transit.nodeId()), forcedTransit, now, null);
        assertEquals(OverlayRoute.Kind.PEER_TRANSIT, forward.kind());
        assertEquals(List.of(transit.nodeId(), origin.nodeId()), forward.path());
        OverlayRoute reverse = OverlayRouteSelector.select(origin.nodeId(), authority.nodeId(), snapshot, Set.of(transit.nodeId()), forcedTransit, now, null);
        assertEquals(List.of(transit.nodeId(), authority.nodeId()), reverse.path());
        assertEquals(OverlayRoute.Kind.DIRECT, OverlayRouteSelector.select(authority.nodeId(), origin.nodeId(), snapshot, Set.of(origin.nodeId()), forcedTransit, now, null).kind());
        assertEquals(OverlayRoute.Kind.ORGANIZATION_RELAY, OverlayRouteSelector.select(authority.nodeId(), origin.nodeId(), snapshot, Set.of(), new OverlayTopologyView(), now, "relay-1").kind());
        assertEquals(OverlayRoute.Kind.UNREACHABLE, OverlayRouteSelector.select(authority.nodeId(), origin.nodeId(), snapshot, Set.of(), new OverlayTopologyView(), now, null).kind());
    }

    /**
     * Proves that the topology policy gives every member between two and the maximum number of neighbours and a
     * connected graph, and that the duplicate guard sees a frame once and again after its entry expires.
     */
    @Test
    void topologyPolicyStaysConnectedAndDuplicateGuardExpiresBoundedly() throws Exception {
        NodeIdentity authority = NodeIdentity.generate();
        List<NodeIdentity> identities = new ArrayList<>();
        identities.add(authority);
        for (int index = 0; index < 7; index++) {
            identities.add(NodeIdentity.generate());
        }
        List<OverlayMembershipSnapshot.Member> members = identities.stream().map(identity -> new OverlayMembershipSnapshot.Member(identity.nodeId(), OverlayMembershipSnapshot.STATUS_ACTIVE, identity.publicKeyEncoded()))
                .toList();
        var projectId = UUID.randomUUID();
        var issuedAt = Instant.now().minusSeconds(1).truncatedTo(ChronoUnit.MILLIS);
        OverlayMembershipSnapshot snapshot = OverlayMembershipSnapshot.create(projectId, 1, issuedAt, issuedAt.plusSeconds(300), members, authority);
        Map<String, List<String>> graph = new OverlayTopologyPolicy().desiredNeighbors(snapshot.members());
        assertEquals(identities.size(), graph.size());
        assertTrue(graph.values().stream().allMatch(neighbors -> neighbors.size() <= OverlayTopologyPolicy.MAX_DEGREE));
        assertTrue(graph.values().stream().allMatch(neighbors -> neighbors.size() >= 2));
        assertTrue(isConnected(graph));

        OverlayForwardingFrame frame = OverlayForwardingFrame.create(projectId, identities.get(2).nodeId(), UUID.randomUUID(), 4, opaqueEnvelope(projectId, identities.get(1), identities.get(2)).encoded());
        var guard = new OverlayDuplicateGuard(2, Duration.ofSeconds(1));
        assertTrue(guard.firstSeen(frame, issuedAt));
        assertFalse(guard.firstSeen(frame, issuedAt.plusMillis(100)));
        assertTrue(guard.firstSeen(frame, issuedAt.plusSeconds(2)));
    }

    /**
     * Proves that a signed topology advertisement reaches every peer through the direct peers once, spending hops,
     * and is not flooded again when it arrives a second time.
     */
    @Test
    void signedTopologyPropagatesThroughDirectPeersWithBoundedFlooding() throws Exception {
        NodeIdentity authority = NodeIdentity.generate();
        NodeIdentity origin = NodeIdentity.generate();
        NodeIdentity transit = NodeIdentity.generate();
        NodeIdentity destination = NodeIdentity.generate();
        var projectId = UUID.randomUUID();
        OverlayMembershipSnapshot snapshot = membership(projectId, authority, origin, transit, destination);
        var now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        var originView = new OverlayTopologyView();
        var transitView = new OverlayTopologyView();
        var destinationView = new OverlayTopologyView();
        AtomicReference<OverlayTopologyPropagation> originRef = new AtomicReference<>();
        AtomicReference<OverlayTopologyPropagation> transitRef = new AtomicReference<>();
        AtomicReference<OverlayTopologyPropagation> destinationRef = new AtomicReference<>();
        var destinationSends = new AtomicInteger();
        var destinationBudget = new AtomicInteger(-1);

        var originPropagation = new OverlayTopologyPropagation(origin.nodeId(), snapshot, originView, Map.of(transit.nodeId(), frame -> receive(transitRef.get(), origin.nodeId(), frame, now)));
        var transitPropagation = new OverlayTopologyPropagation(transit.nodeId(),
                snapshot,
                transitView,
                Map.of(origin.nodeId(), frame -> receive(originRef.get(), transit.nodeId(), frame, now), destination.nodeId(), frame -> {
                    destinationSends.incrementAndGet();
                    destinationBudget.set(frame.remainingHops());
                    return receive(destinationRef.get(), transit.nodeId(), frame, now);
                }));
        var destinationPropagation = new OverlayTopologyPropagation(destination.nodeId(),
                snapshot,
                destinationView,
                Map.of(transit.nodeId(), frame -> receive(transitRef.get(), destination.nodeId(), frame, now)));
        originRef.set(originPropagation);
        transitRef.set(transitPropagation);
        destinationRef.set(destinationPropagation);

        OverlayTopologyAdvertisement advertisement = OverlayTopologyAdvertisement.create(projectId, snapshot.revision(), 1, now.plusSeconds(60), List.of(transit.nodeId()), origin);
        originPropagation.publish(advertisement, now).toCompletableFuture().join();

        assertEquals(1, destinationSends.get());
        assertEquals(7, destinationBudget.get());
        assertEquals(OverlayTopologyView.Acceptance.DUPLICATE, transitView.accept(OverlayTopologyAdvertisement.decode(advertisement.encoded()), snapshot, now));
        assertTrue(originView.advertisement(origin.nodeId()).isPresent());
        assertTrue(transitView.advertisement(origin.nodeId()).isPresent());
        assertTrue(destinationView.advertisement(origin.nodeId()).isPresent());

        OverlayTopologyPropagationFrame frame = OverlayTopologyPropagationFrame.create(advertisement, 2);
        assertArrayEquals(frame.encoded(), OverlayTopologyPropagationFrame.decode(frame.encoded()).encoded());
        transitPropagation.receive(origin.nodeId(), frame, now).toCompletableFuture().join();
        assertEquals(1, destinationSends.get(), "duplicate advertisements must not reflood");
    }

    /**
     * Proves that topology propagation still tries the later peers after a send fails and then reports the first
     * failure.
     */
    @Test
    void topologyPropagationContinuesAfterPeerFailuresAndReturnsFirstFailure() throws Exception {
        NodeIdentity local = NodeIdentity.generate();
        NodeIdentity firstPeer = NodeIdentity.generate();
        NodeIdentity secondPeer = NodeIdentity.generate();
        var projectId = UUID.randomUUID();
        OverlayMembershipSnapshot snapshot = membership(projectId, local, firstPeer, secondPeer);
        var now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        OverlayPeerRegistry<OverlayTopologyPropagation.PeerTransport> peers = new OverlayPeerRegistry<>();
        var sends = new AtomicInteger();
        var firstFailure = new IllegalStateException("first peer failed");
        var secondFailure = new IllegalStateException("second peer failed");
        OverlayTopologyPropagation.PeerTransport transport = frame -> sends.getAndIncrement() == 0 ? CompletableFuture.failedFuture(firstFailure) : CompletableFuture.failedFuture(secondFailure);
        peers.bind(firstPeer.nodeId(), transport);
        peers.bind(secondPeer.nodeId(), transport);
        var propagation = new OverlayTopologyPropagation(local.nodeId(), new OverlayMembershipView(snapshot), new OverlayTopologyView(), peers);
        OverlayTopologyAdvertisement advertisement = OverlayTopologyAdvertisement.create(projectId, snapshot.revision(), 1, now.plusSeconds(60), List.of(firstPeer.nodeId()), local);

        CompletionException failure = assertThrows(CompletionException.class, () -> propagation.publish(advertisement, now).toCompletableFuture().join());
        assertSame(firstFailure, failure.getCause());
        assertEquals(2, sends.get(), "later peers must still be attempted after a failed send");
    }

    /**
     * Proves that membership propagation still tries the later peers after a send fails and then reports the first
     * failure.
     */
    @Test
    void membershipPropagationContinuesAfterPeerFailuresAndReturnsFirstFailure() throws Exception {
        NodeIdentity local = NodeIdentity.generate();
        NodeIdentity[] remotes = {NodeIdentity.generate(), NodeIdentity.generate(), NodeIdentity.generate()};
        var projectId = UUID.randomUUID();
        var now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        OverlayPeerRegistry<OverlayMembershipPropagation.PeerTransport> peers = new OverlayPeerRegistry<>();
        var sends = new AtomicInteger();
        var firstFailure = new IllegalStateException("first peer failed");
        OverlayMembershipPropagation.PeerTransport transport = frame -> {
            if (sends.getAndIncrement() == 0) {
                throw firstFailure;
            }
            return CompletableFuture.completedFuture(null);
        };
        for (NodeIdentity remote : remotes) {
            peers.bind(remote.nodeId(), transport);
        }
        var propagation = new OverlayMembershipPropagation(local.nodeId(), new OverlayMembershipView(membership(projectId, 1, local, remotes)), peers);
        OverlayMembershipSnapshot refreshed = membership(projectId, 2, local, remotes);

        CompletionException failure = assertThrows(CompletionException.class, () -> propagation.publish(refreshed, now).toCompletableFuture().join());
        assertSame(firstFailure, failure.getCause());
        assertEquals(3, sends.get(), "later peers must still be attempted after a failed send");
    }

    /**
     * Proves that in an eight-member overlay an encrypted message crosses peer transit in both directions and
     * arrives with no hops left, readable only by the receiver.
     */
    @Test
    void eightMemberOverlayRoutesOpaqueMessagesInBothDirections() throws Exception {
        List<NodeIdentity> members = new ArrayList<>();
        for (int index = 0; index < 8; index++) {
            members.add(NodeIdentity.generate());
        }
        var projectId = UUID.randomUUID();
        OverlayMembershipSnapshot snapshot = membership(projectId, members.get(0), members.subList(1, members.size()).toArray(NodeIdentity[]::new));
        var now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        Map<String, List<String>> desired = new OverlayTopologyPolicy().desiredNeighbors(snapshot.members());
        List<NodeIdentity> ordered = members.stream().sorted(Comparator.comparing(NodeIdentity::nodeId)).toList();

        Map<String, OverlayTopologyAdvertisement> advertisements = new HashMap<>();
        for (NodeIdentity member : members) {
            OverlayTopologyAdvertisement advertisement = OverlayTopologyAdvertisement.create(projectId, snapshot.revision(), 1, now.plusSeconds(300), desired.get(member.nodeId()), member);
            advertisements.put(member.nodeId(), advertisement);
        }
        Map<String, OverlayTopologyView> views = new HashMap<>();
        for (NodeIdentity member : members) {
            var view = new OverlayTopologyView();
            for (OverlayTopologyAdvertisement advertisement : advertisements.values()) {
                view.accept(advertisement, snapshot, now);
            }
            views.put(member.nodeId(), view);
        }

        Map<String, AtomicReference<OverlayForwarder>> forwarderRefs = new HashMap<>();
        Map<String, AtomicReference<OverlayForwardingFrame>> deliveries = new HashMap<>();
        for (NodeIdentity member : members) {
            forwarderRefs.put(member.nodeId(), new AtomicReference<>());
            deliveries.put(member.nodeId(), new AtomicReference<>());
        }
        Map<String, OverlayForwarder> forwarders = new HashMap<>();
        for (NodeIdentity member : members) {
            Map<String, OverlayForwarder.PeerTransport> peers = new HashMap<>();
            for (String neighbor : desired.get(member.nodeId())) {
                peers.put(neighbor, frame -> forwarderRefs.get(neighbor).get().forwardFrom(member.nodeId(), frame, now));
            }
            AtomicReference<OverlayForwardingFrame> delivery = deliveries.get(member.nodeId());
            var forwarder = new OverlayForwarder(member.nodeId(), snapshot, views.get(member.nodeId()), new OverlayDuplicateGuard(128), peers, frame -> {
                delivery.set(frame);
                return CompletableFuture.completedFuture(null);
            });
            forwarderRefs.get(member.nodeId()).set(forwarder);
            forwarders.put(member.nodeId(), forwarder);
        }

        NodeIdentity origin = ordered.get(0);
        NodeIdentity destination = ordered.get(4);
        OverlayRoute route = OverlayRouteSelector.select(origin.nodeId(), destination.nodeId(), snapshot, Set.copyOf(desired.get(origin.nodeId())), views.get(origin.nodeId()), now, null);
        assertEquals(OverlayRoute.Kind.PEER_TRANSIT, route.kind());
        assertTrue(route.path().size() >= 2);

        OverlayEnvelope forwardEnvelope = opaqueEnvelope(projectId, origin, destination);
        OverlayForwardingFrame forwardFrame = OverlayForwardingFrame.create(projectId, destination.nodeId(), forwardEnvelope.messageId(), route.path().size(), forwardEnvelope.encoded());
        forwarders.get(origin.nodeId()).forward(forwardFrame, now).toCompletableFuture().join();
        OverlayForwardingFrame deliveredForward = deliveries.get(destination.nodeId()).get();
        assertTrue(deliveredForward != null);
        assertEquals(0, deliveredForward.remainingHops());
        assertArrayEquals(forwardEnvelope.encoded(), deliveredForward.innerRecord());

        OverlayRoute reverseRoute = OverlayRouteSelector.select(destination.nodeId(), origin.nodeId(), snapshot, Set.copyOf(desired.get(destination.nodeId())), views.get(destination.nodeId()), now, null);
        assertEquals(OverlayRoute.Kind.PEER_TRANSIT, reverseRoute.kind());
        OverlayEnvelope reverseEnvelope = opaqueEnvelope(projectId, destination, origin);
        OverlayForwardingFrame reverseFrame = OverlayForwardingFrame.create(projectId, origin.nodeId(), reverseEnvelope.messageId(), reverseRoute.path().size(), reverseEnvelope.encoded());
        forwarders.get(destination.nodeId()).forward(reverseFrame, now).toCompletableFuture().join();
        OverlayForwardingFrame deliveredReverse = deliveries.get(origin.nodeId()).get();
        assertTrue(deliveredReverse != null);
        assertEquals(0, deliveredReverse.remainingHops());
        assertArrayEquals(reverseEnvelope.encoded(), deliveredReverse.innerRecord());
    }

    /**
     * Proves that the peer forwarder passes the envelope on without being able to read it, delivers it to the
     * destination, refuses a repeat as a duplicate and a frame that has too few hops left.
     */
    @Test
    void peerForwarderKeepsEnvelopeOpaqueAndSuppressesDuplicates() throws Exception {
        NodeIdentity authority = NodeIdentity.generate();
        NodeIdentity transit = NodeIdentity.generate();
        NodeIdentity destination = NodeIdentity.generate();
        var projectId = UUID.randomUUID();
        OverlayMembershipSnapshot snapshot = membership(projectId, authority, transit, destination);
        var now = Instant.now().truncatedTo(ChronoUnit.MILLIS);

        var authorityTopology = new OverlayTopologyView();
        authorityTopology.accept(OverlayTopologyAdvertisement.create(projectId, snapshot.revision(), 1, now.plusSeconds(60), List.of(destination.nodeId()), transit), snapshot, now);
        OverlayEnvelope envelope = opaqueEnvelope(projectId, authority, destination);
        AtomicReference<OverlayForwardingFrame> delivered = new AtomicReference<>();

        var destinationForwarder = new OverlayForwarder(destination.nodeId(), snapshot, new OverlayTopologyView(), new OverlayDuplicateGuard(32), Map.of(), frame -> {
            delivered.set(frame);
            return CompletableFuture.completedFuture(null);
        });
        AtomicReference<OverlayForwarder> destinationRef = new AtomicReference<>(destinationForwarder);
        var transitForwarder = new OverlayForwarder(transit.nodeId(),
                snapshot,
                new OverlayTopologyView(),
                new OverlayDuplicateGuard(32),
                Map.of(destination.nodeId(), frame -> destinationRef.get().forward(frame, now)),
                frame -> CompletableFuture.failedFuture(new IllegalStateException("transit cannot deliver")));
        AtomicReference<OverlayForwarder> transitRef = new AtomicReference<>(transitForwarder);
        var authorityForwarder = new OverlayForwarder(authority.nodeId(),
                snapshot,
                authorityTopology,
                new OverlayDuplicateGuard(32),
                Map.of(transit.nodeId(), frame -> transitRef.get().forward(frame, now)),
                frame -> CompletableFuture.failedFuture(new IllegalStateException("origin is not destination")));

        OverlayForwardingFrame frame = OverlayForwardingFrame.create(projectId, destination.nodeId(), envelope.messageId(), 2, envelope.encoded());
        authorityForwarder.forward(frame, now).toCompletableFuture().join();
        OverlayForwardingFrame finalFrame = delivered.get();
        assertTrue(finalFrame != null);
        assertEquals(0, finalFrame.remainingHops());
        assertArrayEquals(envelope.encoded(), finalFrame.innerRecord());
        assertThrows(CompletionException.class, () -> destinationForwarder.forward(finalFrame, now).toCompletableFuture().join());

        OverlayForwardingFrame tooShort = OverlayForwardingFrame.create(projectId, destination.nodeId(), UUID.randomUUID(), 1, envelope.encoded());
        CompletionException failure = assertThrows(CompletionException.class, () -> authorityForwarder.forward(tooShort, now).toCompletableFuture().join());
        assertEquals(OverlayForwardingException.Failure.HOP_LIMIT_EXCEEDED, ((OverlayForwardingException) failure.getCause()).failure());
    }

    // endregion

}
