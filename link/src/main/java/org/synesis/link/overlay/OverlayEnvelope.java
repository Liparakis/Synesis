package org.synesis.link.overlay;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable `SLE1` end-to-end ciphertext envelope.
 *
 * <p>The envelope contains no route decision. Its origin and destination are authenticated data for the AEAD operation
 * and remain unchanged across physical hops: everything before the ciphertext is the associated data.
 */
public final class OverlayEnvelope {

    // region Constants

    /**
     * Maximum encoded envelope size accepted by the v1 Link stream bound.
     */
    static final int MAX_BYTES = 4_096;

    /**
     * Maximum plaintext size before the AEAD tag and envelope framing.
     */
    static final int MAX_PLAINTEXT_BYTES = OverlayCodecSupport.MAX_PLAINTEXT_BYTES;

    /**
     * Maximum ciphertext size including the AEAD tag.
     */
    static final int MAX_CIPHERTEXT_BYTES = OverlayCodecSupport.MAX_CIPHERTEXT_BYTES;

    /**
     * The format marker, ASCII {@code SLE1}.
     */
    private static final int MAGIC = 0x534C4531;

    /**
     * The only supported format version.
     */
    private static final int VERSION = 1;

    // endregion

    // region Fields

    /**
     * The project namespace.
     */
    private final UUID projectId;

    /**
     * The logical message ID.
     */
    private final UUID messageId;

    /**
     * The origin node.
     */
    private final String originNodeId;

    /**
     * The destination node.
     */
    private final String destinationNodeId;

    /**
     * The end-to-end session.
     */
    private final UUID sessionId;

    /**
     * The end-to-end sequence number.
     */
    private final long sequence;

    /**
     * The ciphertext and AEAD tag.
     */
    private final byte[] ciphertext;

    /**
     * The complete encoding.
     */
    private final byte[] encoded;

    // endregion

    // region Constructors

    /**
     * Creates and bounds an envelope.
     *
     * @param projectId         project namespace
     * @param messageId         message ID
     * @param originNodeId      origin node
     * @param destinationNodeId destination node
     * @param sessionId         end-to-end session
     * @param sequence          non-negative sequence
     * @param ciphertext        ciphertext and tag
     * @throws IllegalArgumentException when a field breaks a bound
     */
    private OverlayEnvelope(UUID projectId, UUID messageId, String originNodeId, String destinationNodeId, UUID sessionId, long sequence, byte[] ciphertext) {
        this.projectId = Objects.requireNonNull(projectId, "project ID");
        this.messageId = Objects.requireNonNull(messageId, "message ID");
        OverlayCodecSupport.requireNodeId(originNodeId);
        OverlayCodecSupport.requireNodeId(destinationNodeId);
        this.originNodeId = originNodeId;
        this.destinationNodeId = destinationNodeId;
        this.sessionId = Objects.requireNonNull(sessionId, "session ID");
        if (sequence < 0) {
            throw new IllegalArgumentException("sequence must not be negative");
        }

        this.sequence = sequence;
        Objects.requireNonNull(ciphertext, "ciphertext");
        if (ciphertext.length < OverlayCodecSupport.AEAD_TAG_BYTES || ciphertext.length > MAX_CIPHERTEXT_BYTES) {
            throw new IllegalArgumentException("ciphertext exceeds supported bound");
        }

        this.ciphertext = ciphertext.clone();
        this.encoded = OverlayCodecSupport.concat(associatedData(), this.ciphertext);
        if (encoded.length > MAX_BYTES) {
            throw new IllegalArgumentException("envelope exceeds supported bound");
        }
    }

    // endregion

    // region Factories

    /**
     * Decodes a bounded immutable E2E envelope.
     *
     * @param bytes encoded envelope
     * @return decoded envelope
     * @throws IOException if framing or bounds are invalid
     */
    public static OverlayEnvelope decode(byte[] bytes) throws IOException {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw new IOException("envelope exceeds supported bound");
        }

        try (var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (input.readInt() != MAGIC || input.readUnsignedByte() != VERSION) {
                throw new IOException("unsupported overlay envelope");
            }

            var project = OverlayCodecSupport.readUuid(input);
            var message = OverlayCodecSupport.readUuid(input);
            var origin = OverlayCodecSupport.nodeId(input.readNBytes(OverlayCodecSupport.NODE_ID_BYTES));
            var destination = OverlayCodecSupport.nodeId(input.readNBytes(OverlayCodecSupport.NODE_ID_BYTES));
            var session = OverlayCodecSupport.readUuid(input);
            var sequence = input.readLong();
            var length = input.readUnsignedShort();
            if (length < OverlayCodecSupport.AEAD_TAG_BYTES || length > MAX_CIPHERTEXT_BYTES || length > input.available()) {
                throw new IOException("invalid envelope ciphertext length");
            }

            var ciphertext = input.readNBytes(length);
            OverlayCodecSupport.requireNoTrailing(input);
            var result = new OverlayEnvelope(project, message, origin, destination, session, sequence, ciphertext);
            OverlayCodecSupport.requireCanonical(result.encoded, bytes, "non-canonical overlay envelope");
            return result;
        } catch (EOFException | IllegalArgumentException failure) {
            throw new IOException("malformed overlay envelope", failure);
        }
    }

    /**
     * Wraps a ciphertext sealed over {@link #associatedData(UUID, UUID, String, String, UUID, long, int)}.
     *
     * @param projectId         project namespace
     * @param messageId         message ID
     * @param originNodeId      origin node
     * @param destinationNodeId destination node
     * @param sessionId         end-to-end session
     * @param sequence          sequence
     * @param ciphertext        ciphertext and tag
     * @return the envelope
     */
    static OverlayEnvelope sealed(UUID projectId, UUID messageId, String originNodeId, String destinationNodeId, UUID sessionId, long sequence, byte[] ciphertext) {
        return new OverlayEnvelope(projectId, messageId, originNodeId, destinationNodeId, sessionId, sequence, ciphertext);
    }

    /**
     * Returns the associated data of an envelope with these fields: its encoding up to the ciphertext.
     *
     * @param projectId         project namespace
     * @param messageId         message ID
     * @param originNodeId      origin node
     * @param destinationNodeId destination node
     * @param sessionId         end-to-end session
     * @param sequence          sequence
     * @param ciphertextLength  length of the ciphertext with its tag
     * @return the associated data
     * @throws IllegalArgumentException when a field breaks a bound
     */
    static byte[] associatedData(UUID projectId, UUID messageId, String originNodeId, String destinationNodeId, UUID sessionId, long sequence, int ciphertextLength) {
        Objects.requireNonNull(projectId, "project ID");
        Objects.requireNonNull(messageId, "message ID");
        OverlayCodecSupport.requireNodeId(originNodeId);
        OverlayCodecSupport.requireNodeId(destinationNodeId);
        Objects.requireNonNull(sessionId, "session ID");
        if (sequence < 0 || ciphertextLength < OverlayCodecSupport.AEAD_TAG_BYTES || ciphertextLength > MAX_CIPHERTEXT_BYTES) {
            throw new IllegalArgumentException("invalid envelope associated-data field");
        }

        return OverlayCodecSupport.encode(output -> {
            output.writeInt(MAGIC);
            output.writeByte(VERSION);
            OverlayCodecSupport.writeUuid(output, projectId);
            OverlayCodecSupport.writeUuid(output, messageId);
            output.write(OverlayCodecSupport.nodeIdBytes(originNodeId));
            output.write(OverlayCodecSupport.nodeIdBytes(destinationNodeId));
            OverlayCodecSupport.writeUuid(output, sessionId);
            output.writeLong(sequence);
            output.writeShort(ciphertextLength);
        });
    }

    // endregion

    // region Public methods

    /**
     * Returns the project ID.
     *
     * @return project namespace
     */
    public UUID projectId() {
        return projectId;
    }

    /**
     * Returns the logical message ID.
     *
     * @return message ID
     */
    public UUID messageId() {
        return messageId;
    }

    /**
     * Returns the authenticated origin node ID.
     *
     * @return origin node ID
     */
    public String originNodeId() {
        return originNodeId;
    }

    /**
     * Returns the authenticated destination node ID.
     *
     * @return destination node ID
     */
    public String destinationNodeId() {
        return destinationNodeId;
    }

    /**
     * Returns the E2E session ID.
     *
     * @return session ID
     */
    public UUID sessionId() {
        return sessionId;
    }

    /**
     * Returns a defensive copy of the ciphertext and AEAD tag.
     *
     * @return ciphertext bytes
     */
    public byte[] ciphertext() {
        return ciphertext.clone();
    }

    /**
     * Returns the complete encoded envelope.
     *
     * @return encoded bytes
     */
    public byte[] encoded() {
        return encoded.clone();
    }

    // endregion

    // region Package-private

    /**
     * Returns the E2E sequence number.
     *
     * @return sequence number
     */
    long sequence() {
        return sequence;
    }

    /**
     * Returns the canonical bytes authenticated as AEAD associated data.
     *
     * @return associated-data bytes
     */
    byte[] associatedData() {
        return associatedData(projectId, messageId, originNodeId, destinationNodeId, sessionId, sequence, ciphertext.length);
    }

    // endregion
}
