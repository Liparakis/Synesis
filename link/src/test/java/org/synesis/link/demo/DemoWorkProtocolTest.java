package org.synesis.link.demo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Verifies the bounded demo-work protocol contract.
 */
final class DemoWorkProtocolTest {

    /**
     * Proves that a request and a result survive encode and decode with their correlation ID and that encoding is
     * deterministic.
     */
    @Test
    void requestAndResultRoundTripWithCorrelation() {
        var id = UUID.randomUUID();
        var request = new DemoWorkRequest(id, "describe-session");
        var result = new DemoWorkResult(id, DemoWorkStatus.OK, "control-ready");

        assertEquals(request, DemoWorkCodec.decodeRequest(DemoWorkCodec.encodeRequest(request)));
        assertEquals(result, DemoWorkCodec.decodeResult(DemoWorkCodec.encodeResult(result)));
        assertArrayEquals(DemoWorkCodec.encodeRequest(request), DemoWorkCodec.encodeRequest(request));
    }

    /**
     * Proves that an oversized result message, an invalid UTF-8 request and an oversized frame are each refused.
     */
    @Test
    void malformedUtf8AndOversizedPayloadsReject() {
        var id = UUID.randomUUID();
        assertThrows(IllegalArgumentException.class, () -> new DemoWorkResult(id, DemoWorkStatus.OK, "x".repeat(2_000)));
        byte[] malformed = DemoWorkCodec.encodeRequest(new DemoWorkRequest(id, "describe-session"));
        malformed[malformed.length - 1] = (byte) 0xFF;
        assertThrows(IllegalArgumentException.class, () -> DemoWorkCodec.decodeRequest(malformed));
        assertThrows(IllegalArgumentException.class, () -> DemoWorkCodec.decodeRequest(new byte[DemoWorkCodec.MAX_FRAME_BYTES + 1]));
    }
}
