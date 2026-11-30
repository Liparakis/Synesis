package org.synesis.link.protocol;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Objects;

/**
 * Package-private bounded field codecs shared by the protocol records.
 *
 * <p>Each record keeps its own bounds and failure messages and passes them in, so the wire bytes and the rejections of
 * every record stay exactly its own. Validation of values to encode fails with {@link IllegalArgumentException};
 * decoding fails with {@link IOException}.
 */
final class CodecSupport {

    // region Constructors

    /**
     * Not instantiable: the class holds static operations.
     */
    private CodecSupport() {
    }

    // endregion

    // region Validation

    /**
     * Checks that a text is non-blank and fits its bound in UTF-8.
     *
     * @param value   the text
     * @param maximum the largest UTF-8 length
     * @param label   the field name for messages
     * @return the text
     * @throws IllegalArgumentException when it is blank or too long
     */
    static String boundedText(String value, int maximum, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank() || value.getBytes(StandardCharsets.UTF_8).length > maximum) {
            throw new IllegalArgumentException(label + " exceeds supported bound");
        }

        return value;
    }

    /**
     * Checks that a byte field is non-empty and fits its bound.
     *
     * @param value   the bytes
     * @param maximum the largest length
     * @param label   the field name for messages
     * @return a copy of the bytes
     * @throws IllegalArgumentException when it is empty or too long
     */
    static byte[] boundedBytes(byte[] value, int maximum, String label) {
        Objects.requireNonNull(value, label);
        if (value.length == 0 || value.length > maximum) {
            throw new IllegalArgumentException(label + " exceeds supported bound");
        }

        return value.clone();
    }

    /**
     * Checks that a byte field has exactly the expected length.
     *
     * @param value    the bytes
     * @param expected the length
     * @param label    the field name for messages
     * @return a copy of the bytes
     * @throws IllegalArgumentException when the length differs
     */
    static byte[] exactBytes(byte[] value, int expected, String label) {
        var copy = boundedBytes(value, expected, label);
        if (copy.length != expected) {
            throw new IllegalArgumentException(label + " has an invalid size");
        }

        return copy;
    }

    // endregion

    // region Writing

    /**
     * Writes a text as a length-prefixed UTF-8 field.
     *
     * @param output the stream
     * @param value  the already bounded text
     * @throws IOException when the stream fails
     */
    static void writeText(DataOutputStream output, String value) throws IOException {
        writeBytes(output, value.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Writes a two-byte length prefix and the bytes; the caller has already bounded the length.
     *
     * @param output the stream
     * @param value  the bytes
     * @throws IOException when the stream fails
     */
    static void writeBytes(DataOutputStream output, byte[] value) throws IOException {
        output.writeShort(value.length);
        output.write(value);
    }

    /**
     * Returns the unsigned bytes followed by the two-byte-length-prefixed signature.
     *
     * @param unsigned  the signed content
     * @param signature the signature
     * @return the complete record
     */
    static byte[] signed(byte[] unsigned, byte[] signature) {
        return ByteBuffer.allocate(unsigned.length + Short.BYTES + signature.length).put(unsigned).putShort((short) signature.length).put(signature).array();
    }

    // endregion

    // region Reading

    /**
     * Reads a non-empty two-byte-length field no longer than {@code maximum}.
     *
     * @param input   the stream
     * @param maximum the largest length
     * @param message the failure message
     * @return the field
     * @throws IOException when the length is zero, too long, or beyond the remaining input
     */
    static byte[] readBytes(DataInputStream input, int maximum, String message) throws IOException {
        var length = input.readUnsignedShort();
        if (length == 0 || length > maximum || length > input.available()) {
            throw new IOException(message);
        }

        return input.readNBytes(length);
    }

    /**
     * Reads a length-prefixed UTF-8 field.
     *
     * @param input   the stream
     * @param maximum the largest length
     * @param message the failure message
     * @return the text
     * @throws IOException when the field is invalid
     */
    static String readText(DataInputStream input, int maximum, String message) throws IOException {
        return new String(readBytes(input, maximum, message), StandardCharsets.UTF_8);
    }

    /**
     * Reads a length-prefixed field of exactly the expected length.
     *
     * @param input       the stream
     * @param expected    the length
     * @param message     the failure message for an invalid prefix
     * @param sizeMessage the failure message for a shorter field
     * @return the field
     * @throws IOException when the field is invalid
     */
    static byte[] readExactBytes(DataInputStream input, int expected, String message, String sizeMessage) throws IOException {
        var value = readBytes(input, expected, message);
        if (value.length != expected) {
            throw new IOException(sizeMessage);
        }

        return value;
    }

    /**
     * Rejects a decoded record whose canonical re-encoding differs from the input.
     *
     * @param encoded   the input
     * @param canonical the re-encoding
     * @param message   the failure message
     * @throws IOException when they differ
     */
    static void requireCanonical(byte[] encoded, byte[] canonical, String message) throws IOException {
        if (!Arrays.equals(encoded, canonical)) {
            throw new IOException(message);
        }
    }

    // endregion

    // region Hashing

    /**
     * Returns the SHA-256 digest of the values in order.
     *
     * @param values the values
     * @return the digest
     */
    static byte[] sha256(byte[]... values) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (var value : values) {
                digest.update(value);
            }
            return digest.digest();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError("SHA-256 is required by the Java platform", impossible);
        }
    }

    // endregion
}
