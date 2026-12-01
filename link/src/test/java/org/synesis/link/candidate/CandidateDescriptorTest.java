package org.synesis.link.candidate;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.synesis.link.identity.NodeIdentity;

/**
 * Verifies canonical, bounded, signed candidate descriptors.
 */
final class CandidateDescriptorTest {

    // region Constants

    /**
     * The issued.
     */
    private static final Instant ISSUED = Instant.parse("2026-01-01T00:00:00Z");

    /**
     * The expires.
     */
    private static final Instant EXPIRES = Instant.parse("2026-01-01T01:00:00Z");

    // endregion

    // region Tests

    /**
     * Proves that candidates given in a different order produce the same signed bytes, and that the descriptor
     * verifies after decoding.
     */
    @Test
    void equivalentCandidateOrderProducesIdenticalBytes() throws Exception {
        NodeIdentity identity = NodeIdentity.generate();
        var lan = new Candidate(CandidateType.LAN, InetAddress.getByName("192.0.2.1"), 4433, 10);
        var ipv6 = new Candidate(CandidateType.IPV6, InetAddress.getByName("2001:db8::1"), 4433, 20);
        CandidateDescriptor first = CandidateDescriptor.create(identity, ISSUED, EXPIRES, List.of(lan, ipv6));
        CandidateDescriptor second = CandidateDescriptor.create(identity, ISSUED, EXPIRES, List.of(ipv6, lan));

        assertArrayEquals(first.encoded(), second.encoded());
        assertTrue(CandidateDescriptor.decode(first.encoded()).verify());
    }

    /**
     * Proves that a flipped byte breaks the signature and that a descriptor is valid inside its lifetime but not at
     * its expiry.
     */
    @Test
    void tamperingAndExpiryAreRejected() throws Exception {
        NodeIdentity identity = NodeIdentity.generate();
        var candidate = new Candidate(CandidateType.MANUAL, InetAddress.getByName("198.51.100.4"), 9443, 1);
        CandidateDescriptor descriptor = CandidateDescriptor.create(identity, ISSUED, EXPIRES, List.of(candidate));
        byte[] tampered = descriptor.encoded();
        tampered[10] ^= 1;
        assertFalse(CandidateDescriptor.decode(tampered).verify());
        assertTrue(descriptor.isValidAt(ISSUED.plusSeconds(30), CandidateDescriptor.DEFAULT_CLOCK_SKEW));
        assertFalse(descriptor.isValidAt(EXPIRES, CandidateDescriptor.DEFAULT_CLOCK_SKEW));
    }

    /**
     * Proves that a repeated candidate is stored once and that a candidate with port 0 is refused.
     */
    @Test
    void duplicateCandidatesNormalizeAndLimitsAreBounded() throws Exception {
        NodeIdentity identity = NodeIdentity.generate();
        var candidate = new Candidate(CandidateType.LAN, InetAddress.getLoopbackAddress(), 4433, 1);
        CandidateDescriptor descriptor = CandidateDescriptor.create(identity, ISSUED, EXPIRES, List.of(candidate, candidate));
        assertEquals(1, descriptor.candidates().size());
        assertThrows(IllegalArgumentException.class, () -> new Candidate(CandidateType.LAN, InetAddress.getLoopbackAddress(), 0, 1));
    }

    // endregion
}
