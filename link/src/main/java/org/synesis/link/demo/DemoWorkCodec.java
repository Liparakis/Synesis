package org.synesis.link.demo;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Bounded codec for the demo application stream; it does not authenticate peers.
 *
 * <p>A frame is magic, version, kind, request ID, a status byte for results only, and a length-prefixed strict UTF-8
 * text. Every decoding failure is reported as {@link IllegalArgumentException}.
 */
public final class DemoWorkCodec {

    // region Constants

    /**
     * Maximum unprefixed application frame size.
     */
    public static final int MAX_FRAME_BYTES = 4_096;

    /**
     * The format marker, ASCII {@code SDW1}.
     */
    private static final int MAGIC = 0x53445731;

    /**
     * The only supported format version.
     */
    private static final int VERSION = 1;

    /**
     * Frame kind of a request.
     */
    private static final int REQUEST = 1;

    /**
     * Frame kind of a result.
     */
    private static final int RESULT = 2;

    // endregion

    // region Constructors

    /**
     * Not instantiable: the class holds static operations.
     */
    private DemoWorkCodec() {
    }

    // endregion

    // region Public methods

    /**
     * Encodes one bounded request deterministically.
     *
     * @param request request to encode
     * @return complete unprefixed frame
     */
    public static byte[] encodeRequest(DemoWorkRequest request) {
        return encode(REQUEST, request.requestId(), request.operation(), null);
    }

    /**
     * Encodes one bounded result deterministically.
     *
     * @param result result to encode
     * @return complete unprefixed frame
     */
    public static byte[] encodeResult(DemoWorkResult result) {
        return encode(RESULT, result.requestId(), result.message(), result.status());
    }

    /**
     * Decodes and validates one request frame.
     *
     * @param encoded complete unprefixed frame
     * @return decoded request
     * @throws IllegalArgumentException when the frame is malformed
     */
    public static DemoWorkRequest decodeRequest(byte[] encoded) {
        var parsed = decode(encoded, REQUEST);
        return new DemoWorkRequest(parsed.id, parsed.text);
    }

    /**
     * Decodes and validates one result frame.
     *
     * @param encoded complete unprefixed frame
     * @return decoded result
     * @throws IllegalArgumentException when the frame is malformed
     */
    public static DemoWorkResult decodeResult(byte[] encoded) {
        var parsed = decode(encoded, RESULT);
        return new DemoWorkResult(parsed.id, parsed.status, parsed.text);
    }

    // endregion

    // region Private helpers

    /**
     * Encodes one frame.
     *
     * @param kind   {@link #REQUEST} or {@link #RESULT}
     * @param id     request ID
     * @param text   operation or message
     * @param status result status, or {@code null} for a request
     * @return the frame
     * @throws IllegalArgumentException when the frame exceeds {@link #MAX_FRAME_BYTES}
     */
    private static byte[] encode(int kind, UUID id, String text, DemoWorkStatus status) {
        var bytes = text.getBytes(StandardCharsets.UTF_8);
        try {
            var output = new ByteArrayOutputStream();
            try (var data = new DataOutputStream(output)) {
                data.writeInt(MAGIC);
                data.writeByte(VERSION);
                data.writeByte(kind);
                data.writeLong(id.getMostSignificantBits());
                data.writeLong(id.getLeastSignificantBits());
                if (status != null) {
                    data.writeByte(status.ordinal());
                }
                data.writeShort(bytes.length);
                data.write(bytes);
            }
            if (output.size() > MAX_FRAME_BYTES) {
                throw new IllegalArgumentException("demo frame is oversized");
            }

            return output.toByteArray();
        } catch (IOException impossible) {
            throw new AssertionError("byte array output cannot fail", impossible);
        }
    }

    /**
     * Decodes one frame of the expected kind.
     *
     * @param encoded      the frame
     * @param expectedKind {@link #REQUEST} or {@link #RESULT}
     * @return the fields
     * @throws IllegalArgumentException when the frame is malformed
     */
    private static Parsed decode(byte[] encoded, int expectedKind) {
        if (encoded == null || encoded.length == 0 || encoded.length > MAX_FRAME_BYTES) {
            throw new IllegalArgumentException("invalid demo frame bound");
        }

        try (var input = new DataInputStream(new ByteArrayInputStream(encoded))) {
            if (input.readInt() != MAGIC || input.readUnsignedByte() != VERSION || input.readUnsignedByte() != expectedKind) {
                throw new IllegalArgumentException("invalid demo frame header");
            }

            var id = new UUID(input.readLong(), input.readLong());
            var status = expectedKind == RESULT ? readStatus(input) : null;
            var length = input.readUnsignedShort();
            if (length > input.available()) {
                throw new IllegalArgumentException("truncated demo frame");
            }

            var text = input.readNBytes(length);
            if (input.available() != 0) {
                throw new IllegalArgumentException("trailing demo frame bytes");
            }

            return new Parsed(id, decodeUtf8(text), status);
        } catch (IllegalArgumentException invalid) {
            throw invalid;
        } catch (IOException | RuntimeException exception) {
            throw new IllegalArgumentException("malformed demo frame", exception);
        }
    }

    /**
     * Reads a status byte.
     *
     * @param input the stream
     * @return the status
     * @throws IOException when the stream ends
     */
    private static DemoWorkStatus readStatus(DataInputStream input) throws IOException {
        var ordinal = input.readUnsignedByte();
        var statuses = DemoWorkStatus.values();
        if (ordinal >= statuses.length) {
            throw new IllegalArgumentException("unknown demo status");
        }

        return statuses[ordinal];
    }

    /**
     * Decodes strict UTF-8, refusing malformed input instead of replacing it.
     *
     * @param bytes the text bytes
     * @return the text
     */
    private static String decodeUtf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException exception) {
            throw new IllegalArgumentException("invalid UTF-8", exception);
        }
    }

    // endregion

    /**
     * Holds the validated fields decoded from one demo-work frame.
     *
     * @param id     request ID
     * @param text   operation or message
     * @param status result status, or {@code null} for a request
     */
    private record Parsed(UUID id, String text, DemoWorkStatus status) {
    }
}
