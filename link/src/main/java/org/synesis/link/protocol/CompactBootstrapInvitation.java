package org.synesis.link.protocol;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.synesis.link.candidate.Candidate;
import org.synesis.link.identity.NodeIdentity;

/**
 * A compact, signed, one-way first-contact invitation.
 *
 * <p>The only wire revision is the minimized {@code SLB3} layout. It intentionally carries a few endpoint hints instead
 * of a complete {@link org.synesis.link.candidate.CandidateDescriptor}. One hint is not enough: the inviter cannot
 * know which of its addresses the joiner's network reaches. The inviter's compact Ed25519 public key and signature
 * remain pre-contact trust material: the existing Link handshake authenticates the key supplied by the invitation, so
 * learning an arbitrary key from the peer would be TOFU. Complete candidate state is exchanged after control readiness
 * over the bounded application stream.
 *
 * <p>The binary representation is canonical and bounded. Its URI is suitable for copy and paste, but its endpoints are
 * only signed routing hints; they do not prove reachability or promise NAT traversal.
 *
 * @since 1.0
 */
public final class CompactBootstrapInvitation {

    // region Constants

    /**
     * Maximum number of endpoint hints one invitation carries.
     */
    public static final int MAX_ENDPOINTS = CompactEndpoints.MAX;

    /**
     * Maximum compact invitation URI length accepted by the parser.
     */
    public static final int MAX_LINK_CHARS = 512;

    /**
     * Size of the minimized single-use admission capability.
     */
    public static final int MINIMIZED_CAPABILITY_BYTES = 12;

    /**
     * Maximum compact invitation lifetime.
     */
    public static final Duration MAX_LIFETIME = Duration.ofMinutes(10);

    /**
     * Clock skew tolerated when checking the issue time.
     */
    public static final Duration DEFAULT_CLOCK_SKEW = Duration.ofMinutes(2);

    /**
     * Size of an Ed25519 signature.
     */
    private static final int SIGNATURE_BYTES = 64;

    /**
     * Size of a raw Ed25519 public key.
     */
    private static final int RAW_PUBLIC_KEY_BYTES = 32;

    /**
     * Maximum compact invitation payload in bytes: every endpoint an IPv6 address.
     */
    static final int MAX_BYTES = Short.BYTES + Integer.BYTES + Short.BYTES + MINIMIZED_CAPABILITY_BYTES + RAW_PUBLIC_KEY_BYTES + Byte.BYTES
            + MAX_ENDPOINTS * CompactEndpoints.MAX_ENCODED_BYTES_EACH + SIGNATURE_BYTES;

    /**
     * The latest issue or expiry second, which the wire carries as an unsigned 32-bit number.
     */
    private static final long MAX_EPOCH_SECONDS = 0xFFFF_FFFFL;

    /**
     * The fixed X.509 prefix in front of every raw Ed25519 public key.
     */
    private static final byte[] ED25519_SPKI_PREFIX = HexFormat.of().parseHex("302a300506032b6570032100");

    /**
     * Domain separator of the session ID digest.
     */
    private static final byte[] MINIMIZED_SESSION_DOMAIN = "synesis-link/SLB3/session".getBytes(StandardCharsets.US_ASCII);

    /**
     * The URI host of an invitation link.
     */
    private static final String HOST = "join";

    /**
     * The path prefix of the current invitation revision.
     */
    private static final String PATH_PREFIX = "SLB3-";

    /**
     * The full prefix of an invitation link.
     */
    private static final String PREFIX = "synesis://" + HOST + "/" + PATH_PREFIX;

    // endregion

    // region Fields

    /**
     * The Link protocol version, always v1 in SLB3.
     */
    private final ProtocolVersion protocolVersion;

    /**
     * Inclusive issue instant, in whole seconds.
     */
    private final Instant issuedAt;

    /**
     * Exclusive expiry instant, in whole seconds.
     */
    private final Instant expiresAt;

    /**
     * The single-use admission capability.
     */
    private final byte[] capability;

    /**
     * The inviter's raw Ed25519 public key.
     */
    private final byte[] hostPublicKey;

    /**
     * Endpoint hints in preference order.
     */
    private final List<Candidate> endpoints;

    /**
     * The canonical encoding of every signed field.
     */
    private final byte[] unsigned;

    /**
     * The inviter's signature over {@link #unsigned}.
     */
    private final byte[] signature;

    /**
     * The session ID derived from key, capability and interval.
     */
    private final UUID sessionId;

    // endregion

    // region Constructors

    /**
     * Creates and validates an invitation.
     *
     * @param protocolVersion Link protocol version
     * @param issuedAt        issue instant in whole seconds
     * @param expiresAt       expiry instant in whole seconds
     * @param capability      12-byte capability
     * @param hostPublicKey   32-byte raw public key
     * @param endpoints       endpoint hints
     * @param signature       64-byte signature
     * @throws IllegalArgumentException when a field breaks a bound
     */
    private CompactBootstrapInvitation(ProtocolVersion protocolVersion, Instant issuedAt, Instant expiresAt, byte[] capability, byte[] hostPublicKey, List<Candidate> endpoints,
            byte[] signature) {
        this.protocolVersion = Objects.requireNonNull(protocolVersion, "protocol version");
        this.issuedAt = Objects.requireNonNull(issuedAt, "issued at");
        this.expiresAt = Objects.requireNonNull(expiresAt, "expires at");
        validateInterval(issuedAt, expiresAt);
        this.capability = copyMinimizedCapability(capability);
        this.hostPublicKey = copyCompactPublicKey(hostPublicKey);
        this.endpoints = CompactEndpoints.validate(endpoints);
        this.unsigned = encodeUnsigned();
        this.signature = Objects.requireNonNull(signature, "signature").clone();
        if (this.signature.length != SIGNATURE_BYTES) {
            throw new IllegalArgumentException("compact invitation signature must contain 64 bytes");
        }

        this.sessionId = sessionIdForMinimizedKey(this.hostPublicKey, this.capability, this.issuedAt, this.expiresAt);
    }

    // endregion

    // region Factories

    /**
     * Creates and signs the minimized SLB3 invitation.
     *
     * <p>SLB3 is fixed to Link protocol v1. Its URI revision supplies the wire version, each endpoint states its own
     * address width, and the lifetime is encoded as a bounded unsigned second count. The 96-bit capability remains a
     * random online-admission guard; it is not a project credential or a replacement for the host signature.
     *
     * @param host       durable inviter identity
     * @param version    Link protocol version; only v1 is representable in SLB3
     * @param issuedAt   inclusive issue instant
     * @param expiresAt  exclusive expiry instant; no later than ten minutes after issue
     * @param capability fresh 96-bit single-use capability
     * @param endpoints  one to {@link #MAX_ENDPOINTS} distinct non-relay UDP endpoint hints, in the order the joiner
     *                   should prefer them
     * @return canonical signed minimized invitation
     * @throws GeneralSecurityException if signing fails
     * @throws IllegalArgumentException if a field exceeds the minimized bounds
     */
    public static CompactBootstrapInvitation createMinimized(NodeIdentity host, ProtocolVersion version, Instant issuedAt, Instant expiresAt, byte[] capability,
            List<Candidate> endpoints) throws GeneralSecurityException {
        Objects.requireNonNull(host, "host identity");
        if (!ProtocolVersion.V1.equals(version)) {
            throw new IllegalArgumentException("SLB3 supports only Link protocol v1");
        }

        var compactKey = compactPublicKey(host.publicKeyEncoded());
        var unsigned = new CompactBootstrapInvitation(version, issuedAt.truncatedTo(ChronoUnit.SECONDS), expiresAt.truncatedTo(ChronoUnit.SECONDS), capability, compactKey,
                endpoints, new byte[SIGNATURE_BYTES]);
        return new CompactBootstrapInvitation(version, unsigned.issuedAt, unsigned.expiresAt, unsigned.capability, compactKey, endpoints, host.sign(unsigned.unsigned));
    }

    /**
     * Parses a compact copyable join URI.
     *
     * @param link compact join URI
     * @return decoded invitation requiring signature and time verification
     * @throws IOException if the URI or payload is malformed or oversized
     */
    public static CompactBootstrapInvitation fromShareLink(String link) throws IOException {
        Objects.requireNonNull(link, "compact invitation link");
        return ShareLinks.parse(link, HOST, PATH_PREFIX, MAX_LINK_CHARS, "compact invitation", "unsupported compact invitation link format",
                CompactBootstrapInvitation::decodeMinimized);
    }

    /**
     * Checks whether a URI selects the compact bootstrap revision.
     *
     * @param link candidate URI
     * @return {@code true} for the strict SLB3 join prefix
     */
    public static boolean isShareLink(String link) {
        return link != null && link.startsWith(PREFIX);
    }

    /**
     * Selects the endpoint hints for compact first contact, most promising first.
     *
     * <p>Every kind of candidate is represented before any kind is repeated, so a machine with more addresses than fit
     * still offers a LAN address beside its public ones: which one works depends on the joiner's network, which the
     * inviter cannot see.
     *
     * @param candidates complete local candidate collection
     * @return one to {@link #MAX_ENDPOINTS} distinct endpoint hints in preference order
     * @throws IllegalArgumentException if no usable endpoint exists
     */
    public static List<Candidate> selectEndpoints(Collection<Candidate> candidates) {
        return CompactEndpoints.select(candidates);
    }

    /**
     * Derives the session identifier used by the minimized admission path.
     *
     * @param hostPublicKey canonical X.509 host public key
     * @param capability    minimized 96-bit admission capability
     * @param issuedAt      issue instant
     * @param expiresAt     expiry instant
     * @return deterministic minimized session identifier
     */
    public static UUID sessionIdForMinimized(byte[] hostPublicKey, byte[] capability, Instant issuedAt, Instant expiresAt) {
        Objects.requireNonNull(hostPublicKey, "host public key");
        Objects.requireNonNull(capability, "capability");
        Objects.requireNonNull(issuedAt, "issued at");
        Objects.requireNonNull(expiresAt, "expires at");
        var canonicalIssuedAt = issuedAt.truncatedTo(ChronoUnit.SECONDS);
        var canonicalExpiresAt = expiresAt.truncatedTo(ChronoUnit.SECONDS);
        validateInterval(canonicalIssuedAt, canonicalExpiresAt);
        var compactCapability = copyMinimizedCapability(capability);
        var compactKey = compactPublicKey(hostPublicKey);
        return sessionIdForMinimizedKey(compactKey, compactCapability, canonicalIssuedAt, canonicalExpiresAt);
    }

    // endregion

    // region Public methods

    /**
     * Checks the inviter signature, identity binding, and validity interval.
     *
     * @param now              local wall-clock instant
     * @param allowedClockSkew tolerated issue-time skew
     * @return true only for a currently authentic invitation
     * @throws GeneralSecurityException if key parsing or signature verification fails
     * @throws IllegalArgumentException if the skew is negative
     */
    public boolean verifyAt(Instant now, Duration allowedClockSkew) throws GeneralSecurityException {
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(allowedClockSkew, "allowed clock skew");
        if (allowedClockSkew.isNegative()) {
            throw new IllegalArgumentException("clock skew must be non-negative");
        }

        if (now.isBefore(issuedAt.minus(allowedClockSkew)) || !now.isBefore(expiresAt)) {
            return false;
        }

        var publicKey = publicKeyEncoded();
        return NodeIdentity.verifySignature(publicKey, unsigned, signature) && NodeIdentity.deriveNodeId(publicKey).equals(hostNodeId());
    }

    /**
     * Returns the canonical compact URI.
     *
     * @return copyable signed compact invitation
     */
    public String shareLink() {
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(encoded());
    }

    /**
     * Returns complete canonical invitation bytes.
     *
     * @return a fresh encoded payload
     */
    public byte[] encoded() {
        return ByteBuffer.allocate(unsigned.length + signature.length).put(unsigned).put(signature).array();
    }

    /**
     * Returns the negotiated Link protocol version.
     *
     * @return protocol version
     */
    public ProtocolVersion protocolVersion() {
        return protocolVersion;
    }

    /**
     * Returns the derived session identifier bound to this invitation.
     *
     * @return deterministic invitation session identifier
     */
    public UUID sessionId() {
        return sessionId;
    }

    /**
     * Returns the issue instant.
     *
     * @return inclusive issue instant
     */
    public Instant issuedAt() {
        return issuedAt;
    }

    /**
     * Returns the expiry instant.
     *
     * @return exclusive expiry instant
     */
    public Instant expiresAt() {
        return expiresAt;
    }

    /**
     * Returns a copy of the single-use capability.
     *
     * @return admission capability bytes
     */
    public byte[] capability() {
        return capability.clone();
    }

    /**
     * Returns the durable inviter node ID derived from the compact public key.
     *
     * @return inviter node ID
     */
    public String hostNodeId() {
        return NodeIdentity.deriveNodeId(publicKeyEncoded());
    }

    /**
     * Returns the inviter's canonical X.509 public-key encoding.
     *
     * @return public-key bytes
     */
    public byte[] publicKeyEncoded() {
        return ByteBuffer.allocate(ED25519_SPKI_PREFIX.length + RAW_PUBLIC_KEY_BYTES).put(ED25519_SPKI_PREFIX).put(hostPublicKey).array();
    }

    /**
     * Returns the signed endpoint hints in the inviter's preference order.
     *
     * @return immutable list of one to {@link #MAX_ENDPOINTS} endpoints
     */
    public List<Candidate> endpoints() {
        return endpoints;
    }

    // endregion

    // region Package-private

    /**
     * Decodes a bounded canonical SLB3 invitation without trusting its signature.
     *
     * <p>The payload has no inner magic: the URI prefix selects this parser. It starts with the two-byte
     * {@link LinkCompatibility#CURRENT compatibility number}, which never moves, so a build with another number refuses
     * the invitation before reading any of the rest. After it come the fixed fields, an endpoint count, then for each
     * endpoint its address width (4 or 16), address, and port, then the signature. Any layout change raises the
     * compatibility number.
     *
     * @param encoded complete minimized invitation bytes
     * @return decoded invitation requiring {@link #verifyAt(Instant, Duration)} before use
     * @throws IncompatibleVersionException if the invitation carries another compatibility number
     * @throws IOException                  if framing, bounds, or canonical values are invalid
     */
    static CompactBootstrapInvitation decodeMinimized(byte[] encoded) throws IOException {
        Objects.requireNonNull(encoded, "minimized compact invitation");
        if (encoded.length > MAX_BYTES) {
            throw new IOException("invalid minimized compact invitation length");
        }

        IncompatibleVersionException.requireCurrent(encoded, "invitation");
        try (var input = new DataInputStream(new ByteArrayInputStream(encoded))) {
            // Skips the compatibility number checked above
            input.readUnsignedShort();
            var issued = Instant.ofEpochSecond(Integer.toUnsignedLong(input.readInt()));
            var lifetimeSeconds = input.readUnsignedShort();
            if (lifetimeSeconds == 0 || lifetimeSeconds > MAX_LIFETIME.toSeconds()) {
                throw new IOException("invalid minimized compact invitation lifetime");
            }

            var capability = readFixed(input, MINIMIZED_CAPABILITY_BYTES);
            var publicKey = readFixed(input, RAW_PUBLIC_KEY_BYTES);
            var endpoints = CompactEndpoints.read(input);
            var signature = readFixed(input, SIGNATURE_BYTES);
            if (input.available() != 0) {
                throw new IOException("trailing minimized compact invitation bytes");
            }

            var value = new CompactBootstrapInvitation(ProtocolVersion.V1, issued, issued.plusSeconds(lifetimeSeconds), capability, publicKey, endpoints, signature);
            CodecSupport.requireCanonical(encoded, value.encoded(), "non-canonical minimized compact invitation");
            return value;
        } catch (EOFException | IllegalArgumentException | DateTimeException exception) {
            throw new IOException("malformed minimized compact invitation", exception);
        }
    }

    // endregion

    // region Private helpers

    /**
     * Derives the session ID from the first 16 bytes of a domain-separated digest.
     *
     * @param compactKey raw public key
     * @param capability capability
     * @param issuedAt   issue instant
     * @param expiresAt  expiry instant
     * @return the session ID
     */
    private static UUID sessionIdForMinimizedKey(byte[] compactKey, byte[] capability, Instant issuedAt, Instant expiresAt) {
        var digest = CodecSupport.sha256(MINIMIZED_SESSION_DOMAIN, compactKey, capability, longBytes(issuedAt.getEpochSecond()), longBytes(expiresAt.getEpochSecond()));
        var buffer = ByteBuffer.wrap(digest);
        return new UUID(buffer.getLong(), buffer.getLong());
    }

    /**
     * Strips the X.509 prefix from an Ed25519 public key.
     *
     * @param encoded the X.509 encoding
     * @return the raw key
     * @throws IllegalArgumentException when it is not an Ed25519 key
     */
    private static byte[] compactPublicKey(byte[] encoded) {
        if (encoded == null || encoded.length != ED25519_SPKI_PREFIX.length + RAW_PUBLIC_KEY_BYTES
                || !Arrays.equals(ED25519_SPKI_PREFIX, Arrays.copyOf(encoded, ED25519_SPKI_PREFIX.length))) {
            throw new IllegalArgumentException("unsupported Ed25519 public-key encoding");
        }

        return Arrays.copyOfRange(encoded, ED25519_SPKI_PREFIX.length, encoded.length);
    }

    /**
     * Copies a raw public key.
     *
     * @param value the key
     * @return a copy
     * @throws IllegalArgumentException when it is not 32 bytes
     */
    private static byte[] copyCompactPublicKey(byte[] value) {
        if (value == null || value.length != RAW_PUBLIC_KEY_BYTES) {
            throw new IllegalArgumentException("compact public key must contain 32 bytes");
        }

        return value.clone();
    }

    /**
     * Copies a capability.
     *
     * @param value the capability
     * @return a copy
     * @throws IllegalArgumentException when it is not 12 bytes
     */
    private static byte[] copyMinimizedCapability(byte[] value) {
        if (value == null || value.length != MINIMIZED_CAPABILITY_BYTES) {
            throw new IllegalArgumentException("minimized capability must contain 12 bytes");
        }

        return value.clone();
    }

    /**
     * Checks that the interval is non-empty, at most {@link #MAX_LIFETIME}, and representable on the wire.
     *
     * @param issuedAt  issue instant
     * @param expiresAt expiry instant
     * @throws IllegalArgumentException when it is not
     */
    private static void validateInterval(Instant issuedAt, Instant expiresAt) {
        if (!expiresAt.isAfter(issuedAt)) {
            throw new IllegalArgumentException("compact invitation interval is empty");
        }

        // Expiry after issue implies a non-negative expiry and an issue second within the wire maximum
        if (Duration.between(issuedAt, expiresAt).compareTo(MAX_LIFETIME) > 0 || issuedAt.getEpochSecond() < 0 || expiresAt.getEpochSecond() > MAX_EPOCH_SECONDS) {
            throw new IllegalArgumentException("compact invitation interval exceeds supported bound");
        }
    }

    /**
     * Encodes every signed field.
     *
     * @return the unsigned bytes
     */
    private byte[] encodeUnsigned() {
        try {
            var bytes = new ByteArrayOutputStream();
            try (var output = new DataOutputStream(bytes)) {
                output.writeShort(LinkCompatibility.CURRENT);
                output.writeInt((int) issuedAt.getEpochSecond());
                output.writeShort(Math.toIntExact(Duration.between(issuedAt, expiresAt).getSeconds()));
                output.write(capability);
                output.write(hostPublicKey);
                CompactEndpoints.write(output, endpoints);
            }
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new AssertionError("byte array output cannot fail", impossible);
        }
    }

    /**
     * Reads a fixed-length field.
     *
     * @param input  the stream
     * @param length the field length
     * @return the field
     * @throws IOException when fewer bytes remain
     */
    private static byte[] readFixed(DataInputStream input, int length) throws IOException {
        if (length > input.available()) {
            throw new IOException("truncated compact invitation field");
        }

        return input.readNBytes(length);
    }

    /**
     * Encodes a long as eight big-endian bytes.
     *
     * @param value the value
     * @return the bytes
     */
    private static byte[] longBytes(long value) {
        return ByteBuffer.allocate(Long.BYTES).putLong(value).array();
    }

    // endregion
}
