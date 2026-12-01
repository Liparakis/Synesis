package org.synesis.link.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Pins the demo work request and result frames.
 */
final class DemoWorkWireCompatibilityTest {

    // region Constants

    /**
     * The request id.
     */
    private static final UUID REQUEST_ID = UUID.fromString("00112233-4455-6677-8899-aabbccddeeff");

    /**
     * The id bytes.
     */
    private static final String ID_BYTES = "00112233445566778899aabbccddeeff";

    /**
     * The request.
     */
    private static final String REQUEST = "53445731" + "01" + "01" + ID_BYTES + "0010" + "64657363726962652d73657373696f6e";

    /**
     * The result ok.
     */
    private static final String RESULT_OK = "53445731" + "01" + "02" + ID_BYTES + "00" + "0002" + "6f6b";

    /**
     * The result unsupported.
     */
    private static final String RESULT_UNSUPPORTED = "53445731" + "01" + "02" + ID_BYTES + "02" + "0002" + "6e6f";

    // endregion

    // region Helpers

    /**
     * Unhexes the value.
     */
    private static byte[] unhex(String value) {
        return HexFormat.of().parseHex(value);
    }

    // endregion

    // region Tests

    /**
     * Proves that a request encodes to the pinned bytes: magic, version, kind, ID and the length-prefixed operation.
     */
    @Test
    void requestIsSdw1MagicVersionKindIdAndLengthPrefixedOperation() {
        var request = new DemoWorkRequest(REQUEST_ID, DemoWorkRequest.DESCRIBE_SESSION);

        assertEquals(REQUEST, HexFormat.of().formatHex(DemoWorkCodec.encodeRequest(request)));
        assertEquals(request, DemoWorkCodec.decodeRequest(unhex(REQUEST)));
    }

    /**
     * Proves that a result encodes to the pinned bytes, with the status ordinal between the ID and the message, for
     * both an OK and an unsupported result.
     */
    @Test
    void resultCarriesTheStatusOrdinalBetweenIdAndMessage() {
        assertEquals(RESULT_OK, HexFormat.of().formatHex(DemoWorkCodec.encodeResult(new DemoWorkResult(REQUEST_ID, DemoWorkStatus.OK, "ok"))));
        assertEquals(new DemoWorkResult(REQUEST_ID, DemoWorkStatus.OK, "ok"), DemoWorkCodec.decodeResult(unhex(RESULT_OK)));
        assertEquals(RESULT_UNSUPPORTED, HexFormat.of().formatHex(DemoWorkCodec.encodeResult(new DemoWorkResult(REQUEST_ID, DemoWorkStatus.UNSUPPORTED_OPERATION, "no"))));
        assertEquals(DemoWorkStatus.UNSUPPORTED_OPERATION, DemoWorkCodec.decodeResult(unhex(RESULT_UNSUPPORTED)).status());
    }

    /**
     * Proves that a request or result with a byte added or removed, or of the other kind, is refused.
     */
    @Test
    void decodersRejectTrailingTruncatedAndWrongKindFrames() {
        byte[] request = unhex(REQUEST);
        byte[] result = unhex(RESULT_OK);

        assertThrows(IllegalArgumentException.class, () -> DemoWorkCodec.decodeRequest(Arrays.copyOf(request, request.length + 1)));
        assertThrows(IllegalArgumentException.class, () -> DemoWorkCodec.decodeRequest(Arrays.copyOf(request, request.length - 1)));
        assertThrows(IllegalArgumentException.class, () -> DemoWorkCodec.decodeResult(Arrays.copyOf(result, result.length + 1)));
        assertThrows(IllegalArgumentException.class, () -> DemoWorkCodec.decodeResult(Arrays.copyOf(result, result.length - 1)));
        assertThrows(IllegalArgumentException.class, () -> DemoWorkCodec.decodeRequest(result));
        assertThrows(IllegalArgumentException.class, () -> DemoWorkCodec.decodeResult(request));
    }

    // endregion
}
