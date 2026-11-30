package org.synesis.link.overlay;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.synesis.link.identity.NodeIdentity;

/**
 * A bounded, signed project membership snapshot used by the Link overlay.
 *
 * <p>The snapshot authenticates membership only. It does not authorize a physical socket, select a route, or make its
 * issuer a permanent router. Its signature is valid only when made by the key of the authority, an active member; the
 * outcome is decided once at construction.
 */
public final class OverlayMembershipSnapshot {

    // region Constants

    /**
     * Maximum encoded membership snapshot size.
     */
    static final int MAX_BYTES = 16_384;

    /**
     * Maximum number of members in one snapshot.
     */
    static final int MAX_MEMBERS = 32;

    /**
     * Active member status.
     */
    public static final int STATUS_ACTIVE = 0;

    /**
     * Revoked member status.
     */
    static final int STATUS_REVOKED = 1;

    /**
     * The format marker, ASCII {@code SLM1}.
     */
    private static final int MAGIC = 0x534C4D31;

    /**
     * The only supported format version.
     */
    private static final int VERSION = 1;

    /**
     * Size of the authority's Ed25519 signature.
     */
    private static final int SIGNATURE_BYTES = OverlayCodecSupport.SIGNATURE_BYTES;

    /**
     * The field name of a member key in messages.
     */
    private static final String KEY_FIELD = "membership public key";

    // endregion

    // region Fields

    /**
     * The project namespace.
     */
    private final UUID projectId;

    /**
     * The signing authority.
     */
    private final String authorityNodeId;

    /**
     * The monotonic revision.
     */
    private final long revision;

    /**
     * Inclusive validity start, in whole milliseconds.
     */
    private final Instant issuedAt;

    /**
     * Exclusive validity end, in whole milliseconds.
     */
    private final Instant expiresAt;

    /**
     * Members sorted by node ID.
     */
    private final List<Member> members;

    /**
     * The bytes the signature covers.
     */
    private final byte[] unsignedBytes;

    /**
     * The authority's signature.
     */
    private final byte[] signature;

    /**
     * The complete encoding.
     */
    private final byte[] encoded;

    /**
     * Whether the authority's signature verifies; immutable bytes and keys fix the outcome, so it is decided once and a
     * failed check stays failed.
     */
    private final boolean signatureValid;

    // endregion

    // region Constructors

    /**
     * Creates a snapshot from canonical fields and decides its signature.
     *
     * @param projectId       project namespace
     * @param authorityNodeId signing authority
     * @param revision        positive revision
     * @param issuedAt        issue time
     * @param expiresAt       expiry time after the issue time
     * @param members         sorted members
     * @param unsignedBytes   the signed bytes
     * @param signature       the 64-byte signature
     * @throws IllegalArgumentException when a field breaks a bound
     */
    private OverlayMembershipSnapshot(UUID projectId, String authorityNodeId, long revision, Instant issuedAt, Instant expiresAt, List<Member> members, byte[] unsignedBytes,
            byte[] signature) {
        this.projectId = Objects.requireNonNull(projectId, "project ID");
        this.authorityNodeId = Objects.requireNonNull(authorityNodeId, "authority node ID");
        OverlayCodecSupport.requireNodeId(authorityNodeId);
        if (revision <= 0) {
            throw new IllegalArgumentException("membership revision must be positive");
        }

        this.revision = revision;
        OverlayCodecSupport.requireMillis(issuedAt, "issued at");
        OverlayCodecSupport.requireMillis(expiresAt, "expires at");
        if (!expiresAt.isAfter(issuedAt)) {
            throw new IllegalArgumentException("membership expiry must follow issue time");
        }

        this.issuedAt = issuedAt;
        this.expiresAt = expiresAt;
        this.members = List.copyOf(Objects.requireNonNull(members, "members"));
        if (this.members.isEmpty() || this.members.size() > MAX_MEMBERS) {
            throw new IllegalArgumentException("member count exceeds supported bound");
        }

        this.unsignedBytes = Objects.requireNonNull(unsignedBytes, "unsigned bytes").clone();
        this.signature = Objects.requireNonNull(signature, "signature").clone();
        if (this.signature.length != SIGNATURE_BYTES) {
            throw new IllegalArgumentException("membership signature must be Ed25519-sized");
        }

        this.encoded = OverlayCodecSupport.encode(output -> {
            output.write(this.unsignedBytes);
            output.writeShort(this.signature.length);
            output.write(this.signature);
        });
        this.signatureValid = verifyAuthority();
    }

    // endregion

    // region Factories

    /**
     * Creates and signs a canonical membership snapshot.
     *
     * @param projectId project namespace
     * @param revision  positive authority revision
     * @param issuedAt  issue time with millisecond precision
     * @param expiresAt expiry time with millisecond precision
     * @param members   bounded member entries
     * @param authority signing identity for the snapshot
     * @return signed snapshot
     * @throws GeneralSecurityException if signing fails
     * @throws IllegalArgumentException if the authority is not an active member with its own key
     */
    public static OverlayMembershipSnapshot create(UUID projectId, long revision, Instant issuedAt, Instant expiresAt, List<Member> members, NodeIdentity authority)
            throws GeneralSecurityException {
        Objects.requireNonNull(authority, "authority");
        var sorted = normalizeMembers(members);
        var authorityMember = find(sorted, authority.nodeId()).orElseThrow(() -> new IllegalArgumentException("authority is not a member"));
        if (authorityMember.status() != STATUS_ACTIVE || !Arrays.equals(authority.publicKeyEncoded(), authorityMember.publicKeyEncoded())) {
            throw new IllegalArgumentException("authority member does not match signing identity");
        }

        var unsigned = encodeUnsigned(projectId, authority.nodeId(), revision, issuedAt, expiresAt, sorted);
        return new OverlayMembershipSnapshot(projectId, authority.nodeId(), revision, issuedAt, expiresAt, sorted, unsigned, authority.sign(unsigned));
    }

    /**
     * Decodes a bounded snapshot without treating its signature as valid.
     *
     * @param bytes encoded snapshot
     * @return decoded snapshot
     * @throws IOException if framing or bounds are invalid
     */
    public static OverlayMembershipSnapshot decode(byte[] bytes) throws IOException {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw new IOException("membership snapshot exceeds supported bound");
        }

        try (var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (input.readInt() != MAGIC || input.readUnsignedByte() != VERSION) {
                throw new IOException("unsupported membership snapshot");
            }

            var project = OverlayCodecSupport.readUuid(input);
            var authority = OverlayCodecSupport.nodeId(input.readNBytes(OverlayCodecSupport.NODE_ID_BYTES));
            var revision = input.readLong();
            var issued = Instant.ofEpochMilli(input.readLong());
            var expires = Instant.ofEpochMilli(input.readLong());
            var count = input.readUnsignedByte();
            if (count == 0 || count > MAX_MEMBERS) {
                throw new IOException("invalid membership count");
            }

            var members = new ArrayList<Member>(count);
            for (var index = 0; index < count; index++) {
                members.add(readMember(input));
            }
            var signatureLength = input.readUnsignedShort();
            if (signatureLength != SIGNATURE_BYTES || signatureLength > input.available()) {
                throw new IOException("invalid membership signature");
            }

            var signature = input.readNBytes(signatureLength);
            OverlayCodecSupport.requireNoTrailing(input);
            var sorted = normalizeMembers(members);
            var unsigned = encodeUnsigned(project, authority, revision, issued, expires, sorted);
            var result = new OverlayMembershipSnapshot(project, authority, revision, issued, expires, sorted, unsigned, signature);
            OverlayCodecSupport.requireCanonical(result.encoded, bytes, "non-canonical membership snapshot");
            return result;
        } catch (EOFException | IllegalArgumentException | DateTimeException failure) {
            throw new IOException("malformed membership snapshot", failure);
        }
    }

    // endregion

    // region Public methods

    /**
     * Returns whether the authority signature and all key-to-ID bindings are valid.
     *
     * @return true only for a valid signed snapshot
     */
    public boolean verify() {
        return signatureValid;
    }

    /**
     * Returns whether this verified snapshot is valid at the supplied time.
     *
     * @param now current time
     * @return true when the snapshot is within its validity interval
     */
    public boolean isUsableAt(Instant now) {
        Objects.requireNonNull(now, "now");
        return !now.isBefore(issuedAt) && now.isBefore(expiresAt) && verify();
    }

    /**
     * Returns the project namespace.
     *
     * @return project ID
     */
    public UUID projectId() {
        return projectId;
    }

    /**
     * Returns the membership authority node ID.
     *
     * @return authority node ID
     */
    public String authorityNodeId() {
        return authorityNodeId;
    }

    /**
     * Returns the monotonic membership revision.
     *
     * @return revision
     */
    public long revision() {
        return revision;
    }

    /**
     * Returns the issue time.
     *
     * @return issue time
     */
    public Instant issuedAt() {
        return issuedAt;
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
     * Returns immutable member entries.
     *
     * @return sorted member entries
     */
    public List<Member> members() {
        return members;
    }

    /**
     * Returns one member by stable node ID.
     *
     * @param nodeId node ID
     * @return member, when present
     */
    public Optional<Member> member(String nodeId) {
        return find(members, Objects.requireNonNull(nodeId, "node ID"));
    }

    /**
     * Returns whether a node is an active member.
     *
     * @param nodeId node ID
     * @return true for an active member
     */
    public boolean allows(String nodeId) {
        return member(nodeId).map(value -> value.status() == STATUS_ACTIVE).orElse(false);
    }

    /**
     * Returns the complete canonical encoded snapshot.
     *
     * @return encoded bytes
     */
    public byte[] encoded() {
        return encoded.clone();
    }

    // endregion

    // region Package-private

    /**
     * Returns whether {@code signature} is a valid signature over {@code message} by the key this snapshot binds to an
     * active member. A revoked or unknown node never verifies, so callers need no separate membership check before
     * trusting the result.
     *
     * @param nodeId    claimed signer
     * @param message   exact signed bytes
     * @param signature signature bytes
     * @return true only for an active member's valid signature
     * @throws GeneralSecurityException if the member's key or the signature is malformed
     */
    boolean verifiedSignature(String nodeId, byte[] message, byte[] signature) throws GeneralSecurityException {
        var signer = find(members, nodeId).orElse(null);
        return signer != null && signer.status() == STATUS_ACTIVE && NodeIdentity.verifySignature(signer.publicKeyEncoded(), message, signature);
    }

    // endregion

    // region Private helpers

    /**
     * Reads one member entry.
     *
     * @param input the stream
     * @return the member
     * @throws IOException when the entry is truncated or its status unknown
     */
    private static Member readMember(DataInputStream input) throws IOException {
        var nodeId = OverlayCodecSupport.nodeId(input.readNBytes(OverlayCodecSupport.NODE_ID_BYTES));
        var status = input.readUnsignedByte();
        if (status != STATUS_ACTIVE && status != STATUS_REVOKED) {
            throw new IOException("invalid membership status");
        }

        var publicKey = OverlayCodecSupport.readBytes(input, OverlayCodecSupport.MAX_PUBLIC_KEY_BYTES, KEY_FIELD);
        return new Member(nodeId, status, publicKey);
    }

    /**
     * Sorts members by node ID and refuses duplicates.
     *
     * @param values the members
     * @return the sorted members
     * @throws IllegalArgumentException when there are none, too many, or a duplicate
     */
    private static List<Member> normalizeMembers(List<Member> values) {
        Objects.requireNonNull(values, "members");
        if (values.isEmpty() || values.size() > MAX_MEMBERS) {
            throw new IllegalArgumentException("member count exceeds supported bound");
        }

        var sorted = values.stream().map(value -> Objects.requireNonNull(value, "member")).sorted(Comparator.comparing(Member::nodeId)).toList();
        for (var index = 1; index < sorted.size(); index++) {
            if (sorted.get(index - 1).nodeId().equals(sorted.get(index).nodeId())) {
                throw new IllegalArgumentException("duplicate membership node");
            }
        }
        return sorted;
    }

    /**
     * Finds a member.
     *
     * @param members the members
     * @param nodeId  the node ID
     * @return the member, when present
     */
    private static Optional<Member> find(List<Member> members, String nodeId) {
        return members.stream().filter(member -> member.nodeId().equals(nodeId)).findFirst();
    }

    /**
     * Encodes every signed field. At most {@value #MAX_MEMBERS} members with bounded keys keep it inside
     * {@link #MAX_BYTES}.
     *
     * @param projectId       project namespace
     * @param authorityNodeId signing authority
     * @param revision        positive revision
     * @param issuedAt        issue time
     * @param expiresAt       expiry time
     * @param members         sorted members
     * @return the unsigned bytes
     * @throws IllegalArgumentException when a field breaks a bound
     */
    private static byte[] encodeUnsigned(UUID projectId, String authorityNodeId, long revision, Instant issuedAt, Instant expiresAt, List<Member> members) {
        Objects.requireNonNull(projectId, "project ID");
        OverlayCodecSupport.requireNodeId(authorityNodeId);
        if (revision <= 0) {
            throw new IllegalArgumentException("membership revision must be positive");
        }

        OverlayCodecSupport.requireMillis(issuedAt, "issued at");
        OverlayCodecSupport.requireMillis(expiresAt, "expires at");
        return OverlayCodecSupport.encode(output -> {
            output.writeInt(MAGIC);
            output.writeByte(VERSION);
            OverlayCodecSupport.writeUuid(output, projectId);
            output.write(OverlayCodecSupport.nodeIdBytes(authorityNodeId));
            output.writeLong(revision);
            output.writeLong(issuedAt.toEpochMilli());
            output.writeLong(expiresAt.toEpochMilli());
            output.writeByte(members.size());
            for (var member : members) {
                output.write(OverlayCodecSupport.nodeIdBytes(member.nodeId()));
                output.writeByte(member.status());
                OverlayCodecSupport.writeBytes(output, member.publicKeyEncoded(), OverlayCodecSupport.MAX_PUBLIC_KEY_BYTES, KEY_FIELD);
            }
        });
    }

    /**
     * Verifies the authority's signature, treating a malformed key or signature as invalid.
     *
     * @return whether it verifies
     */
    private boolean verifyAuthority() {
        try {
            return verifiedSignature(authorityNodeId, unsignedBytes, signature);
        } catch (GeneralSecurityException failure) {
            return false;
        }
    }

    // endregion

    /**
     * One project member's durable signing descriptor.
     */
    public static final class Member {

        /**
         * The stable node ID.
         */
        private final String nodeId;

        /**
         * {@link #STATUS_ACTIVE} or {@link #STATUS_REVOKED}.
         */
        private final int status;

        /**
         * The X.509 Ed25519 public key the node ID is derived from.
         */
        private final byte[] publicKey;

        /**
         * Creates a member descriptor.
         *
         * @param nodeId    node ID derived from the public key
         * @param status    {@link OverlayMembershipSnapshot#STATUS_ACTIVE} or revoked
         * @param publicKey X.509 Ed25519 public key
         * @throws IllegalArgumentException when the status is unknown or the key does not derive the node ID
         */
        public Member(String nodeId, int status, byte[] publicKey) {
            OverlayCodecSupport.requireNodeId(nodeId);
            if (status != STATUS_ACTIVE && status != STATUS_REVOKED) {
                throw new IllegalArgumentException("invalid membership status");
            }

            Objects.requireNonNull(publicKey, "public key");
            if (publicKey.length == 0 || publicKey.length > OverlayCodecSupport.MAX_PUBLIC_KEY_BYTES || !NodeIdentity.deriveNodeId(publicKey).equals(nodeId)) {
                throw new IllegalArgumentException("membership key does not match node ID");
            }

            this.nodeId = nodeId;
            this.status = status;
            this.publicKey = publicKey.clone();
        }

        /**
         * Returns the stable node ID.
         *
         * @return node ID
         */
        public String nodeId() {
            return nodeId;
        }

        /**
         * Returns the membership status.
         *
         * @return status constant
         */
        public int status() {
            return status;
        }

        /**
         * Returns a defensive copy of the signing public key.
         *
         * @return public key bytes
         */
        public byte[] publicKeyEncoded() {
            return publicKey.clone();
        }

        /**
         * Compares by node ID, status and key content.
         *
         * @param other the other object
         * @return whether it is the same member
         */
        @Override
        public boolean equals(Object other) {
            return other instanceof Member member && nodeId.equals(member.nodeId) && status == member.status && Arrays.equals(publicKey, member.publicKey);
        }

        /**
         * Hashes by node ID, status and key content.
         *
         * @return the hash
         */
        @Override
        public int hashCode() {
            return 31 * (31 * nodeId.hashCode() + status) + Arrays.hashCode(publicKey);
        }
    }
}
