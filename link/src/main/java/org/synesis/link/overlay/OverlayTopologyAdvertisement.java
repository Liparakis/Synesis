package org.synesis.link.overlay;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.synesis.link.identity.NodeIdentity;

/**
 * Signed, bounded `SLT1` advertisement of one node's current direct peers.
 *
 * <p>An advertisement is a signed observation, not a membership grant and not a promise that every listed socket
 * remains usable. It is accepted only for the membership revision it names, before it expires, from a member whose
 * neighbors are all members.
 */
public final class OverlayTopologyAdvertisement {

    // region Constants

    /**
     * Maximum encoded topology advertisement size.
     */
    static final int MAX_BYTES = 1_024;

    /**
     * Maximum advertised direct neighbors.
     */
    static final int MAX_ADJACENCIES = OverlayTopologyPolicy.MAX_DEGREE;

    /**
     * The format marker, ASCII {@code SLT1}.
     */
    private static final int MAGIC = 0x534C5431;

    /**
     * The only supported format version.
     */
    private static final int VERSION = 1;

    /**
     * Size of the origin's Ed25519 signature.
     */
    private static final int SIGNATURE_BYTES = OverlayCodecSupport.SIGNATURE_BYTES;

    // endregion

    // region Fields

    /**
     * The project namespace.
     */
    private final UUID projectId;

    /**
     * The signing origin.
     */
    private final String originNodeId;

    /**
     * The membership revision the advertisement is for.
     */
    private final long membershipRevision;

    /**
     * The origin's monotonic sequence.
     */
    private final long sequence;

    /**
     * Exclusive expiry, in whole milliseconds.
     */
    private final Instant expiresAt;

    /**
     * Sorted, distinct neighbors.
     */
    private final List<String> adjacentNodeIds;

    /**
     * The bytes the signature covers.
     */
    private final byte[] unsignedBytes;

    /**
     * The origin's signature.
     */
    private final byte[] signature;

    /**
     * The complete encoding.
     */
    private final byte[] encoded;

    // endregion

    // region Constructors

    /**
     * Creates an advertisement from canonical fields.
     *
     * @param projectId          project namespace
     * @param originNodeId       signing origin
     * @param membershipRevision positive membership revision
     * @param sequence           positive sequence
     * @param expiresAt          millisecond-precision expiry
     * @param adjacentNodeIds    neighbors
     * @param unsignedBytes      the signed bytes
     * @param signature          the 64-byte signature
     * @throws IllegalArgumentException when a field breaks a bound
     */
    private OverlayTopologyAdvertisement(UUID projectId, String originNodeId, long membershipRevision, long sequence, Instant expiresAt, List<String> adjacentNodeIds,
            byte[] unsignedBytes, byte[] signature) {
        this.projectId = Objects.requireNonNull(projectId, "project ID");
        OverlayCodecSupport.requireNodeId(originNodeId);
        this.originNodeId = originNodeId;
        if (membershipRevision <= 0 || sequence <= 0) {
            throw new IllegalArgumentException("topology revisions must be positive");
        }

        this.membershipRevision = membershipRevision;
        this.sequence = sequence;
        OverlayCodecSupport.requireMillis(expiresAt, "topology expiry");
        this.expiresAt = expiresAt;
        this.adjacentNodeIds = normalizeNeighbors(originNodeId, adjacentNodeIds);
        this.unsignedBytes = Objects.requireNonNull(unsignedBytes, "unsigned bytes").clone();
        this.signature = Objects.requireNonNull(signature, "signature").clone();
        if (this.signature.length != SIGNATURE_BYTES) {
            throw new IllegalArgumentException("topology signature must be Ed25519-sized");
        }

        this.encoded = encodeComplete();
    }

    // endregion

    // region Factories

    /**
     * Creates and signs one topology advertisement.
     *
     * @param projectId          project namespace
     * @param membershipRevision accepted membership revision
     * @param sequence           monotonic origin sequence
     * @param expiresAt          bounded expiry time
     * @param adjacentNodeIds    currently observed direct peers
     * @param origin             signing identity
     * @return signed advertisement
     * @throws GeneralSecurityException if signing fails
     */
    public static OverlayTopologyAdvertisement create(UUID projectId, long membershipRevision, long sequence, Instant expiresAt, List<String> adjacentNodeIds, NodeIdentity origin)
            throws GeneralSecurityException {
        Objects.requireNonNull(origin, "origin identity");
        var normalized = normalizeNeighbors(origin.nodeId(), adjacentNodeIds);
        var unsigned = encodeUnsigned(projectId, origin.nodeId(), membershipRevision, sequence, expiresAt, normalized);
        return new OverlayTopologyAdvertisement(projectId, origin.nodeId(), membershipRevision, sequence, expiresAt, normalized, unsigned, origin.sign(unsigned));
    }

    /**
     * Decodes one canonical bounded topology advertisement.
     *
     * @param bytes encoded advertisement
     * @return decoded advertisement
     * @throws IOException if framing or bounds are invalid
     */
    public static OverlayTopologyAdvertisement decode(byte[] bytes) throws IOException {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw new IOException("topology advertisement exceeds supported bound");
        }

        try (var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (input.readInt() != MAGIC || input.readUnsignedByte() != VERSION) {
                throw new IOException("unsupported topology advertisement");
            }

            var project = OverlayCodecSupport.readUuid(input);
            var origin = OverlayCodecSupport.nodeId(input.readNBytes(OverlayCodecSupport.NODE_ID_BYTES));
            var membershipRevision = input.readLong();
            var sequence = input.readLong();
            var expires = Instant.ofEpochMilli(input.readLong());
            var count = input.readUnsignedByte();
            if (count > MAX_ADJACENCIES) {
                throw new IOException("topology adjacency count exceeds bound");
            }

            var neighbors = new ArrayList<String>(count);
            for (var index = 0; index < count; index++) {
                neighbors.add(OverlayCodecSupport.nodeId(input.readNBytes(OverlayCodecSupport.NODE_ID_BYTES)));
            }
            var signatureLength = input.readUnsignedShort();
            if (signatureLength != SIGNATURE_BYTES || signatureLength > input.available()) {
                throw new IOException("invalid topology signature");
            }

            var signature = input.readNBytes(signatureLength);
            OverlayCodecSupport.requireNoTrailing(input);
            var normalized = normalizeNeighbors(origin, neighbors);
            var unsigned = encodeUnsigned(project, origin, membershipRevision, sequence, expires, normalized);
            var result = new OverlayTopologyAdvertisement(project, origin, membershipRevision, sequence, expires, normalized, unsigned, signature);
            OverlayCodecSupport.requireCanonical(result.encoded, bytes, "non-canonical topology advertisement");
            return result;
        } catch (EOFException | IllegalArgumentException | DateTimeException failure) {
            throw new IOException("malformed topology advertisement", failure);
        }
    }

    // endregion

    // region Public methods

    /**
     * Returns the project namespace.
     *
     * @return project ID
     */
    public UUID projectId() {
        return projectId;
    }

    /**
     * Returns the signed origin node ID.
     *
     * @return origin node ID
     */
    public String originNodeId() {
        return originNodeId;
    }

    /**
     * Returns the expiry time.
     *
     * @return expiry time
     */
    public Instant expiresAt() {
        return expiresAt;
    }

    /**
     * Returns immutable sorted adjacent node IDs.
     *
     * @return adjacent node IDs
     */
    public List<String> adjacentNodeIds() {
        return adjacentNodeIds;
    }

    /**
     * Returns the complete canonical advertisement.
     *
     * @return encoded advertisement
     */
    public byte[] encoded() {
        return encoded.clone();
    }

    // endregion

    // region Package-private

    /**
     * Verifies the origin signature and membership/time binding.
     *
     * @param membership current verified project membership
     * @param now        current time
     * @throws GeneralSecurityException if this advertisement is not accepted
     */
    void verifyAgainst(OverlayMembershipSnapshot membership, Instant now) throws GeneralSecurityException {
        Objects.requireNonNull(membership, "membership");
        Objects.requireNonNull(now, "now");
        if (!membership.projectId().equals(projectId) || membership.revision() != membershipRevision || !membership.isUsableAt(now) || !now.isBefore(expiresAt)
                || !membership.allows(originNodeId)) {
            throw new GeneralSecurityException("topology advertisement is not current for membership");
        }

        if (!adjacentNodeIds.stream().allMatch(membership::allows)) {
            throw new GeneralSecurityException("topology advertisement names an unauthorized neighbor");
        }

        if (!membership.verifiedSignature(originNodeId, unsignedBytes, signature)) {
            throw new GeneralSecurityException("invalid topology signature");
        }
    }

    /**
     * Returns whether this advertisement is expired at the supplied time.
     *
     * @param now current time
     * @return true when expired
     */
    boolean isExpiredAt(Instant now) {
        return !Objects.requireNonNull(now, "now").isBefore(expiresAt);
    }

    /**
     * Returns the accepted membership revision.
     *
     * @return membership revision
     */
    long membershipRevision() {
        return membershipRevision;
    }

    /**
     * Returns the origin sequence.
     *
     * @return sequence
     */
    long sequence() {
        return sequence;
    }

    // endregion

    // region Private helpers

    /**
     * Sorts and checks neighbors.
     *
     * @param originNodeId the origin, which may not be its own neighbor
     * @param values       the neighbors
     * @return the sorted neighbors
     * @throws IllegalArgumentException when there are too many, one is malformed, the origin or a duplicate
     */
    private static List<String> normalizeNeighbors(String originNodeId, List<String> values) {
        Objects.requireNonNull(values, "adjacent node IDs");
        if (values.size() > MAX_ADJACENCIES) {
            throw new IllegalArgumentException("topology adjacency count exceeds bound");
        }

        values.forEach(OverlayCodecSupport::requireNodeId);
        var sorted = values.stream().sorted().toList();
        if (sorted.contains(originNodeId)) {
            throw new IllegalArgumentException("topology cannot advertise a self-edge");
        }

        for (var index = 1; index < sorted.size(); index++) {
            if (sorted.get(index - 1).equals(sorted.get(index))) {
                throw new IllegalArgumentException("topology contains duplicate neighbor");
            }
        }
        return sorted;
    }

    /**
     * Encodes every signed field. The result is at most a few hundred bytes, well inside {@link #MAX_BYTES}.
     *
     * @param projectId          project namespace
     * @param originNodeId       signing origin
     * @param membershipRevision positive membership revision
     * @param sequence           positive sequence
     * @param expiresAt          millisecond-precision expiry
     * @param adjacentNodeIds    sorted neighbors
     * @return the unsigned bytes
     * @throws IllegalArgumentException when a field breaks a bound
     */
    private static byte[] encodeUnsigned(UUID projectId, String originNodeId, long membershipRevision, long sequence, Instant expiresAt, List<String> adjacentNodeIds) {
        Objects.requireNonNull(projectId, "project ID");
        OverlayCodecSupport.requireNodeId(originNodeId);
        if (membershipRevision <= 0 || sequence <= 0) {
            throw new IllegalArgumentException("topology revisions must be positive");
        }

        OverlayCodecSupport.requireMillis(expiresAt, "topology expiry");
        return OverlayCodecSupport.encode(output -> {
            output.writeInt(MAGIC);
            output.writeByte(VERSION);
            OverlayCodecSupport.writeUuid(output, projectId);
            output.write(OverlayCodecSupport.nodeIdBytes(originNodeId));
            output.writeLong(membershipRevision);
            output.writeLong(sequence);
            output.writeLong(expiresAt.toEpochMilli());
            output.writeByte(adjacentNodeIds.size());
            for (var adjacentNodeId : adjacentNodeIds) {
                output.write(OverlayCodecSupport.nodeIdBytes(adjacentNodeId));
            }
        });
    }

    /**
     * Appends the length-prefixed signature to the unsigned bytes.
     *
     * @return the complete encoding
     */
    private byte[] encodeComplete() {
        return OverlayCodecSupport.encode(output -> {
            output.write(unsignedBytes);
            output.writeShort(signature.length);
            output.write(signature);
        });
    }

    // endregion
}
