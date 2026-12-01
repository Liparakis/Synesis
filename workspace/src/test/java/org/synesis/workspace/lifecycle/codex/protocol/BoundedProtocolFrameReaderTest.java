package org.synesis.workspace.lifecycle.codex.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.EOFException;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

/**
 * Tests raw-byte frame limits before UTF-8 materialization.
 */
class BoundedProtocolFrameReaderTest {

    // region Constants

    /**
     * Three newline-delimited JSON frames, the middle one ended with CRLF.
     */
    private static final String STREAM = "{\"a\":1}\n{\"b\":2}\r\n{\"c\":3}\n";

    /**
     * The frames STREAM holds, without their line endings.
     */
    private static final java.util.List<String> FRAMES = java.util.List.of("{\"a\":1}", "{\"b\":2}", "{\"c\":3}");

    // endregion

    // region Tests

    /**
     * Proves a frame of exactly the maximum size, ended by CRLF, is read whole.
     */
    @Test
    void acceptsExactBoundAndCrLf() throws Exception {
        byte[] payload = new byte[BoundedProtocolFrameReader.MAX_FRAME_BYTES];
        java.util.Arrays.fill(payload, (byte) 'a');
        String frame = new BoundedProtocolFrameReader(new ByteArrayInputStream(
                concat(payload, "\r\n".getBytes(StandardCharsets.UTF_8)))).readFrame();
        assertEquals(BoundedProtocolFrameReader.MAX_FRAME_BYTES, frame.length());
    }

    /**
     * Proves a frame one byte over the maximum is refused as oversized.
     */
    @Test
    void rejectsOneByteAboveBoundWithoutFullString() {
        byte[] payload = new byte[BoundedProtocolFrameReader.MAX_FRAME_BYTES + 1];
        java.util.Arrays.fill(payload, (byte) 'a');
        assertThrows(BoundedProtocolFrameReader.OversizedFrameException.class,
                () -> new BoundedProtocolFrameReader(new ByteArrayInputStream(
                        concat(payload, new byte[]{'\n'}))).readFrame());
    }

    /**
     * Proves a truncated frame, an invalid UTF-8 byte and an empty line each fail with their own exception.
     */
    @Test
    void distinguishesPartialEofInvalidUtf8AndEmptyFrame() {
        assertThrows(EOFException.class, () -> new BoundedProtocolFrameReader(
                new ByteArrayInputStream("partial".getBytes(StandardCharsets.UTF_8))).readFrame());
        assertThrows(BoundedProtocolFrameReader.InvalidUtf8Exception.class,
                () -> new BoundedProtocolFrameReader(
                        new ByteArrayInputStream(new byte[]{(byte) 0xc3, '\n'})).readFrame());
        assertThrows(BoundedProtocolFrameReader.EmptyFrameException.class,
                () -> new BoundedProtocolFrameReader(
                        new ByteArrayInputStream("\n".getBytes(StandardCharsets.UTF_8))).readFrame());
    }

    /**
     * Proves consecutive frames are returned one at a time in order.
     */
    @Test
    void returnsSeveralFramesOneByOneInOrder() throws Exception {
        assertEquals(FRAMES, readAll(new ByteArrayInputStream(STREAM.getBytes(StandardCharsets.UTF_8))));
    }

    /**
     * Proves a carriage return not followed by a newline stays part of the frame.
     */
    @Test
    void keepsALoneCarriageReturnInsideAFrameAsPayload() throws Exception {
        var reader = new BoundedProtocolFrameReader(new ByteArrayInputStream("a\rb\nc\n".getBytes(StandardCharsets.UTF_8)));

        assertEquals("a\rb", reader.readFrame());
        assertEquals("c", reader.readFrame());
    }

    /**
     * Proves the frames are the same when the stream delivers a single byte per read.
     */
    @Test
    void yieldsTheSameFramesFromAStreamThatReturnsOneByteAtATime() throws Exception {
        java.io.InputStream trickle = new java.io.FilterInputStream(new ByteArrayInputStream(STREAM.getBytes(StandardCharsets.UTF_8))) {
            @Override
            public int read(byte[] buffer, int offset, int length) throws java.io.IOException {
                return super.read(buffer, offset, Math.min(length, 1));
            }
        };

        assertEquals(FRAMES, readAll(trickle));
    }

    // endregion

    // region Helpers

    /**
     * Returns a new array holding the first array followed by the second.
     */
    private static byte[] concat(byte[] first, byte[] second) {
        byte[] result = java.util.Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }

    /**
     * Reads frames from the stream until a clean end of input and returns them in order.
     */
    private static java.util.List<String> readAll(java.io.InputStream stream) throws Exception {
        var reader = new BoundedProtocolFrameReader(stream);
        java.util.List<String> frames = new java.util.ArrayList<>();
        try {
            while (true) {
                frames.add(reader.readFrame());
            }
        } catch (BoundedProtocolFrameReader.CleanEofException end) {
            return frames;
        }
    }

    // endregion
}
