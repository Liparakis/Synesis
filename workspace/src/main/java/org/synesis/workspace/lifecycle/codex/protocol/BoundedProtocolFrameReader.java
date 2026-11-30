package org.synesis.workspace.lifecycle.codex.protocol;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * Incremental bounded newline-delimited reader for Codex App Server stdout.
 *
 * <p>Raw bytes are bounded before UTF-8 decoding and before a Java String is materialized: a frame longer than
 * {@link #MAX_FRAME_BYTES} fails as soon as its next byte arrives, so a peer that never sends a newline cannot grow the
 * buffer past the bound. A frame ends at LF or CRLF; a lone CR is payload. The reader is thread-confined to its caller
 * and is the only reader of its stream, so it reads ahead in blocks.
 *
 * @since 1.0
 */
final class BoundedProtocolFrameReader {

    // region Constants

    /**
     * Maximum raw payload bytes before the newline terminator.
     */
    public static final int MAX_FRAME_BYTES = 8 * 1024 * 1024;

    /**
     * Maximum diagnostic prefix retained for an oversized frame.
     */
    static final int MAX_DIAGNOSTIC_PREFIX_BYTES = 64 * 1024;

    /**
     * Initial capacity of a frame's payload buffer.
     */
    private static final int INITIAL_FRAME_CAPACITY = 4096;

    /**
     * Size of each block read from the stream.
     */
    private static final int READ_BLOCK_BYTES = 8192;

    // region Fields

    /**
     * App Server stdout.
     */
    private final InputStream input;

    /**
     * Bytes read from the stream and not yet consumed; one byte at a time from the stream cost a synchronized call per
     * byte of every frame.
     */
    private final byte[] block = new byte[READ_BLOCK_BYTES];

    /**
     * Index of the next unconsumed byte in {@link #block}.
     */
    private int position;

    /**
     * Number of valid bytes in {@link #block}.
     */
    private int limit;

    // region Constructors

    /**
     * Creates a frame reader.
     *
     * @param input App Server stdout stream
     */
    BoundedProtocolFrameReader(InputStream input) {
        this.input = Objects.requireNonNull(input, "input");
    }

    // region Public methods

    /**
     * Reads one complete frame.
     *
     * @return decoded UTF-8 JSON payload without LF or CRLF terminator
     * @throws EOFException            when EOF occurs after a non-empty unterminated frame
     * @throws CleanEofException       when EOF occurs at a frame boundary
     * @throws EmptyFrameException     when an empty line is encountered
     * @throws OversizedFrameException when raw bytes exceed the configured bound
     * @throws InvalidUtf8Exception    when the bounded payload is not valid UTF-8
     * @throws IOException             when the stream cannot be read
     */
    public String readFrame() throws IOException {
        var payload = new ByteArrayOutputStream(INITIAL_FRAME_CAPACITY);
        var pendingCarriageReturn = false;
        while (true) {
            var value = nextByte();
            if (value < 0) {
                if (pendingCarriageReturn) {
                    append(payload, '\r');
                }

                if (payload.size() == 0) {
                    throw new CleanEofException();
                }

                throw new EOFException("unterminated App Server frame");
            }

            if (value == '\n') {
                return finish(payload);
            }

            if (pendingCarriageReturn) {
                append(payload, '\r');
            }

            pendingCarriageReturn = value == '\r';
            if (!pendingCarriageReturn) {
                append(payload, value);
            }
        }
    }

    // region Frame helpers

    /**
     * Returns the next byte, refilling the block from the stream when it is used up.
     *
     * @return the byte as 0-255, or -1 at end of stream
     * @throws IOException if the stream cannot be read
     */
    private int nextByte() throws IOException {
        while (position == limit) {
            var read = input.read(block, 0, block.length);
            if (read < 0) {
                return -1;
            }

            position = 0;
            limit = read;
        }

        return block[position++] & 0xff;
    }

    /**
     * Adds one payload byte, failing once the frame would pass the bound.
     *
     * @param payload frame so far
     * @param value   byte to add
     * @throws OversizedFrameException when the frame already holds {@link #MAX_FRAME_BYTES}
     */
    private static void append(ByteArrayOutputStream payload, int value) throws OversizedFrameException {
        if (payload.size() >= MAX_FRAME_BYTES) {
            // The payload itself holds the prefix, so no second per-frame buffer is kept for this rare failure
            throw new OversizedFrameException(Arrays.copyOf(payload.toByteArray(), MAX_DIAGNOSTIC_PREFIX_BYTES), payload.size() + 1);
        }

        payload.write(value);
    }

    /**
     * Decodes a terminated frame.
     *
     * @param payload frame bytes
     * @return decoded text
     * @throws EmptyFrameException  for an empty line
     * @throws InvalidUtf8Exception for bytes that are not UTF-8
     */
    private static String finish(ByteArrayOutputStream payload) throws EmptyFrameException, InvalidUtf8Exception {
        if (payload.size() == 0) {
            throw new EmptyFrameException();
        }

        try {
            var decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
            return decoder.decode(ByteBuffer.wrap(payload.toByteArray())).toString();
        } catch (CharacterCodingException failure) {
            throw new InvalidUtf8Exception(failure);
        }
    }

    // region Nested types

    /**
     * Clean EOF at a frame boundary.
     */
    public static final class CleanEofException extends EOFException {

        /**
         * Serialization version.
         */
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        /**
         * Creates the clean frame-boundary EOF diagnostic.
         */
        public CleanEofException() {
            super("clean App Server EOF");
        }
    }

    /**
     * Empty line encountered where a JSON frame was required.
     */
    public static final class EmptyFrameException extends IOException {

        /**
         * Serialization version.
         */
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        /**
         * Creates the stable empty-frame diagnostic.
         */
        public EmptyFrameException() {
            super("empty App Server frame");
        }
    }

    /**
     * Invalid UTF-8 encountered after bounded framing.
     */
    public static final class InvalidUtf8Exception extends IOException {

        /**
         * Serialization version.
         */
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        /**
         * Creates an invalid UTF-8 diagnostic.
         *
         * @param cause decoder failure
         */
        public InvalidUtf8Exception(Throwable cause) {
            super("invalid UTF-8 App Server frame", cause);
        }
    }

    /**
     * Oversized raw frame with bounded diagnostic prefix.
     */
    public static final class OversizedFrameException extends IOException {

        /**
         * Serialization version.
         */
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        /**
         * Bounded raw diagnostic prefix.
         */
        private final byte[] prefix;

        /**
         * Number of raw bytes observed before overflow.
         */
        private final int observedBytes;

        /**
         * Creates an oversized-frame failure.
         *
         * @param prefix        bounded raw prefix
         * @param observedBytes number of raw bytes observed before failure
         */
        public OversizedFrameException(byte[] prefix, int observedBytes) {
            super("codex_protocol_oversized");
            this.prefix = prefix.clone();
            this.observedBytes = observedBytes;
        }

        /**
         * Returns the bounded raw diagnostic prefix.
         *
         * @return prefix bytes
         */
        public byte[] prefix() {
            return prefix.clone();
        }

        /**
         * Returns raw bytes observed before overflow.
         *
         * @return observed byte count
         */
        public int observedBytes() {
            return observedBytes;
        }
    }
}
