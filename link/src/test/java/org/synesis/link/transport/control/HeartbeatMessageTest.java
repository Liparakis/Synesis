package org.synesis.link.transport.control;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Tests the bounded heartbeat payload codec before transport integration.
 */
final class HeartbeatMessageTest {

    // region Constants

    /**
     * The session.
     */
    private static final UUID SESSION = UUID.fromString("00112233-4455-6677-8899-aabbccddeeff");

    // endregion

    // region Helpers

    /**
     * Hexes the value.
     */
    private static String hex(byte[] value) {
        var result = new StringBuilder(value.length * 2);
        for (byte current : value) {
            result.append(String.format("%02x", current & 255));
        }
        return result.toString();
    }

    // endregion

    // region Tests

    /**
     * Proves that a heartbeat encodes to the pinned bytes and decodes back to an equal message.
     */
    @Test
    void heartbeatRoundTripUsesStableGoldenBytes() {
        HeartbeatMessage message = HeartbeatMessage.heartbeat(SESSION, 7, 6, 0x0102030405060708L);

        assertEquals("0100112233445566778899aabbccddeeff000000000000000700000000000000060102030405060708", hex(message.encoded()));
        assertEquals(message, HeartbeatMessage.decode(message.encoded(), false));
    }

    /**
     * Proves that an acknowledgement encodes to the pinned bytes and decodes back to an equal message.
     */
    @Test
    void acknowledgementRoundTripUsesStableGoldenBytes() {
        HeartbeatMessage message = HeartbeatMessage.acknowledgement(SESSION, 7, 9, 0x0102030405060708L);

        assertEquals("0100112233445566778899aabbccddeeff000000000000000700000000000000090102030405060708", hex(message.encoded()));
        assertEquals(message, HeartbeatMessage.decode(message.encoded(), true));
    }

    /**
     * Proves that a payload of the wrong length, version or session is refused and a well-formed one re-encodes to
     * the same bytes.
     */
    @Test
    void malformedAndWrongSessionPayloadsAreRejected() {
        HeartbeatMessage message = HeartbeatMessage.heartbeat(SESSION, 0, -1, 0);
        byte[] encoded = message.encoded();

        assertThrows(IllegalArgumentException.class, () -> HeartbeatMessage.decode(new byte[encoded.length - 1], false));
        byte[] wrongVersion = encoded.clone();
        wrongVersion[0] = 2;
        assertThrows(IllegalArgumentException.class, () -> HeartbeatMessage.decode(wrongVersion, false));
        byte[] wrongSession = encoded.clone();
        wrongSession[1] = 9;
        assertThrows(IllegalArgumentException.class, () -> HeartbeatMessage.decode(wrongSession, SESSION, false));
        assertArrayEquals(encoded, HeartbeatMessage.decode(encoded, false).encoded());
    }

    // endregion
}
