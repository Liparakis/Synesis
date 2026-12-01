package org.synesis.link.protocol;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.synesis.link.candidate.Candidate;
import org.synesis.link.candidate.CandidateType;
import org.synesis.link.identity.NodeIdentity;

/**
 * Verifies the compact first-contact invitation wire boundary.
 */
final class CompactBootstrapInvitationTest {

    // region Constants

    /**
     * The issued.
     */
    private static final Instant ISSUED = Instant.ofEpochSecond(1_750_000_000L);

    /**
     * The expires.
     */
    private static final Instant EXPIRES = ISSUED.plus(Duration.ofMinutes(10));

    // endregion

    // region Tests

    /**
     * Proves that an invitation with one IPv4 endpoint survives the link with its signature intact, derives its
     * session ID from its fields, has the pinned size and link length, and carries the endpoint as a manual one with
     * priority 0.
     */
    @Test
    void singleIpv4EndpointRetainsAuthenticationAndHitsSizeBudget() throws Exception {
        NodeIdentity host = NodeIdentity.generate();
        var capability = new byte[CompactBootstrapInvitation.MINIMIZED_CAPABILITY_BYTES];
        new Random(17).nextBytes(capability);
        var endpoint = new Candidate(CandidateType.SERVER_REFLEXIVE, InetAddress.getByName("198.51.100.11"), 45_679, 4);

        CompactBootstrapInvitation invitation = CompactBootstrapInvitation.createMinimized(host, ProtocolVersion.V1, ISSUED, EXPIRES, capability, List.of(endpoint));
        var parsed = CompactBootstrapInvitation.fromShareLink(invitation.shareLink());

        assertTrue(invitation.shareLink().startsWith("synesis://join/SLB3-"));
        assertTrue(parsed.verifyAt(ISSUED.plusSeconds(30), Duration.ofMinutes(2)));
        assertArrayEquals(invitation.encoded(), parsed.encoded());
        assertEquals(CompactBootstrapInvitation.sessionIdForMinimized(host.publicKeyEncoded(), capability, ISSUED, EXPIRES), parsed.sessionId());
        assertEquals(2 + 4 + 2 + 12 + 32 + 1 + (1 + 4 + 2) + 64, parsed.encoded().length);
        assertEquals(186, parsed.shareLink().length());
        assertEquals(CandidateType.MANUAL, parsed.endpoints().getFirst().type());
        assertEquals(0, parsed.endpoints().getFirst().priority());
    }

    /**
     * Proves that an invitation with one IPv6 endpoint round-trips through its link with the pinned size and link
     * length.
     */
    @Test
    void singleIpv6EndpointRoundTrips() throws Exception {
        NodeIdentity host = NodeIdentity.generate();
        CompactBootstrapInvitation invitation = CompactBootstrapInvitation.createMinimized(host,
                ProtocolVersion.V1,
                ISSUED,
                EXPIRES,
                new byte[CompactBootstrapInvitation.MINIMIZED_CAPABILITY_BYTES],
                List.of(new Candidate(CandidateType.IPV6, InetAddress.getByName("2001:db8::11"), 4_434, 0)));

        assertEquals(136, invitation.encoded().length);
        assertEquals(202, invitation.shareLink().length());
        var parsed = CompactBootstrapInvitation.fromShareLink(invitation.shareLink());
        assertTrue(parsed.verifyAt(ISSUED.plusSeconds(1), Duration.ZERO));
        assertEquals(CandidateType.IPV6, parsed.endpoints().getFirst().type());
        assertEquals(invitation.shareLink(), parsed.shareLink());
    }

    /**
     * Proves that a flipped capability byte fails verification, that a truncated or padded invitation, a link with
     * another prefix and an unsupported protocol version are each refused.
     */
    @Test
    void minimizedSecurityFieldsRejectTamperingAndMalformedLayout() throws Exception {
        NodeIdentity host = NodeIdentity.generate();
        CompactBootstrapInvitation invitation = CompactBootstrapInvitation.createMinimized(host,
                ProtocolVersion.V1,
                ISSUED,
                EXPIRES,
                new byte[CompactBootstrapInvitation.MINIMIZED_CAPABILITY_BYTES],
                List.of(new Candidate(CandidateType.MANUAL, InetAddress.getByName("203.0.113.7"), 4434, 0)));
        byte[] tamperedCapability = invitation.encoded();
        tamperedCapability[8] ^= 1;
        CompactBootstrapInvitation parsedCapability = CompactBootstrapInvitation.decodeMinimized(tamperedCapability);
        assertFalse(parsedCapability.verifyAt(ISSUED.plusSeconds(1), Duration.ZERO));

        byte[] truncated = java.util.Arrays.copyOf(invitation.encoded(), invitation.encoded().length - 1);
        byte[] trailing = java.util.Arrays.copyOf(invitation.encoded(), invitation.encoded().length + 1);
        assertThrows(java.io.IOException.class, () -> CompactBootstrapInvitation.decodeMinimized(truncated));
        assertThrows(java.io.IOException.class, () -> CompactBootstrapInvitation.decodeMinimized(trailing));
        assertThrows(java.io.IOException.class, () -> CompactBootstrapInvitation.fromShareLink(invitation.shareLink().replace("SLB3-", "SLB4-")));
        assertThrows(IllegalArgumentException.class,
                () -> CompactBootstrapInvitation.createMinimized(host,
                        new ProtocolVersion(2, 0),
                        ISSUED,
                        EXPIRES,
                        new byte[CompactBootstrapInvitation.MINIMIZED_CAPABILITY_BYTES],
                        List.of(new Candidate(CandidateType.MANUAL, InetAddress.getByName("203.0.113.7"), 4434, 0))));
    }

    /**
     * Proves that an invitation with a tampered signature fails verification, and that it is invalid at its expiry
     * and before its issue time beyond the clock skew.
     */
    @Test
    void tamperingAndExpiryFailClosed() throws Exception {
        NodeIdentity host = NodeIdentity.generate();
        CompactBootstrapInvitation invitation = CompactBootstrapInvitation.createMinimized(host,
                ProtocolVersion.V1,
                ISSUED,
                EXPIRES,
                new byte[CompactBootstrapInvitation.MINIMIZED_CAPABILITY_BYTES],
                List.of(new Candidate(CandidateType.MANUAL, InetAddress.getByName("203.0.113.4"), 4433, 0)));
        byte[] tampered = invitation.encoded();
        tampered[tampered.length - 1] ^= 1;
        CompactBootstrapInvitation parsed = CompactBootstrapInvitation.decodeMinimized(tampered);

        assertFalse(parsed.verifyAt(ISSUED.plusSeconds(1), Duration.ofMinutes(2)));
        assertFalse(invitation.verifyAt(EXPIRES, Duration.ZERO));
        assertFalse(invitation.verifyAt(ISSUED.minusSeconds(121), Duration.ofMinutes(2)));
    }

    /**
     * Proves that an invitation with a trailing byte is refused and that a lifetime over the maximum cannot be
     * created.
     */
    @Test
    void rejectsTrailingBytesAndInvalidLifetime() throws Exception {
        NodeIdentity host = NodeIdentity.generate();
        CompactBootstrapInvitation invitation = CompactBootstrapInvitation.createMinimized(host,
                ProtocolVersion.V1,
                ISSUED,
                EXPIRES,
                new byte[CompactBootstrapInvitation.MINIMIZED_CAPABILITY_BYTES],
                List.of(new Candidate(CandidateType.MANUAL, InetAddress.getByName("203.0.113.5"), 4433, 0)));
        byte[] trailing = java.util.Arrays.copyOf(invitation.encoded(), invitation.encoded().length + 1);
        trailing[trailing.length - 1] = 1;

        assertThrows(java.io.IOException.class, () -> CompactBootstrapInvitation.decodeMinimized(trailing));
        assertThrows(IllegalArgumentException.class,
                () -> CompactBootstrapInvitation.createMinimized(host,
                        ProtocolVersion.V1,
                        ISSUED,
                        ISSUED.plus(CompactBootstrapInvitation.MAX_LIFETIME).plusSeconds(1),
                        new byte[CompactBootstrapInvitation.MINIMIZED_CAPABILITY_BYTES],
                        List.of(new Candidate(CandidateType.MANUAL, InetAddress.getByName("203.0.113.5"), 4433, 0))));
    }

    /**
     * Proves that a relay candidate, an unspecified address and a link-local IPv6 address are each refused as an
     * endpoint.
     */
    @Test
    void rejectsUnsafeEndpoint() throws Exception {
        NodeIdentity host = NodeIdentity.generate();
        assertThrows(IllegalArgumentException.class,
                () -> CompactBootstrapInvitation.createMinimized(host,
                        ProtocolVersion.V1,
                        ISSUED,
                        EXPIRES,
                        new byte[CompactBootstrapInvitation.MINIMIZED_CAPABILITY_BYTES],
                        List.of(new Candidate(CandidateType.RELAY, InetAddress.getByName("203.0.113.6"), 4433, 0))));
        assertThrows(IllegalArgumentException.class,
                () -> CompactBootstrapInvitation.createMinimized(host,
                        ProtocolVersion.V1,
                        ISSUED,
                        EXPIRES,
                        new byte[CompactBootstrapInvitation.MINIMIZED_CAPABILITY_BYTES],
                        List.of(new Candidate(CandidateType.MANUAL, InetAddress.getByName("0.0.0.0"), 4433, 0))));
        assertThrows(IllegalArgumentException.class,
                () -> CompactBootstrapInvitation.createMinimized(host,
                        ProtocolVersion.V1,
                        ISSUED,
                        EXPIRES,
                        new byte[CompactBootstrapInvitation.MINIMIZED_CAPABILITY_BYTES],
                        List.of(new Candidate(CandidateType.IPV6, InetAddress.getByName("fe80::1"), 4433, 0))));
    }

    /**
     * Proves that several endpoints of both address families survive the link in the order they were given.
     */
    @Test
    void carriesSeveralEndpointsOfBothFamiliesInTheGivenOrder() throws Exception {
        NodeIdentity host = NodeIdentity.generate();
        List<Candidate> endpoints = List.of(new Candidate(CandidateType.IPV6, InetAddress.getByName("2001:db8::11"), 4_434, 0),
                new Candidate(CandidateType.MANUAL, InetAddress.getByName("192.0.2.10"), 4_434, 0),
                new Candidate(CandidateType.MANUAL, InetAddress.getByName("198.51.100.11"), 45_679, 0));

        var parsed = CompactBootstrapInvitation.fromShareLink(CompactBootstrapInvitation.createMinimized(host,
                ProtocolVersion.V1,
                ISSUED,
                EXPIRES,
                new byte[CompactBootstrapInvitation.MINIMIZED_CAPABILITY_BYTES],
                endpoints).shareLink());

        assertTrue(parsed.verifyAt(ISSUED.plusSeconds(1), Duration.ZERO));
        assertEquals(endpoints, parsed.endpoints());
    }

    /**
     * Proves that an invitation with the maximum number of endpoints is exactly the maximum size, fits the link
     * bound and returns every endpoint.
     */
    @Test
    void aFullInvitationFitsTheLinkBound() throws Exception {
        NodeIdentity host = NodeIdentity.generate();
        List<Candidate> endpoints = new java.util.ArrayList<>();
        for (int index = 1; index <= CompactBootstrapInvitation.MAX_ENDPOINTS; index++) {
            endpoints.add(new Candidate(CandidateType.IPV6, InetAddress.getByName("2001:db8::" + index), 4_434, 0));
        }

        CompactBootstrapInvitation invitation = CompactBootstrapInvitation.createMinimized(host, ProtocolVersion.V1, ISSUED, EXPIRES, new byte[CompactBootstrapInvitation.MINIMIZED_CAPABILITY_BYTES], endpoints);

        assertEquals(CompactBootstrapInvitation.MAX_BYTES, invitation.encoded().length);
        assertTrue(invitation.shareLink().length() <= CompactBootstrapInvitation.MAX_LINK_CHARS);
        assertEquals(endpoints, CompactBootstrapInvitation.fromShareLink(invitation.shareLink()).endpoints());
    }

    /**
     * Proves that an invitation with no endpoint, one with more than the maximum and one with a repeated endpoint
     * are each refused.
     */
    @Test
    void rejectsNoEndpointTooManyEndpointsAndARepeatedEndpoint() throws Exception {
        NodeIdentity host = NodeIdentity.generate();
        var endpoint = new Candidate(CandidateType.MANUAL, InetAddress.getByName("203.0.113.7"), 4434, 0);
        List<Candidate> tooMany = new java.util.ArrayList<>();
        for (int index = 0; index <= CompactBootstrapInvitation.MAX_ENDPOINTS; index++) {
            tooMany.add(new Candidate(CandidateType.MANUAL, InetAddress.getByName("203.0.113.7"), 4434 + index, 0));
        }
        for (List<Candidate> endpoints : List.of(List.<Candidate>of(), tooMany, List.of(endpoint, endpoint))) {
            assertThrows(IllegalArgumentException.class,
                    () -> CompactBootstrapInvitation.createMinimized(host, ProtocolVersion.V1, ISSUED, EXPIRES, new byte[CompactBootstrapInvitation.MINIMIZED_CAPABILITY_BYTES], endpoints));
        }
    }

    /**
     * Proves that decoding refuses an endpoint count of 0, 2 or 9 and an address width of 5 or 16 bytes, which the
     * layout does not allow.
     */
    @Test
    void decodingRejectsAnEndpointCountOrAddressWidthOutsideTheLayout() throws Exception {
        NodeIdentity host = NodeIdentity.generate();
        byte[] encoded = CompactBootstrapInvitation.createMinimized(host,
                ProtocolVersion.V1,
                ISSUED,
                EXPIRES,
                new byte[CompactBootstrapInvitation.MINIMIZED_CAPABILITY_BYTES],
                List.of(new Candidate(CandidateType.MANUAL, InetAddress.getByName("203.0.113.7"), 4434, 0))).encoded();
        int count = 2 + 4 + 2 + 12 + 32;
        for (int[] change : new int[][]{{count, 0}, {count, 2}, {count, 9}, {count + 1, 5}, {count + 1, 16}}) {
            byte[] changed = encoded.clone();
            changed[change[0]] = (byte) change[1];
            assertThrows(java.io.IOException.class, () -> CompactBootstrapInvitation.decodeMinimized(changed));
        }
    }

    /**
     * Proves that endpoint selection takes one endpoint of each kind before repeating a kind, never repeats an
     * endpoint, stops at the maximum and refuses an empty list.
     */
    @Test
    void selectsEveryKindOfEndpointBeforeRepeatingAKindAndStopsAtTheBound() throws Exception {
        List<Candidate> candidates = new java.util.ArrayList<>();
        for (int index = 1; index <= 9; index++) {
            candidates.add(new Candidate(CandidateType.LAN, InetAddress.getByName("192.0.2." + index), 4433, 0));
        }
        var reflexive = new Candidate(CandidateType.SERVER_REFLEXIVE, InetAddress.getByName("198.51.100.10"), 4433, 99);
        var ipv6 = new Candidate(CandidateType.IPV6, InetAddress.getByName("2001:db8::11"), 4433, 0);
        candidates.add(ipv6);
        candidates.add(reflexive);
        candidates.add(ipv6);

        List<Candidate> selected = CompactBootstrapInvitation.selectEndpoints(candidates);

        assertEquals(CompactBootstrapInvitation.MAX_ENDPOINTS, selected.size());
        assertEquals(List.of(reflexive, ipv6, candidates.getFirst()), selected.subList(0, 3));
        assertEquals(selected.size(), new java.util.HashSet<>(selected).size());
        assertThrows(IllegalArgumentException.class, () -> CompactBootstrapInvitation.selectEndpoints(List.of()));
    }

    /**
     * Proves that endpoint selection puts a server-reflexive endpoint ahead of a local one.
     */
    @Test
    void selectsServerReflexiveBeforeLowerPriorityLocalEndpoint() throws Exception {
        var lan = new Candidate(CandidateType.LAN, InetAddress.getByName("192.0.2.10"), 4433, 0);
        var reflexive = new Candidate(CandidateType.SERVER_REFLEXIVE, InetAddress.getByName("198.51.100.10"), 4433, 99);

        assertEquals(List.of(reflexive, lan), CompactBootstrapInvitation.selectEndpoints(List.of(lan, reflexive)));
    }

    /**
     * Proves that a link with the retired SLB2 prefix is refused as an unsupported compact invitation format, like
     * any unknown prefix.
     */
    @Test
    void retiredSlb2LinkIsRejectedLikeAnyUnknownPrefix() throws Exception {
        NodeIdentity host = NodeIdentity.generate();
        CompactBootstrapInvitation invitation = CompactBootstrapInvitation.createMinimized(host,
                ProtocolVersion.V1,
                ISSUED,
                EXPIRES,
                new byte[CompactBootstrapInvitation.MINIMIZED_CAPABILITY_BYTES],
                List.of(new Candidate(CandidateType.MANUAL, InetAddress.getByName("203.0.113.8"), 4434, 0)));
        String slb2 = invitation.shareLink().replace("SLB3-", "SLB2-");

        assertFalse(CompactBootstrapInvitation.isShareLink(slb2));
        assertEquals("unsupported compact invitation link format", assertThrows(java.io.IOException.class, () -> CompactBootstrapInvitation.fromShareLink(slb2)).getMessage());
    }

    // endregion
}
