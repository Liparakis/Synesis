package org.synesis.link.protocol;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.Objects;
import org.synesis.link.candidate.CandidateDescriptor;

/**
 * Bounded application-stream codec for exchanging complete candidate descriptors after Link authentication.
 *
 * <p>The envelope is not an identity proof. Each embedded descriptor remains independently signed and the caller must
 * compare its node ID with the already authenticated {@code PeerSession} identity before using it.
 *
 * @since 1.0
 */
public final class AuthenticatedDescriptorExchange {

    // region Constants

    /**
     * Maximum encoded exchange payload accepted by the existing application stream.
     */
    static final int MAX_BYTES = 4_096;

    /**
     * Size of the envelope in front of the descriptor: magic, version, kind and length.
     */
    private static final int ENVELOPE_BYTES = 8;

    /**
     * The format marker, ASCII {@code SLX1}.
     */
    private static final int MAGIC = 0x534C5831;

    /**
     * The only supported format version.
     */
    private static final int VERSION = 1;

    /**
     * Kind of a joiner's request.
     */
    private static final int REQUEST = 1;

    /**
     * Kind of a host's response.
     */
    private static final int RESPONSE = 2;

    // endregion

    // region Constructors

    /**
     * Not instantiable: the class holds static operations.
     */
    private AuthenticatedDescriptorExchange() {
    }

    // endregion

    // region Public methods

    /**
     * Encodes a joiner descriptor request.
     *
     * @param descriptor signed local descriptor
     * @return bounded request payload
     */
    public static byte[] request(CandidateDescriptor descriptor) {
        return encode(REQUEST, Objects.requireNonNull(descriptor, "descriptor"));
    }

    /**
     * Encodes a host descriptor response.
     *
     * @param descriptor signed host descriptor
     * @return bounded response payload
     */
    public static byte[] response(CandidateDescriptor descriptor) {
        return encode(RESPONSE, Objects.requireNonNull(descriptor, "descriptor"));
    }

    /**
     * Decodes a request and its signed descriptor.
     *
     * @param encoded request payload
     * @return decoded signed descriptor
     * @throws IOException if the envelope or descriptor is malformed
     */
    public static CandidateDescriptor decodeRequest(byte[] encoded) throws IOException {
        return decode(encoded, REQUEST);
    }

    /**
     * Decodes a response and its signed descriptor.
     *
     * @param encoded response payload
     * @return decoded signed descriptor
     * @throws IOException if the envelope or descriptor is malformed
     */
    public static CandidateDescriptor decodeResponse(byte[] encoded) throws IOException {
        return decode(encoded, RESPONSE);
    }

    /**
     * Reports whether a payload has the descriptor-exchange envelope marker.
     *
     * @param encoded candidate application payload
     * @return true for a descriptor-exchange payload marker
     */
    public static boolean looksLike(byte[] encoded) {
        return encoded != null && encoded.length >= Integer.BYTES && encoded[0] == 'S' && encoded[1] == 'L' && encoded[2] == 'X' && encoded[3] == '1';
    }

    // endregion

    // region Private helpers

    /**
     * Wraps a descriptor in the envelope.
     *
     * @param kind       {@link #REQUEST} or {@link #RESPONSE}
     * @param descriptor the descriptor
     * @return the payload
     * @throws IllegalArgumentException when the descriptor does not fit
     */
    private static byte[] encode(int kind, CandidateDescriptor descriptor) {
        var descriptorBytes = descriptor.encoded();
        if (descriptorBytes.length > MAX_BYTES - ENVELOPE_BYTES) {
            throw new IllegalArgumentException("descriptor exceeds exchange bound");
        }

        try {
            var bytes = new ByteArrayOutputStream(descriptorBytes.length + ENVELOPE_BYTES);
            try (var output = new DataOutputStream(bytes)) {
                output.writeInt(MAGIC);
                output.writeByte(VERSION);
                output.writeByte(kind);
                output.writeShort(descriptorBytes.length);
                output.write(descriptorBytes);
            }
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new AssertionError("byte array output cannot fail", impossible);
        }
    }

    /**
     * Unwraps the descriptor of the expected kind.
     *
     * @param encoded      the payload
     * @param expectedKind {@link #REQUEST} or {@link #RESPONSE}
     * @return the decoded, still unverified descriptor
     * @throws IOException when the envelope or descriptor is malformed
     */
    private static CandidateDescriptor decode(byte[] encoded, int expectedKind) throws IOException {
        Objects.requireNonNull(encoded, "descriptor exchange");
        if (encoded.length < ENVELOPE_BYTES || encoded.length > MAX_BYTES) {
            throw new IOException("descriptor exchange exceeds supported bound");
        }

        try (var input = new DataInputStream(new ByteArrayInputStream(encoded))) {
            if (input.readInt() != MAGIC || input.readUnsignedByte() != VERSION || input.readUnsignedByte() != expectedKind) {
                throw new IOException("unsupported descriptor exchange");
            }

            var length = input.readUnsignedShort();
            if (length == 0 || length > MAX_BYTES - ENVELOPE_BYTES || length > input.available()) {
                throw new IOException("invalid descriptor exchange length");
            }

            var descriptor = input.readNBytes(length);
            if (input.available() != 0) {
                throw new IOException("trailing descriptor exchange bytes");
            }

            return CandidateDescriptor.decode(descriptor);
        } catch (EOFException | IllegalArgumentException exception) {
            throw new IOException("malformed descriptor exchange", exception);
        }
    }

    // endregion
}
