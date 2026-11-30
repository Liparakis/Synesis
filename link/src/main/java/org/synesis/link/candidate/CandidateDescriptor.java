package org.synesis.link.candidate;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import org.synesis.link.identity.NodeIdentity;

/**
 * A bounded, signed, canonical candidate descriptor.
 *
 * <p>Descriptor construction normalizes duplicate candidates and sorts them deterministically. The signature covers
 * every unsigned field, including the signer's public key and validity interval. Decoding validates lengths before
 * allocating collections. Instances are immutable and thread-safe.
 *
 * @since 1.0
 */
public final class CandidateDescriptor {

    // region Constants

    /**
     * Maximum encoded descriptor size accepted by the parser.
     */
    public static final int MAX_BYTES = 8_192;

    /**
     * Maximum candidate count accepted in one descriptor.
     */
    static final int MAX_CANDIDATES = 32;

    /**
     * Maximum allowed clock skew for validity checks.
     */
    public static final Duration DEFAULT_CLOCK_SKEW = Duration.ofMinutes(2);

    /**
     * The format marker, ASCII {@code SLD1}.
     */
    private static final int MAGIC = 0x534C4431;

    /**
     * The only supported format version.
     */
    private static final int VERSION = 1;

    /**
     * Largest UTF-8 node ID.
     */
    private static final int MAX_NODE_ID_BYTES = 128;

    /**
     * Largest encoded public key.
     */
    private static final int MAX_PUBLIC_KEY_BYTES = 256;

    /**
     * Largest signature.
     */
    private static final int MAX_SIGNATURE_BYTES = 128;

    /**
     * Length of an IPv4 address.
     */
    private static final int IPV4_BYTES = 4;

    /**
     * Length of an IPv6 address, the longest address a candidate carries.
     */
    private static final int IPV6_BYTES = 16;

    /**
     * Longest field an unsigned 16-bit length prefix can describe.
     */
    private static final int MAX_FIELD_BYTES = 65_535;

    /**
     * Size of the length prefix in front of each variable field.
     */
    private static final int LENGTH_PREFIX_BYTES = 2;

    /**
     * Canonical candidate order: type name, address, port, priority.
     */
    private static final Comparator<Candidate> CANDIDATE_ORDER = Comparator.comparing((Candidate candidate) -> candidate.type().name())
            .thenComparing(candidate -> HexFormat.of().formatHex(candidate.addressBytes()))
            .thenComparingInt(Candidate::port)
            .thenComparingInt(Candidate::priority);

    // endregion

    // region Fields

    /**
     * The signer's node ID.
     */
    private final String nodeId;

    /**
     * The signer's X.509 public key.
     */
    private final byte[] publicKey;

    /**
     * Inclusive validity start, in whole seconds.
     */
    private final Instant issuedAt;

    /**
     * Exclusive validity end, in whole seconds.
     */
    private final Instant expiresAt;

    /**
     * Sorted, duplicate-free candidates.
     */
    private final List<Candidate> candidates;

    /**
     * The signature over {@link #canonicalBytes}.
     */
    private final byte[] signature;

    /**
     * The canonical unsigned encoding the signature covers.
     */
    private final byte[] canonicalBytes;

    // endregion

    // region Constructors

    /**
     * Creates a descriptor from already canonical values.
     *
     * @param nodeId     signer node ID
     * @param publicKey  signer public key
     * @param issuedAt   validity start
     * @param expiresAt  validity end
     * @param candidates normalized candidates
     * @param signature  signature over the unsigned encoding
     * @throws IllegalArgumentException when a value exceeds its bound
     */
    private CandidateDescriptor(String nodeId, byte[] publicKey, Instant issuedAt, Instant expiresAt, List<Candidate> candidates, byte[] signature) {
        this.nodeId = Objects.requireNonNull(nodeId, "node ID");
        this.publicKey = publicKey.clone();
        this.issuedAt = Objects.requireNonNull(issuedAt, "issued at");
        this.expiresAt = Objects.requireNonNull(expiresAt, "expires at");
        this.candidates = List.copyOf(candidates);
        this.signature = signature.clone();
        this.canonicalBytes = encodeUnsigned(nodeId, this.publicKey, issuedAt, expiresAt, this.candidates);
        if (this.signature.length == 0 || this.signature.length > MAX_SIGNATURE_BYTES || this.canonicalBytes.length + LENGTH_PREFIX_BYTES + this.signature.length > MAX_BYTES) {
            throw new IllegalArgumentException("descriptor exceeds the supported bound");
        }
    }

    // endregion

    // region Factories

    /**
     * Creates a signed descriptor from a node identity.
     *
     * @param identity   signing identity
     * @param issuedAt   inclusive validity start
     * @param expiresAt  exclusive validity end; must be after {@code issuedAt}
     * @param candidates candidate collection; duplicates are removed
     * @return canonical signed descriptor
     * @throws GeneralSecurityException if signing fails
     * @throws IllegalArgumentException if bounds or interval are invalid
     * @throws NullPointerException     if an argument is {@code null}
     */
    public static CandidateDescriptor create(NodeIdentity identity, Instant issuedAt, Instant expiresAt, Collection<Candidate> candidates) throws GeneralSecurityException {
        Objects.requireNonNull(identity, "identity");
        var canonicalIssuedAt = Objects.requireNonNull(issuedAt, "issued at").truncatedTo(ChronoUnit.SECONDS);
        var canonicalExpiresAt = Objects.requireNonNull(expiresAt, "expires at").truncatedTo(ChronoUnit.SECONDS);
        var normalized = normalize(candidates);
        var publicKey = identity.publicKeyEncoded();
        var unsigned = encodeUnsigned(identity.nodeId(), publicKey, canonicalIssuedAt, canonicalExpiresAt, normalized);
        return new CandidateDescriptor(identity.nodeId(), publicKey, canonicalIssuedAt, canonicalExpiresAt, normalized, identity.sign(unsigned));
    }

    /**
     * Decodes a bounded descriptor without treating its signature as trusted.
     *
     * @param encoded complete descriptor bytes
     * @return decoded descriptor requiring {@link #verify()} before use
     * @throws IOException          if framing, bounds, or values are malformed
     * @throws NullPointerException if {@code encoded} is {@code null}
     */
    public static CandidateDescriptor decode(byte[] encoded) throws IOException {
        Objects.requireNonNull(encoded, "encoded");
        if (encoded.length == 0 || encoded.length > MAX_BYTES) {
            throw new IOException("descriptor exceeds the supported bound");
        }

        try (var input = new DataInputStream(new ByteArrayInputStream(encoded))) {
            if (input.readInt() != MAGIC || input.readUnsignedByte() != VERSION) {
                throw new IOException("unsupported descriptor version");
            }

            var nodeId = readString(input);
            var publicKey = readBytes(input, MAX_PUBLIC_KEY_BYTES);
            var issuedAt = Instant.ofEpochSecond(input.readLong());
            var expiresAt = Instant.ofEpochSecond(input.readLong());
            if (!expiresAt.isAfter(issuedAt)) {
                throw new IOException("descriptor validity interval is empty");
            }

            var count = input.readUnsignedShort();
            if (count > MAX_CANDIDATES) {
                throw new IOException("too many candidates");
            }

            var candidates = new ArrayList<Candidate>(count);
            for (var index = 0; index < count; index++) {
                candidates.add(readCandidate(input));
            }
            var signature = readBytes(input, MAX_SIGNATURE_BYTES);
            if (input.available() != 0) {
                throw new IOException("trailing descriptor bytes");
            }

            var normalized = normalize(candidates);
            if (normalized.size() != candidates.size()) {
                throw new IOException("duplicate candidates are not canonical");
            }

            return new CandidateDescriptor(nodeId, publicKey, issuedAt, expiresAt, normalized, signature);
        } catch (EOFException | DateTimeException exception) {
            throw new IOException("truncated or invalid descriptor", exception);
        }
    }

    // endregion

    // region Public methods

    /**
     * Returns the complete canonical descriptor bytes.
     *
     * @return a fresh encoded byte array
     */
    public byte[] encoded() {
        try {
            var bytes = new ByteArrayOutputStream(canonicalBytes.length + LENGTH_PREFIX_BYTES + signature.length);
            bytes.write(canonicalBytes);
            try (var output = new DataOutputStream(bytes)) {
                output.writeShort(signature.length);
                output.write(signature);
            }
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new AssertionError("byte array output cannot fail", impossible);
        }
    }

    /**
     * Verifies the descriptor signature and node-ID/public-key binding.
     *
     * @return {@code true} only when the signature and binding are valid
     * @throws GeneralSecurityException if key parsing or signature verification fails
     */
    public boolean verify() throws GeneralSecurityException {
        return NodeIdentity.deriveNodeId(publicKey).equals(nodeId) && NodeIdentity.verifySignature(publicKey, canonicalBytes, signature);
    }

    /**
     * Checks signature, node binding, and validity interval at a bounded clock-skew policy.
     *
     * @param now              local wall-clock instant used only for descriptor expiry
     * @param allowedClockSkew permitted issue-time skew; non-negative
     * @return {@code true} when the descriptor is authentic and currently valid
     * @throws GeneralSecurityException if signature verification fails
     * @throws IllegalArgumentException if the skew is negative
     */
    public boolean isValidAt(Instant now, Duration allowedClockSkew) throws GeneralSecurityException {
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(allowedClockSkew, "allowed clock skew");
        if (allowedClockSkew.isNegative()) {
            throw new IllegalArgumentException("clock skew must be non-negative");
        }

        return verify() && !now.isBefore(issuedAt.minus(allowedClockSkew)) && now.isBefore(expiresAt);
    }

    /**
     * Returns the signer node ID.
     *
     * @return signer node ID; safe to log
     */
    public String nodeId() {
        return nodeId;
    }

    /**
     * Returns a copy of the signer's public key bytes.
     *
     * @return X.509 public-key bytes
     */
    public byte[] publicKeyEncoded() {
        return publicKey.clone();
    }

    /**
     * Returns the inclusive issue instant.
     *
     * @return issue instant
     */
    public Instant issuedAt() {
        return issuedAt;
    }

    /**
     * Returns the exclusive expiry instant.
     *
     * @return expiry instant
     */
    public Instant expiresAt() {
        return expiresAt;
    }

    /**
     * Returns an immutable normalized candidate list.
     *
     * @return sorted, duplicate-free candidates
     */
    public List<Candidate> candidates() {
        return candidates;
    }

    // endregion

    // region Canonical form

    /**
     * Removes duplicates, keeping the first, and sorts into canonical order.
     *
     * @param values candidates
     * @return a mutable sorted list
     * @throws IllegalArgumentException when there are more than {@link #MAX_CANDIDATES}
     */
    private static List<Candidate> normalize(Collection<Candidate> values) {
        Objects.requireNonNull(values, "candidates");
        if (values.size() > MAX_CANDIDATES) {
            throw new IllegalArgumentException("too many candidates");
        }

        var unique = new LinkedHashMap<String, Candidate>();
        for (var candidate : values) {
            var checked = Objects.requireNonNull(candidate, "candidate");
            unique.putIfAbsent(candidateKey(checked), checked);
        }
        var result = new ArrayList<>(unique.values());
        result.sort(CANDIDATE_ORDER);
        return result;
    }

    /**
     * Returns the value two candidates share exactly when they are duplicates.
     *
     * @param candidate the candidate
     * @return type, hex address, port and priority joined by colons
     */
    private static String candidateKey(Candidate candidate) {
        return candidate.type().name() + ':' + HexFormat.of().formatHex(candidate.addressBytes()) + ':' + candidate.port() + ':' + candidate.priority();
    }

    // endregion

    // region Encoding

    /**
     * Encodes every signed field.
     *
     * @param nodeId     signer node ID
     * @param publicKey  signer public key
     * @param issuedAt   validity start
     * @param expiresAt  validity end
     * @param candidates normalized candidates
     * @return the unsigned canonical bytes
     * @throws IllegalArgumentException when a value exceeds its bound
     */
    private static byte[] encodeUnsigned(String nodeId, byte[] publicKey, Instant issuedAt, Instant expiresAt, List<Candidate> candidates) {
        var nodeIdBytes = nodeId.getBytes(StandardCharsets.UTF_8);
        if (nodeIdBytes.length > MAX_NODE_ID_BYTES || publicKey.length == 0 || publicKey.length > MAX_PUBLIC_KEY_BYTES || !expiresAt.isAfter(issuedAt)
                || candidates.size() > MAX_CANDIDATES) {
            throw new IllegalArgumentException("descriptor exceeds a supported bound");
        }

        try {
            var bytes = new ByteArrayOutputStream();
            try (var output = new DataOutputStream(bytes)) {
                output.writeInt(MAGIC);
                output.writeByte(VERSION);
                writeBytes(output, nodeIdBytes);
                writeBytes(output, publicKey);
                output.writeLong(issuedAt.getEpochSecond());
                output.writeLong(expiresAt.getEpochSecond());
                output.writeShort(candidates.size());
                for (var candidate : candidates) {
                    output.writeByte(candidate.type().ordinal());
                    writeBytes(output, candidate.addressBytes());
                    output.writeShort(candidate.port());
                    output.writeInt(candidate.priority());
                }
            }
            if (bytes.size() > MAX_BYTES) {
                throw new IllegalArgumentException("descriptor exceeds the supported bound");
            }

            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new AssertionError("byte array output cannot fail", impossible);
        }
    }

    /**
     * Writes a field with its 16-bit length prefix.
     *
     * @param output the stream
     * @param value  the field
     * @throws IOException when the stream fails
     */
    private static void writeBytes(DataOutputStream output, byte[] value) throws IOException {
        if (value.length > MAX_FIELD_BYTES) {
            throw new IllegalArgumentException("field exceeds encoding bound");
        }

        output.writeShort(value.length);
        output.write(value);
    }

    // endregion

    // region Decoding

    /**
     * Reads one candidate entry.
     *
     * @param input the stream
     * @return the candidate
     * @throws IOException when the entry is truncated or invalid
     */
    private static Candidate readCandidate(DataInputStream input) throws IOException {
        var typeCode = input.readUnsignedByte();
        var types = CandidateType.values();
        if (typeCode >= types.length) {
            throw new IOException("unknown candidate type");
        }

        var addressBytes = readBytes(input, IPV6_BYTES);
        if (addressBytes.length != IPV4_BYTES && addressBytes.length != IPV6_BYTES) {
            throw new IOException("candidate address must be IPv4 or IPv6");
        }

        var port = input.readUnsignedShort();
        if (port == 0) {
            throw new IOException("candidate port is zero");
        }

        var priority = input.readInt();
        if (priority < 0) {
            throw new IOException("candidate priority is negative");
        }

        return new Candidate(types[typeCode], InetAddress.getByAddress(addressBytes), port, priority);
    }

    /**
     * Reads a length-prefixed, non-empty field.
     *
     * @param input the stream
     * @param max   the longest accepted field
     * @return the field
     * @throws IOException when the length is zero, too long, or beyond the remaining input
     */
    private static byte[] readBytes(DataInputStream input, int max) throws IOException {
        var length = input.readUnsignedShort();
        if (length == 0 || length > max || length > input.available()) {
            throw new IOException("invalid bounded field length");
        }

        return input.readNBytes(length);
    }

    /**
     * Reads the node ID field.
     *
     * @param input the stream
     * @return the decoded node ID
     * @throws IOException when the field is invalid
     */
    private static String readString(DataInputStream input) throws IOException {
        return new String(readBytes(input, MAX_NODE_ID_BYTES), StandardCharsets.UTF_8);
    }

    // endregion
}
