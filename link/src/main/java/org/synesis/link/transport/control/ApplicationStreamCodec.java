package org.synesis.link.transport.control;

import java.util.Arrays;
import java.util.Objects;

/**
 * Internal bounded codec for one opaque Link application-stream payload: the magic {@code SLA1}, a version byte, and
 * the payload.
 */
public final class ApplicationStreamCodec {

    // region Constants

    /**
     * Maximum opaque application payload accepted by the frame codec: 512 KiB. It is independent of the 4 KiB
     * control-frame bound. The project log replication protocol sends one entry of up to 64 KiB and answers a pull with
     * a page of about 256 KiB plus one entry, so a payload this size carries either with room to spare, and still fits
     * inside the initial QUIC connection window of 1 MiB.
     */
    public static final int MAX_PAYLOAD_BYTES = 512 * 1024;

    /**
     * The frame marker.
     */
    private static final byte[] MAGIC = {'S', 'L', 'A', '1'};

    /**
     * Size of the header: magic and version.
     */
    private static final int HEADER_BYTES = MAGIC.length + 1;

    /**
     * Maximum total encoded frame size, including magic and version bytes.
     */
    public static final int MAX_FRAME_BYTES = HEADER_BYTES + MAX_PAYLOAD_BYTES;

    /**
     * The only supported version.
     */
    private static final int VERSION = 1;

    // endregion

    // region Constructors

    /**
     * Not instantiable: the class holds static operations.
     */
    private ApplicationStreamCodec() {
    }

    // endregion

    // region Codec

    /**
     * Decodes one bounded Link application-stream frame.
     *
     * @param frame framed bytes
     * @return decoded payload bytes
     * @throws IllegalArgumentException when the frame is malformed or oversized
     */
    public static byte[] decode(byte[] frame) {
        Objects.requireNonNull(frame, "frame");
        if (frame.length < HEADER_BYTES || frame.length > MAX_FRAME_BYTES || !looksLike(frame) || (frame[MAGIC.length] & 0xFF) != VERSION) {
            throw new IllegalArgumentException("malformed application stream frame");
        }

        return Arrays.copyOfRange(frame, HEADER_BYTES, frame.length);
    }

    /**
     * Returns whether the supplied bytes begin with the application-stream magic prefix.
     *
     * @param frame candidate frame bytes
     * @return true when the bytes match the codec prefix
     */
    public static boolean looksLike(byte[] frame) {
        return frame != null && frame.length >= MAGIC.length && Arrays.equals(frame, 0, MAGIC.length, MAGIC, 0, MAGIC.length);
    }

    /**
     * Encodes one opaque application payload into the bounded Link stream frame.
     *
     * @param payload application payload bytes
     * @return framed bytes
     * @throws IllegalArgumentException when the payload is longer than {@link #MAX_PAYLOAD_BYTES}
     */
    static byte[] encode(byte[] payload) {
        Objects.requireNonNull(payload, "payload");
        if (payload.length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("application payload exceeds supported bound");
        }

        var frame = Arrays.copyOf(MAGIC, HEADER_BYTES + payload.length);
        frame[MAGIC.length] = VERSION;
        System.arraycopy(payload, 0, frame, HEADER_BYTES, payload.length);
        return frame;
    }

    // endregion
}
