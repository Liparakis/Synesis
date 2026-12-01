package org.synesis.link.overlay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.spec.NamedParameterSpec;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.synesis.link.identity.NodeIdentity;

/**
 * Pins the encoded bytes of every overlay wire record and what its decoder does with a trailing
 * byte and a truncated input. Every identity and ephemeral key comes from a fixed seed, and
 * Ed25519 signatures are deterministic, so the same inputs must always produce the same bytes.
 */
final class OverlayWireCompatibilityTest {

    // region Constants

    /**
     * The trailing.
     */
    private static final String TRAILING = "trailing overlay record bytes";

    /**
     * The project.
     */
    private static final UUID PROJECT = UUID.fromString("00112233-4455-6677-8899-aabbccddeeff");

    /**
     * The message.
     */
    private static final UUID MESSAGE = UUID.fromString("0f1e2d3c-4b5a-6978-8796-a5b4c3d2e1f0");

    /**
     * The session.
     */
    private static final UUID SESSION = UUID.fromString("c0c1c2c3-c4c5-c6c7-c8c9-cacbcccdcecf");

    /**
     * The issued.
     */
    private static final Instant ISSUED = Instant.ofEpochMilli(1_750_000_000_123L);

    /**
     * The expires.
     */
    private static final Instant EXPIRES = Instant.ofEpochMilli(1_750_000_600_123L);

    /**
     * The revision.
     */
    private static final long REVISION = 7;

    /**
     * The ciphertext.
     */
    private static final byte[] CIPHERTEXT = unhex("a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3");

    /**
     * The envelope.
     */
    private static final String ENVELOPE =
            "534c45310100112233445566778899aabbccddeeff0f1e2d3c4b5a69788796a5b4c3d2e1f0503d8ee46d581c64" + "9966569ae095e27041de83322e8e0480e5539e00d2d5d874744f36cca67eb1912cb282e08e86bd2fe0d09004a2"
                    + "8cf6e7c6bd56cdd6bf65aac0c1c2c3c4c5c6c7c8c9cacbcccdcecf00000000000000030014a0a1a2a3a4a5a6a7" + "a8a9aaabacadaeafb0b1b2b3";

    /**
     * The forwarding.
     */
    private static final String FORWARDING =
            "534c46310100112233445566778899aabbccddeeff744f36cca67eb1912cb282e08e86bd2fe0d09004a28cf6e7" + "c6bd56cdd6bf65aa0f1e2d3c4b5a69788796a5b4c3d2e1f0050093534c45310100112233445566778899aabbcc"
                    + "ddeeff0f1e2d3c4b5a69788796a5b4c3d2e1f0503d8ee46d581c649966569ae095e27041de83322e8e0480e553" + "9e00d2d5d874744f36cca67eb1912cb282e08e86bd2fe0d09004a28cf6e7c6bd56cdd6bf65aac0c1c2c3c4c5c6"
                    + "c7c8c9cacbcccdcecf00000000000000030014a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3";

    /**
     * The membership.
     */
    private static final String MEMBERSHIP =
            "534c4d310100112233445566778899aabbccddeeff503d8ee46d581c649966569ae095e27041de83322e8e0480" + "e5539e00d2d5d8740000000000000007000001977420dc7b00000197742a043b043532fb2b134488a2a18f2a07"
                    + "cd6db85b4c1b808ddb10972f0ad5526856177bd401002c302a300506032b657003210017cb79fb2b4120f2b1ec" + "65e4198d6e08b28e813feb01e4a400839b85e18080ce503d8ee46d581c649966569ae095e27041de83322e8e04"
                    + "80e5539e00d2d5d87400002c302a300506032b6570032100d04ab232742bb4ab3a1368bd4615e4e6d0224ab71a" + "016baf8520a332c977873755ddbb3ea4e4011206a0eab2aa2aeb47104d64fd58b4811ba91adcca7ebac23d0000"
                    + "2c302a300506032b657003210034b4d9043156cb6dcf0beb0a2949b7559c940d2bcb6dbe8c53a9b30278e3a746" + "744f36cca67eb1912cb282e08e86bd2fe0d09004a28cf6e7c6bd56cdd6bf65aa00002c302a300506032b657003"
                    + "2100a09aa5f47a6759802ff955f8dc2d2a14a5c99d23be97f864127ff9383455a4f000409870b605f41e9933b7" + "69b24f20b9771201a0b7133e0f59065d52029a380241898f6d78c5f73ca38104d634f1150462fb9655a24d0c4b"
                    + "87f1faa89f14996fc602";

    /**
     * The topology.
     */
    private static final String TOPOLOGY =
            "534c54310100112233445566778899aabbccddeeff503d8ee46d581c649966569ae095e27041de83322e8e0480" + "e5539e00d2d5d8740000000000000007000000000000000900000197742a043b0255ddbb3ea4e4011206a0eab2"
                    + "aa2aeb47104d64fd58b4811ba91adcca7ebac23d744f36cca67eb1912cb282e08e86bd2fe0d09004a28cf6e7c6" + "bd56cdd6bf65aa004015df479dddccca9e2e0f890fe123164ccdb5faa6e01bd96efd8b4b955811cf5fb087cf32"
                    + "ee5bab548c3f4585acd3a1e1f452cd90c4aba1c9f35f92e6e472af0a";

    /**
     * The membership frame.
     */
    private static final String MEMBERSHIP_FRAME =
            "534c50320100112233445566778899aabbccddeeff503d8ee46d581c649966569ae095e27041de83322e8e0480" + "e5539e00d2d5d87400000000000000070401cc534c4d310100112233445566778899aabbccddeeff503d8ee46d"
                    + "581c649966569ae095e27041de83322e8e0480e5539e00d2d5d8740000000000000007000001977420dc7b0000" + "0197742a043b043532fb2b134488a2a18f2a07cd6db85b4c1b808ddb10972f0ad5526856177bd401002c302a30"
                    + "0506032b657003210017cb79fb2b4120f2b1ec65e4198d6e08b28e813feb01e4a400839b85e18080ce503d8ee4" + "6d581c649966569ae095e27041de83322e8e0480e5539e00d2d5d87400002c302a300506032b6570032100d04a"
                    + "b232742bb4ab3a1368bd4615e4e6d0224ab71a016baf8520a332c977873755ddbb3ea4e4011206a0eab2aa2aeb" + "47104d64fd58b4811ba91adcca7ebac23d00002c302a300506032b657003210034b4d9043156cb6dcf0beb0a29"
                    + "49b7559c940d2bcb6dbe8c53a9b30278e3a746744f36cca67eb1912cb282e08e86bd2fe0d09004a28cf6e7c6bd" + "56cdd6bf65aa00002c302a300506032b6570032100a09aa5f47a6759802ff955f8dc2d2a14a5c99d23be97f864"
                    + "127ff9383455a4f000409870b605f41e9933b769b24f20b9771201a0b7133e0f59065d52029a380241898f6d78" + "c5f73ca38104d634f1150462fb9655a24d0c4b87f1faa89f14996fc602";

    /**
     * The topology frame.
     */
    private static final String TOPOLOGY_FRAME =
            "534c50310100112233445566778899aabbccddeeff503d8ee46d581c649966569ae095e27041de83322e8e0480" + "e5539e00d2d5d87400000000000000090400d0534c54310100112233445566778899aabbccddeeff503d8ee46d"
                    + "581c649966569ae095e27041de83322e8e0480e5539e00d2d5d874000000000000000700000000000000090000" + "0197742a043b0255ddbb3ea4e4011206a0eab2aa2aeb47104d64fd58b4811ba91adcca7ebac23d744f36cca67e"
                    + "b1912cb282e08e86bd2fe0d09004a28cf6e7c6bd56cdd6bf65aa004015df479dddccca9e2e0f890fe123164ccd" + "b5faa6e01bd96efd8b4b955811cf5fb087cf32ee5bab548c3f4585acd3a1e1f452cd90c4aba1c9f35f92e6e472" + "af0a";

    // endregion

    // region Nested types

    /**
     * Decoder, a test-only interface.
     */
    private interface Decoder {

        /**
         * Decodes the bytes.
         */
        void decode(byte[] bytes) throws IOException;
    }

    /**
     * Fixed random, a test-only class.
     */
    private static final class FixedRandom extends SecureRandom {

        /**
         * The serial version uid.
         */
        private static final long serialVersionUID = 1L;

        /**
         * The value.
         */
        private final int value;

        /**
         * Creates the fixed random.
         */
        FixedRandom(int value) {
            this.value = value;
        }

        /**
         * Nexts the bytes.
         */
        @Override
        public void nextBytes(byte[] bytes) {
            Arrays.fill(bytes, (byte) value);
        }
    }

    // endregion

    // region Helpers

    /**
     * Unhexes the value.
     */
    private static byte[] unhex(String value) {
        return HexFormat.of().parseHex(value);
    }

    /**
     * Hexes the value.
     */
    private static String hex(byte[] value) {
        return HexFormat.of().formatHex(value);
    }

    /**
     * Returns the with trailing byte.
     */
    private static byte[] withTrailingByte(String hexValue) {
        return unhex(hexValue + "00");
    }

    /**
     * Returns the truncated.
     */
    private static byte[] truncated(String hexValue) {
        return Arrays.copyOf(unhex(hexValue), hexValue.length() / 2 - 1);
    }

    /**
     * Asserts the rejected.
     */
    private static void assertRejected(Decoder decoder, byte[] bytes, String message) {
        IOException failure = assertThrows(IOException.class, () -> decoder.decode(bytes));
        assertEquals(message, failure.getMessage());
    }

    /**
     * Returns the key pair.
     */
    private static KeyPair keyPair(String algorithm, int seed) throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance(algorithm);
        generator.initialize(new NamedParameterSpec(algorithm), new FixedRandom(seed));
        return generator.generateKeyPair();
    }

    /**
     * Returns the identity.
     */
    private static NodeIdentity identity(int seed) throws GeneralSecurityException {
        return NodeIdentity.from(keyPair("Ed25519", seed));
    }

    /**
     * Returns the member.
     */
    private static OverlayMembershipSnapshot.Member member(NodeIdentity identity, int status) {
        return new OverlayMembershipSnapshot.Member(identity.nodeId(), status, identity.publicKeyEncoded());
    }

    /**
     * Returns the membership.
     */
    private static OverlayMembershipSnapshot membership() throws GeneralSecurityException {
        NodeIdentity authority = identity(0x11);
        return OverlayMembershipSnapshot.create(PROJECT,
                REVISION,
                ISSUED,
                EXPIRES,
                List.of(member(identity(0x33), OverlayMembershipSnapshot.STATUS_REVOKED),
                        member(authority, OverlayMembershipSnapshot.STATUS_ACTIVE),
                        member(identity(0x22), OverlayMembershipSnapshot.STATUS_ACTIVE),
                        member(identity(0x66), OverlayMembershipSnapshot.STATUS_ACTIVE)),
                authority);
    }

    /**
     * Returns the topology.
     */
    private static OverlayTopologyAdvertisement topology() throws GeneralSecurityException {
        return OverlayTopologyAdvertisement.create(PROJECT, REVISION, 9, EXPIRES, List.of(identity(0x66).nodeId(), identity(0x22).nodeId()), identity(0x11));
    }

    /**
     * Returns the envelope.
     */
    private static OverlayEnvelope envelope() throws GeneralSecurityException {
        return OverlayEnvelope.sealed(PROJECT, MESSAGE, identity(0x11).nodeId(), identity(0x22).nodeId(), SESSION, 3, CIPHERTEXT);
    }

    // endregion

    // region Tests

    /**
     * Proves that the overlay envelope encodes to the pinned bytes, reads every field back, and refuses a trailing
     * byte and a truncated ciphertext.
     */
    @Test
    void envelopeSle1KeepsCanonicalBytes() throws Exception {
        assertEquals(ENVELOPE, hex(envelope().encoded()));

        OverlayEnvelope decoded = OverlayEnvelope.decode(unhex(ENVELOPE));
        assertEquals(ENVELOPE, hex(decoded.encoded()));
        assertTrue(ENVELOPE.startsWith("534c453101"));
        assertEquals(PROJECT, decoded.projectId());
        assertEquals(MESSAGE, decoded.messageId());
        assertEquals(identity(0x11).nodeId(), decoded.originNodeId());
        assertEquals(identity(0x22).nodeId(), decoded.destinationNodeId());
        assertEquals(SESSION, decoded.sessionId());
        assertEquals(3, decoded.sequence());
        assertArrayEquals(CIPHERTEXT, decoded.ciphertext());

        assertRejected(OverlayEnvelope::decode, withTrailingByte(ENVELOPE), TRAILING);
        assertRejected(OverlayEnvelope::decode, truncated(ENVELOPE), "invalid envelope ciphertext length");
    }

    /**
     * Proves that the forwarding frame encodes to the pinned bytes, reads its destination, message ID, hop budget
     * and inner record back, and refuses a trailing byte and a truncated record.
     */
    @Test
    void forwardingFrameSlf1KeepsCanonicalBytes() throws Exception {
        OverlayForwardingFrame frame = OverlayForwardingFrame.create(PROJECT, identity(0x22).nodeId(), MESSAGE, 5, envelope().encoded());
        assertEquals(FORWARDING, hex(frame.encoded()));

        OverlayForwardingFrame decoded = OverlayForwardingFrame.decode(unhex(FORWARDING));
        assertEquals(FORWARDING, hex(decoded.encoded()));
        assertTrue(FORWARDING.startsWith("534c463101"));
        assertEquals(PROJECT, decoded.projectId());
        assertEquals(identity(0x22).nodeId(), decoded.destinationNodeId());
        assertEquals(MESSAGE, decoded.messageId());
        assertEquals(5, decoded.remainingHops());
        assertArrayEquals(envelope().encoded(), decoded.innerRecord());

        assertRejected(OverlayForwardingFrame::decode, withTrailingByte(FORWARDING), TRAILING);
        assertRejected(OverlayForwardingFrame::decode, truncated(FORWARDING), "invalid forwarding inner record length");
    }

    /**
     * Proves that the membership snapshot encodes to the pinned bytes, reads its members and revoked status back,
     * verifies, is usable after issue, and refuses a trailing byte and a truncated signature.
     */
    @Test
    void membershipSnapshotSlm1KeepsCanonicalBytes() throws Exception {
        assertEquals(MEMBERSHIP, hex(membership().encoded()));

        OverlayMembershipSnapshot decoded = OverlayMembershipSnapshot.decode(unhex(MEMBERSHIP));
        assertEquals(MEMBERSHIP, hex(decoded.encoded()));
        assertTrue(MEMBERSHIP.startsWith("534c4d3101"));
        assertEquals(PROJECT, decoded.projectId());
        assertEquals(identity(0x11).nodeId(), decoded.authorityNodeId());
        assertEquals(REVISION, decoded.revision());
        assertEquals(ISSUED, decoded.issuedAt());
        assertEquals(EXPIRES, decoded.expiresAt());
        assertEquals(4, decoded.members().size());
        assertTrue(decoded.allows(identity(0x11).nodeId()));
        assertTrue(decoded.allows(identity(0x22).nodeId()));
        assertEquals(OverlayMembershipSnapshot.STATUS_REVOKED, decoded.member(identity(0x33).nodeId()).orElseThrow().status());
        assertTrue(decoded.verify());
        assertTrue(decoded.isUsableAt(ISSUED.plusSeconds(1)));

        assertRejected(OverlayMembershipSnapshot::decode, withTrailingByte(MEMBERSHIP), TRAILING);
        assertRejected(OverlayMembershipSnapshot::decode, truncated(MEMBERSHIP), "invalid membership signature");
    }

    /**
     * Proves that the topology advertisement encodes to the pinned bytes, reads its sorted neighbours back, verifies
     * against the membership, and refuses a trailing byte and a truncated signature.
     */
    @Test
    void topologyAdvertisementSlt1KeepsCanonicalBytes() throws Exception {
        assertEquals(TOPOLOGY, hex(topology().encoded()));

        OverlayTopologyAdvertisement decoded = OverlayTopologyAdvertisement.decode(unhex(TOPOLOGY));
        assertEquals(TOPOLOGY, hex(decoded.encoded()));
        assertTrue(TOPOLOGY.startsWith("534c543101"));
        assertEquals(PROJECT, decoded.projectId());
        assertEquals(identity(0x11).nodeId(), decoded.originNodeId());
        assertEquals(REVISION, decoded.membershipRevision());
        assertEquals(9, decoded.sequence());
        assertEquals(EXPIRES, decoded.expiresAt());
        assertEquals(Stream.of(identity(0x22).nodeId(), identity(0x66).nodeId()).sorted().toList(), decoded.adjacentNodeIds());
        decoded.verifyAgainst(membership(), ISSUED.plusSeconds(1));

        assertRejected(OverlayTopologyAdvertisement::decode, withTrailingByte(TOPOLOGY), TRAILING);
        assertRejected(OverlayTopologyAdvertisement::decode, truncated(TOPOLOGY), "invalid topology signature");
    }

    /**
     * Proves that the membership propagation frame encodes to the pinned bytes, carries the pinned snapshot and hop
     * budget, and refuses a trailing byte and a truncated snapshot.
     */
    @Test
    void membershipPropagationFrameSlp2KeepsCanonicalBytes() throws Exception {
        assertEquals(MEMBERSHIP_FRAME, hex(OverlayMembershipPropagationFrame.create(membership(), 4).encoded()));

        OverlayMembershipPropagationFrame decoded = OverlayMembershipPropagationFrame.decode(unhex(MEMBERSHIP_FRAME));
        assertEquals(MEMBERSHIP_FRAME, hex(decoded.encoded()));
        assertTrue(MEMBERSHIP_FRAME.startsWith("534c503201"));
        assertEquals(4, decoded.remainingHops());
        assertEquals(MEMBERSHIP, hex(decoded.membership().encoded()));

        assertRejected(OverlayMembershipPropagationFrame::decode, withTrailingByte(MEMBERSHIP_FRAME), TRAILING);
        assertRejected(OverlayMembershipPropagationFrame::decode, truncated(MEMBERSHIP_FRAME), "invalid membership snapshot length");
    }

    /**
     * Proves that the topology propagation frame encodes to the pinned bytes, carries the pinned advertisement and
     * hop budget, and refuses a trailing byte and a truncated advertisement.
     */
    @Test
    void topologyPropagationFrameSlp1KeepsCanonicalBytes() throws Exception {
        assertEquals(TOPOLOGY_FRAME, hex(OverlayTopologyPropagationFrame.create(topology(), 4).encoded()));

        OverlayTopologyPropagationFrame decoded = OverlayTopologyPropagationFrame.decode(unhex(TOPOLOGY_FRAME));
        assertEquals(TOPOLOGY_FRAME, hex(decoded.encoded()));
        assertTrue(TOPOLOGY_FRAME.startsWith("534c503101"));
        assertEquals(4, decoded.remainingHops());
        assertEquals(TOPOLOGY, hex(decoded.advertisement().encoded()));

        assertRejected(OverlayTopologyPropagationFrame::decode, withTrailingByte(TOPOLOGY_FRAME), TRAILING);
        assertRejected(OverlayTopologyPropagationFrame::decode, truncated(TOPOLOGY_FRAME), "invalid topology advertisement length");
    }

    // endregion
}
