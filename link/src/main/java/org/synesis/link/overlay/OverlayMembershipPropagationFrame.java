package org.synesis.link.overlay;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * Bounded hop-local wrapper for forwarding one signed {@code SLM1} membership snapshot through authenticated direct
 * peers.
 *
 * <p>The snapshot remains byte-for-byte unchanged. Only the propagation budget is consumed at each hop. The wrapper is
 * limited to the existing Link application-frame bound so it cannot create a larger transport message. The project,
 * authority and revision in the header must match the snapshot's own.
 */
public final class OverlayMembershipPropagationFrame {

    // region Constants

    /**
     * Maximum number of direct peers through which a snapshot travels.
     */
    static final int MAX_HOPS = 8;

    /**
     * Maximum encoded propagation frame size.
     */
    static final int MAX_BYTES = OverlayForwardingFrame.MAX_BYTES;

    /**
     * The format marker, ASCII {@code SLP2}.
     */
    private static final int MAGIC = 0x534C5032;

    /**
     * The only supported format version.
     */
    private static final int VERSION = 1;

    /**
     * Size of everything but the snapshot: magic, version, project, authority, revision, hops and length.
     */
    private static final int FIXED_BYTES = Integer.BYTES + 1 + 2 * Long.BYTES + OverlayCodecSupport.NODE_ID_BYTES + Long.BYTES + 1 + Short.BYTES;

    /**
     * Largest snapshot that fits.
     */
    private static final int MAX_SNAPSHOT_BYTES = MAX_BYTES - FIXED_BYTES;

    // endregion

    // region Fields

    /**
     * The signed snapshot.
     */
    private final OverlayMembershipSnapshot membership;

    /**
     * Hops the frame may still take.
     */
    private final int remainingHops;

    /**
     * The complete encoding.
     */
    private final byte[] encoded;

    // endregion

    // region Constructors

    /**
     * Creates and bounds a frame.
     *
     * @param membership    the snapshot
     * @param remainingHops hop budget from 0 through {@value #MAX_HOPS}
     * @throws IllegalArgumentException when the snapshot is too large or the budget is out of range
     */
    private OverlayMembershipPropagationFrame(OverlayMembershipSnapshot membership, int remainingHops) {
        this.membership = Objects.requireNonNull(membership, "membership");
        if (membership.encoded().length > MAX_SNAPSHOT_BYTES) {
            throw new IllegalArgumentException("membership snapshot exceeds propagation bound");
        }

        if (remainingHops < 0 || remainingHops > MAX_HOPS) {
            throw new IllegalArgumentException("membership propagation hops outside supported bound");
        }

        this.remainingHops = remainingHops;
        this.encoded = encodeComplete();
    }

    // endregion

    // region Public methods

    /**
     * Returns the canonical encoded frame.
     *
     * @return encoded frame bytes
     */
    public byte[] encoded() {
        return encoded.clone();
    }

    // endregion

    // region Package-private

    /**
     * Creates a new propagation frame with a positive bounded budget.
     *
     * @param membership    signed membership snapshot
     * @param remainingHops propagation budget
     * @return new propagation frame
     * @throws IllegalArgumentException when the budget is not positive
     */
    static OverlayMembershipPropagationFrame create(OverlayMembershipSnapshot membership, int remainingHops) {
        if (remainingHops <= 0) {
            throw new IllegalArgumentException("new membership propagation requires a positive hop budget");
        }

        return new OverlayMembershipPropagationFrame(membership, remainingHops);
    }

    /**
     * Decodes one canonical bounded propagation frame.
     *
     * @param bytes encoded propagation frame
     * @return decoded frame
     * @throws IOException if framing, bounds, or field binding is invalid
     */
    static OverlayMembershipPropagationFrame decode(byte[] bytes) throws IOException {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw new IOException("membership propagation frame exceeds supported bound");
        }

        try (var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (input.readInt() != MAGIC || input.readUnsignedByte() != VERSION) {
                throw new IOException("unsupported membership propagation frame");
            }

            var projectId = OverlayCodecSupport.readUuid(input);
            var authorityNodeId = OverlayCodecSupport.nodeId(input.readNBytes(OverlayCodecSupport.NODE_ID_BYTES));
            var revision = input.readLong();
            var remainingHops = input.readUnsignedByte();
            var length = input.readUnsignedShort();
            if (length == 0 || length > MAX_SNAPSHOT_BYTES || length > input.available()) {
                throw new IOException("invalid membership snapshot length");
            }

            var snapshotBytes = input.readNBytes(length);
            OverlayCodecSupport.requireNoTrailing(input);
            var membership = OverlayMembershipSnapshot.decode(snapshotBytes);
            if (!projectId.equals(membership.projectId()) || !authorityNodeId.equals(membership.authorityNodeId()) || revision != membership.revision()) {
                throw new IOException("membership propagation binding mismatch");
            }

            var result = new OverlayMembershipPropagationFrame(membership, remainingHops);
            OverlayCodecSupport.requireCanonical(result.encoded, bytes, "non-canonical membership propagation frame");
            return result;
        } catch (EOFException | IllegalArgumentException failure) {
            throw new IOException("malformed membership propagation frame", failure);
        }
    }

    /**
     * Returns whether bytes begin with the membership propagation magic.
     *
     * @param bytes candidate wire bytes
     * @return true when the candidate is intended for this decoder
     */
    static boolean hasMagic(byte[] bytes) {
        return bytes != null && bytes.length >= Integer.BYTES && ByteBuffer.wrap(bytes).getInt() == MAGIC;
    }

    /**
     * Returns a copy with one propagation hop consumed.
     *
     * @return decremented propagation frame
     * @throws IllegalStateException when no propagation budget remains
     */
    OverlayMembershipPropagationFrame forwardOneHop() {
        if (remainingHops <= 0) {
            throw new IllegalStateException("membership propagation hop budget exhausted");
        }

        return new OverlayMembershipPropagationFrame(membership, remainingHops - 1);
    }

    /**
     * Returns the signed membership snapshot.
     *
     * @return membership snapshot
     */
    OverlayMembershipSnapshot membership() {
        return membership;
    }

    /**
     * Returns the remaining propagation budget.
     *
     * @return remaining hops
     */
    int remainingHops() {
        return remainingHops;
    }

    // endregion

    // region Private helpers

    /**
     * Encodes the header and the unchanged snapshot.
     *
     * @return the encoding
     */
    private byte[] encodeComplete() {
        return OverlayCodecSupport.encode(output -> {
            output.writeInt(MAGIC);
            output.writeByte(VERSION);
            OverlayCodecSupport.writeUuid(output, membership.projectId());
            output.write(OverlayCodecSupport.nodeIdBytes(membership.authorityNodeId()));
            output.writeLong(membership.revision());
            output.writeByte(remainingHops);
            var membershipBytes = membership.encoded();
            output.writeShort(membershipBytes.length);
            output.write(membershipBytes);
        });
    }

    // endregion
}
