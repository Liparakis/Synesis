package org.synesis.link.candidate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Tests candidate policy filtering, mapped-address normalization, and pair ranking.
 */
final class CandidateNormalizationTest {

    /**
     * Proves that an IPv4-mapped IPv6 address and its IPv4 form are one candidate that keeps the best priority and
     * the four-byte address.
     */
    @Test
    void normalizationDeduplicatesMappedAddressesAndKeepsBestPriority() throws Exception {
        var first = new Candidate(CandidateType.MANUAL, InetAddress.getByName("::ffff:192.0.2.10"), 4433, 20);
        var better = new Candidate(CandidateType.MANUAL, InetAddress.getByName("192.0.2.10"), 4433, 5);

        List<Candidate> normalized = CandidateNormalizer.normalize(List.of(first, better), CandidateGatheringPolicy.defaults());

        assertEquals(1, normalized.size());
        assertEquals(5, normalized.getFirst().priority());
        assertEquals(4, normalized.getFirst().address().getAddress().length);
    }

    /**
     * Proves that unspecified and multicast addresses are refused and that a relay candidate is dropped.
     */
    @Test
    void unsafeAddressesAndRelayPairsAreRejected() throws Exception {
        assertThrows(IllegalArgumentException.class,
                () -> CandidateNormalizer.normalize(List.of(new Candidate(CandidateType.MANUAL, InetAddress.getByName("0.0.0.0"), 4433, 1),
                        new Candidate(CandidateType.MANUAL, InetAddress.getByName("224.0.0.1"), 4433, 1)), CandidateGatheringPolicy.defaults()));
        var relay = new Candidate(CandidateType.RELAY, InetAddress.getByName("192.0.2.1"), 4433, 1);
        assertEquals(0, CandidateNormalizer.normalize(List.of(relay), CandidateGatheringPolicy.defaults()).size());
    }

    /**
     * Proves that pairing a local and a remote candidate skips an incompatible family, names the pair without the
     * address, and gives the same result each time.
     */
    @Test
    void pairRankingAndCompatibilityAreDeterministic() throws Exception {
        var local = new Candidate(CandidateType.LAN, InetAddress.getByName("192.0.2.1"), 4433, 10);
        var remote = new Candidate(CandidateType.MANUAL, InetAddress.getByName("192.0.2.2"), 4433, 10);
        var ipv6 = new Candidate(CandidateType.IPV6, InetAddress.getByName("2001:db8::2"), 4433, 1);
        List<CandidatePair> pairs = CandidatePairs.generate(List.of(local, ipv6), List.of(remote), 8);

        assertEquals(1, pairs.size());
        assertTrue(pairs.getFirst().identifier().startsWith("LAN/MANUAL/h"));
        assertFalse(pairs.getFirst().identifier().contains("192.0.2.1"));
        assertEquals(pairs, CandidatePairs.generate(List.of(local, ipv6), List.of(remote), 8));
    }

    /**
     * Proves that choosing one pair per remote keeps the remote order and drops a remote of an address family the
     * local side lacks.
     */
    @Test
    void onePerRemoteKeepsRemoteOrderAndDropsARemoteOfAFamilyThisMachineLacks() throws Exception {
        var lan = new Candidate(CandidateType.LAN, InetAddress.getByName("192.0.2.1"), 4433, 0);
        var otherLan = new Candidate(CandidateType.LAN, InetAddress.getByName("198.51.100.1"), 4433, 0);
        var remoteV6 = new Candidate(CandidateType.IPV6, InetAddress.getByName("2001:db8::2"), 4433, 0);
        var remoteB = new Candidate(CandidateType.MANUAL, InetAddress.getByName("192.0.2.9"), 4433, 0);
        var remoteA = new Candidate(CandidateType.MANUAL, InetAddress.getByName("192.0.2.2"), 4433, 0);

        assertEquals(List.of(new CandidatePair(lan, remoteB), new CandidatePair(lan, remoteA)), CandidatePairs.onePerRemote(List.of(lan, otherLan), List.of(remoteV6, remoteB, remoteA)));
        assertEquals(List.of(), CandidatePairs.onePerRemote(List.of(lan), List.of(remoteV6)));
    }
}
