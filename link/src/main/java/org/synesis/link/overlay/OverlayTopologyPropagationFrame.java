package org.synesis.link.overlay;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * Bounded hop-local wrapper for forwarding one signed {@code SLT1} topology advertisement through authenticated direct
 * peers.
 *
 * <p>The signed advertisement is preserved byte-for-byte. Only the propagation budget is changed at each hop. The
 * project, origin and sequence in the header must match the advertisement's own.
 */
public final class OverlayTopologyPropagationFrame {

    // region Constants

    /**
     * Maximum number of direct peers through which an advertisement travels.
     */
    static final int MAX_HOPS = 8;

    /**
     * Maximum encoded propagation frame size.
     */
    static final int MAX_BYTES = 2_048;

    /**
     * The format marker, ASCII {@code SLP1}.
     */
    private static final int MAGIC = 0x534C5031;

    /**
     * The only supported format version.
     */
    private static final int VERSION = 1;

    // endregion

    // region Fields

    /**
     * The signed advertisement.
     */
    private final OverlayTopologyAdvertisement advertisement;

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
     * @param advertisement the advertisement
     * @param remainingHops hop budget from 0 through {@value #MAX_HOPS}
     * @throws IllegalArgumentException when the budget is out of range or the frame is too large
     */
    private OverlayTopologyPropagationFrame(OverlayTopologyAdvertisement advertisement, int remainingHops) {
        this.advertisement = Objects.requireNonNull(advertisement, "advertisement");
        if (remainingHops < 0 || remainingHops > MAX_HOPS) {
            throw new IllegalArgumentException("topology propagation hops outside supported bound");
        }

        this.remainingHops = remainingHops;
        this.encoded = encodeComplete();
        if (encoded.length > MAX_BYTES) {
            throw new IllegalArgumentException("topology propagation frame exceeds supported bound");
        }
    }

    // endregion

    // region Factories

    /**
     * Creates a new propagation frame with a positive bounded budget.
     *
     * @param advertisement signed topology advertisement
     * @param remainingHops propagation budget
     * @return new propagation frame
     * @throws IllegalArgumentException when the budget is not positive
     */
    public static OverlayTopologyPropagationFrame create(OverlayTopologyAdvertisement advertisement, int remainingHops) {
        if (remainingHops <= 0) {
            throw new IllegalArgumentException("new topology propagation requires a positive hop budget");
        }

        return new OverlayTopologyPropagationFrame(advertisement, remainingHops);
    }

    /**
     * Decodes one canonical bounded propagation frame.
     *
     * @param bytes encoded propagation frame
     * @return decoded frame
     * @throws IOException if framing, bounds, or canonical encoding is invalid
     */
    public static OverlayTopologyPropagationFrame decode(byte[] bytes) throws IOException {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw new IOException("topology propagation frame exceeds supported bound");
        }

        try (var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (input.readInt() != MAGIC || input.readUnsignedByte() != VERSION) {
                throw new IOException("unsupported topology propagation frame");
            }

            var projectId = OverlayCodecSupport.readUuid(input);
            var originNodeId = OverlayCodecSupport.nodeId(input.readNBytes(OverlayCodecSupport.NODE_ID_BYTES));
            var sequence = input.readLong();
            var remainingHops = input.readUnsignedByte();
            var length = input.readUnsignedShort();
            if (length == 0 || length > OverlayTopologyAdvertisement.MAX_BYTES || length > input.available()) {
                throw new IOException("invalid topology advertisement length");
            }

            var advertisementBytes = input.readNBytes(length);
            OverlayCodecSupport.requireNoTrailing(input);
            var advertisement = OverlayTopologyAdvertisement.decode(advertisementBytes);
            if (!projectId.equals(advertisement.projectId()) || !originNodeId.equals(advertisement.originNodeId()) || sequence != advertisement.sequence()) {
                throw new IOException("topology propagation binding mismatch");
            }

            var result = new OverlayTopologyPropagationFrame(advertisement, remainingHops);
            OverlayCodecSupport.requireCanonical(result.encoded, bytes, "non-canonical topology propagation frame");
            return result;
        } catch (EOFException | IllegalArgumentException failure) {
            throw new IOException("malformed topology propagation frame", failure);
        }
    }

    // endregion

    // region Public methods

    /**
     * Returns whether bytes begin with the topology propagation magic.
     *
     * @param bytes candidate wire bytes
     * @return true when the candidate is intended for this decoder
     */
    public static boolean hasMagic(byte[] bytes) {
        return bytes != null && bytes.length >= Integer.BYTES && ByteBuffer.wrap(bytes).getInt() == MAGIC;
    }

    /**
     * Returns the signed advertisement.
     *
     * @return the unchanged advertisement
     */
    public OverlayTopologyAdvertisement advertisement() {
        return advertisement;
    }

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
     * Returns a copy with one propagation hop consumed.
     *
     * @return decremented propagation frame
     * @throws IllegalStateException when no propagation budget remains
     */
    OverlayTopologyPropagationFrame forwardOneHop() {
        if (remainingHops <= 0) {
            throw new IllegalStateException("topology propagation hop budget exhausted");
        }

        return new OverlayTopologyPropagationFrame(advertisement, remainingHops - 1);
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
     * Encodes the header and the unchanged advertisement.
     *
     * @return the encoding
     */
    private byte[] encodeComplete() {
        return OverlayCodecSupport.encode(output -> {
            output.writeInt(MAGIC);
            output.writeByte(VERSION);
            OverlayCodecSupport.writeUuid(output, advertisement.projectId());
            output.write(OverlayCodecSupport.nodeIdBytes(advertisement.originNodeId()));
            output.writeLong(advertisement.sequence());
            output.writeByte(remainingHops);
            var advertisementBytes = advertisement.encoded();
            output.writeShort(advertisementBytes.length);
            output.write(advertisementBytes);
        });
    }

    // endregion
}
