package org.synesis.link.transport.control;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Package-private bounded SLH1 control frame; never part of the public API.
 *
 * <p>A frame is the magic, the format version, the message type, the message version, a zero flags byte, a four-byte
 * payload length, and the payload.
 */
final class ControlFrame {

    // region Constants

    /**
     * Largest payload.
     */
    static final int MAX_PAYLOAD = 4_096;

    /**
     * Size of the frame header.
     */
    private static final int HEADER_BYTES = 12;

    /**
     * Largest frame.
     */
    static final int MAX_FRAME = HEADER_BYTES + MAX_PAYLOAD;

    /**
     * The format marker, ASCII {@code SLH1}.
     */
    private static final int MAGIC = 0x534C4831;

    /**
     * The only supported format version.
     */
    private static final int VERSION = 1;

    /**
     * The only supported message version.
     */
    private static final int MESSAGE_VERSION = 1;

    /**
     * The only supported flags value.
     */
    private static final int FLAGS = 0;

    // endregion

    // region Fields

    /**
     * The message type.
     */
    final ControlMessageType type;

    /**
     * The payload.
     */
    final byte[] payload;

    // endregion

    // region Constructors

    /**
     * Creates a frame.
     *
     * @param type    the message type
     * @param payload the payload, copied
     */
    private ControlFrame(ControlMessageType type, byte[] payload) {
        this.type = type;
        this.payload = payload.clone();
    }

    // endregion

    // region Codec

    /**
     * Creates a bounded frame.
     *
     * @param type    the message type
     * @param payload the payload
     * @return the frame
     * @throws IllegalArgumentException when the payload is missing or longer than {@value #MAX_PAYLOAD} bytes
     */
    static ControlFrame of(ControlMessageType type, byte[] payload) {
        if (payload == null || payload.length > MAX_PAYLOAD) {
            throw new IllegalArgumentException("control payload exceeds bound");
        }

        return new ControlFrame(type, payload);
    }

    /**
     * Decodes one frame.
     *
     * @param encoded the frame bytes
     * @return the frame
     * @throws IOException when the size, header or length is invalid
     */
    static ControlFrame decode(byte[] encoded) throws IOException {
        if (encoded == null || encoded.length < HEADER_BYTES || encoded.length > MAX_FRAME) {
            throw new IOException("control frame size is invalid");
        }

        var buffer = ByteBuffer.wrap(encoded);
        if (buffer.getInt() != MAGIC || buffer.get() != VERSION) {
            throw new IOException("control frame magic or version is invalid");
        }

        var type = ControlMessageType.fromCode(buffer.get() & 0xFF);
        if ((buffer.get() & 0xFF) != MESSAGE_VERSION || buffer.get() != FLAGS) {
            throw new IOException("control frame message version or flags are invalid");
        }

        var length = buffer.getInt();
        if (length < 0 || length > MAX_PAYLOAD || length != buffer.remaining()) {
            throw new IOException("control frame payload length is invalid");
        }

        return of(type, Arrays.copyOfRange(encoded, HEADER_BYTES, encoded.length));
    }

    /**
     * Encodes this frame.
     *
     * @return the frame bytes
     */
    byte[] encoded() {
        return ByteBuffer.allocate(HEADER_BYTES + payload.length)
                .putInt(MAGIC)
                .put((byte) VERSION)
                .put((byte) type.code)
                .put((byte) MESSAGE_VERSION)
                .put((byte) FLAGS)
                .putInt(payload.length)
                .put(payload)
                .array();
    }

    // endregion
}
