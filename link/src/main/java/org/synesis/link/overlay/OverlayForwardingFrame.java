package org.synesis.link.overlay;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable `SLF1` hop-local wrapper for one opaque logical record.
 *
 * <p>The frame names the project, the final destination, the message and the remaining hop budget; the inner record is
 * an `SLE1` envelope or an `SLK1` key-agreement record that the forwarder never opens.
 */
public final class OverlayForwardingFrame {

    // region Constants

    /**
     * Maximum hop count permitted by the v1 contract.
     */
    static final int MAX_HOPS = 32;

    /**
     * Maximum encoded forwarding frame size.
     */
    public static final int MAX_BYTES = 4_096;

    /**
     * The format marker, ASCII {@code SLF1}.
     */
    private static final int MAGIC = 0x534C4631;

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
     * The final logical destination.
     */
    private final String destinationNodeId;

    /**
     * The logical message or key-agreement session ID.
     */
    private final UUID messageId;

    /**
     * Hops this frame may still take.
     */
    private final int remainingHops;

    /**
     * The opaque inner record.
     */
    private final byte[] innerRecord;

    /**
     * The complete encoding.
     */
    private final byte[] encoded;

    // endregion

    // region Constructors

    /**
     * Creates and bounds a frame.
     *
     * @param projectId         project namespace
     * @param destinationNodeId final destination
     * @param messageId         message ID
     * @param remainingHops     hop budget from 0 through {@value #MAX_HOPS}
     * @param innerRecord       opaque inner record
     * @throws IllegalArgumentException when a field breaks a bound
     */
    private OverlayForwardingFrame(UUID projectId, String destinationNodeId, UUID messageId, int remainingHops, byte[] innerRecord) {
        this.projectId = Objects.requireNonNull(projectId, "project ID");
        OverlayCodecSupport.requireNodeId(destinationNodeId);
        this.destinationNodeId = destinationNodeId;
        this.messageId = Objects.requireNonNull(messageId, "message ID");
        if (remainingHops < 0 || remainingHops > MAX_HOPS) {
            throw new IllegalArgumentException("remaining hops outside supported bound");
        }

        this.remainingHops = remainingHops;
        Objects.requireNonNull(innerRecord, "inner record");
        if (innerRecord.length == 0 || innerRecord.length > OverlayEnvelope.MAX_BYTES) {
            throw new IllegalArgumentException("inner record exceeds supported bound");
        }

        OverlayCodecSupport.requireLogicalRecord(innerRecord);
        this.innerRecord = innerRecord.clone();
        this.encoded = encodeComplete();
        if (encoded.length > MAX_BYTES) {
            throw new IllegalArgumentException("forwarding frame exceeds supported bound");
        }
    }

    // endregion

    // region Factories

    /**
     * Creates one bounded hop-local forwarding frame.
     *
     * @param projectId         project namespace
     * @param destinationNodeId final logical destination
     * @param messageId         logical message or key-agreement session ID
     * @param remainingHops     positive hop budget
     * @param innerRecord       opaque `SLE1` or `SLK1` bytes
     * @return forwarding frame
     * @throws IllegalArgumentException when a field breaks a bound or the hop budget is not positive
     */
    public static OverlayForwardingFrame create(UUID projectId, String destinationNodeId, UUID messageId, int remainingHops, byte[] innerRecord) {
        if (remainingHops <= 0) {
            throw new IllegalArgumentException("new forwarding frame requires a positive hop budget");
        }

        return new OverlayForwardingFrame(projectId, destinationNodeId, messageId, remainingHops, innerRecord);
    }

    /**
     * Decodes one bounded forwarding frame.
     *
     * @param bytes encoded frame
     * @return decoded frame
     * @throws IOException if framing or bounds are invalid
     */
    public static OverlayForwardingFrame decode(byte[] bytes) throws IOException {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw new IOException("forwarding frame exceeds supported bound");
        }

        try (var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (input.readInt() != MAGIC || input.readUnsignedByte() != VERSION) {
                throw new IOException("unsupported forwarding frame");
            }

            var project = OverlayCodecSupport.readUuid(input);
            var destination = OverlayCodecSupport.nodeId(input.readNBytes(OverlayCodecSupport.NODE_ID_BYTES));
            var message = OverlayCodecSupport.readUuid(input);
            var hops = input.readUnsignedByte();
            var length = input.readUnsignedShort();
            if (length == 0 || length > OverlayEnvelope.MAX_BYTES || length > input.available()) {
                throw new IOException("invalid forwarding inner record length");
            }

            var inner = input.readNBytes(length);
            OverlayCodecSupport.requireNoTrailing(input);
            var result = new OverlayForwardingFrame(project, destination, message, hops, inner);
            OverlayCodecSupport.requireCanonical(result.encoded, bytes, "non-canonical forwarding frame");
            return result;
        } catch (EOFException | IllegalArgumentException failure) {
            throw new IOException("malformed forwarding frame", failure);
        }
    }

    // endregion

    // region Public methods

    /**
     * Returns a copy with one hop consumed.
     *
     * @return decremented frame
     * @throws IllegalStateException if the hop budget is exhausted
     */
    public OverlayForwardingFrame forwardOneHop() {
        if (remainingHops <= 0) {
            throw new IllegalStateException("forwarding hop budget exhausted");
        }

        return new OverlayForwardingFrame(projectId, destinationNodeId, messageId, remainingHops - 1, innerRecord);
    }

    /**
     * Returns the project ID.
     *
     * @return project namespace
     */
    public UUID projectId() {
        return projectId;
    }

    /**
     * Returns the final destination node ID.
     *
     * @return destination node ID
     */
    public String destinationNodeId() {
        return destinationNodeId;
    }

    /**
     * Returns the logical message or key-agreement session ID.
     *
     * @return message ID
     */
    public UUID messageId() {
        return messageId;
    }

    /**
     * Returns the remaining hop budget.
     *
     * @return remaining hops
     */
    public int remainingHops() {
        return remainingHops;
    }

    /**
     * Returns a defensive copy of the opaque inner record.
     *
     * @return inner record bytes
     */
    public byte[] innerRecord() {
        return innerRecord.clone();
    }

    /**
     * Returns the complete encoded frame.
     *
     * @return encoded bytes
     */
    public byte[] encoded() {
        return encoded.clone();
    }

    // endregion

    // region Private helpers

    /**
     * Encodes every field.
     *
     * @return the encoding
     */
    private byte[] encodeComplete() {
        return OverlayCodecSupport.encode(output -> {
            output.writeInt(MAGIC);
            output.writeByte(VERSION);
            OverlayCodecSupport.writeUuid(output, projectId);
            output.write(OverlayCodecSupport.nodeIdBytes(destinationNodeId));
            OverlayCodecSupport.writeUuid(output, messageId);
            output.writeByte(remainingHops);
            output.writeShort(innerRecord.length);
            output.write(innerRecord);
        });
    }

    // endregion
}
