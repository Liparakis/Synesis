package org.synesis.link.overlay;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.synesis.link.identity.NodeIdentity;

/**
 * Bounded signed `SLK1` key agreement and pairwise E2E session support.
 *
 * <p>The records are designed to travel through authorized physical peers. Only the origin and destination retain the
 * ephemeral private keys and the derived session key. Both records are signed by their sender's member key over every
 * field, and the response binds the hash of the exact INIT it answers, so neither can be replayed into another
 * exchange. Each direction gets its own key and nonce prefix.
 */
public final class OverlayKeyAgreement {

    // region Constants

    /**
     * Maximum encoded key-agreement record size.
     */
    static final int MAX_BYTES = 1_024;

    /**
     * Maximum E2E replay-window width.
     */
    static final int REPLAY_WINDOW = 64;

    /**
     * Source of key-agreement nonces, shared because a {@link SecureRandom} is thread-safe and costly to seed.
     */
    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * The format marker, ASCII {@code SLK1}.
     */
    private static final int MAGIC = 0x534C4B31;

    /**
     * The only supported format version.
     */
    private static final int VERSION = 1;

    /**
     * Record kind of the initiator's INIT.
     */
    private static final int INIT = 0;

    /**
     * Record kind of the responder's RESPONSE.
     */
    private static final int RESPONSE = 1;

    /**
     * Size of a SHA-256 transcript hash.
     */
    private static final int TRANSCRIPT_HASH_BYTES = 32;

    /**
     * Size of a ChaCha20-Poly1305 key.
     */
    private static final int KEY_BYTES = 32;

    /**
     * Size of a direction's nonce prefix; the sequence fills the rest of the AEAD nonce.
     */
    private static final int NONCE_PREFIX_BYTES = OverlayCodecSupport.AEAD_NONCE_BYTES - Long.BYTES;

    /**
     * The key agreement algorithm.
     */
    private static final String X25519 = "X25519";

    /**
     * HKDF context of the session keys.
     */
    private static final byte[] E2E_INFO = "synesis-e2e-v1".getBytes(StandardCharsets.US_ASCII);

    /**
     * HKDF context of the nonce prefixes.
     */
    private static final byte[] NONCE_INFO = "synesis-nonce-v1".getBytes(StandardCharsets.US_ASCII);

    /**
     * HKDF label of the origin-to-destination direction.
     */
    private static final byte[] ORIGIN_TO_DESTINATION = "origin-to-destination".getBytes(StandardCharsets.US_ASCII);

    /**
     * HKDF label of the destination-to-origin direction.
     */
    private static final byte[] DESTINATION_TO_ORIGIN = "destination-to-origin".getBytes(StandardCharsets.US_ASCII);

    // endregion

    // region Constructors

    /**
     * Not instantiable: the class holds static operations and the record types.
     */
    private OverlayKeyAgreement() {
    }

    // endregion

    // region Public methods

    /**
     * Starts one signed E2E key agreement.
     *
     * @param projectId          project namespace
     * @param destinationNodeId  expected destination node ID
     * @param sessionId          fresh E2E session ID
     * @param membershipRevision accepted membership revision
     * @param origin             durable origin identity
     * @return initiator state containing the signed INIT record
     * @throws GeneralSecurityException if key generation or signing fails
     */
    public static Initiator start(UUID projectId, String destinationNodeId, UUID sessionId, long membershipRevision, NodeIdentity origin) throws GeneralSecurityException {
        Objects.requireNonNull(projectId, "project ID");
        OverlayCodecSupport.requireNodeId(destinationNodeId);
        Objects.requireNonNull(sessionId, "session ID");
        if (membershipRevision <= 0) {
            throw new IllegalArgumentException("membership revision must be positive");
        }

        Objects.requireNonNull(origin, "origin identity");
        var ephemeral = KeyPairGenerator.getInstance(X25519).generateKeyPair();
        var nonce = randomBytes(OverlayCodecSupport.NONCE_BYTES);
        var unsignedRecord = InitRecord.unsigned(projectId, origin.nodeId(), destinationNodeId, sessionId, membershipRevision, nonce, OverlayCodecSupport.x25519PublicKeyBytes(ephemeral));
        return new Initiator(ephemeral.getPrivate(), InitRecord.signed(unsignedRecord, origin.sign(unsignedRecord.unsignedEncoded())));
    }

    /**
     * Creates and signs the responder record after validating the initiator.
     *
     * @param init        decoded initiator record
     * @param destination durable destination identity
     * @param membership  current verified membership snapshot
     * @return responder state containing the response and derived session
     * @throws GeneralSecurityException if validation, key generation, or signing fails
     */
    public static Responder respond(InitRecord init, NodeIdentity destination, OverlayMembershipSnapshot membership) throws GeneralSecurityException {
        Objects.requireNonNull(init, "init");
        Objects.requireNonNull(destination, "destination identity");
        init.verifyAgainst(membership);
        if (!destination.nodeId().equals(init.destinationNodeId())) {
            throw new GeneralSecurityException("destination identity mismatch");
        }

        var ephemeral = KeyPairGenerator.getInstance(X25519).generateKeyPair();
        var responseNonce = randomBytes(OverlayCodecSupport.NONCE_BYTES);
        var transcriptHash = OverlayCodecSupport.sha256(init.unsignedEncoded());
        var unsigned = ResponseRecord.unsigned(init, responseNonce, OverlayCodecSupport.x25519PublicKeyBytes(ephemeral), transcriptHash);
        var response = ResponseRecord.signed(unsigned, destination.sign(unsigned.unsignedEncoded()));
        var session = deriveSession(init, response, ephemeral.getPrivate(), init.ephemeralPublicKey(), false);
        return new Responder(response, session);
    }

    /**
     * Finishes the initiator side after validating a responder record.
     *
     * @param initiator  local initiator state
     * @param response   decoded responder record
     * @param membership current verified membership snapshot
     * @return derived E2E session
     * @throws GeneralSecurityException if validation or key derivation fails
     */
    public static E2eSession finish(Initiator initiator, ResponseRecord response, OverlayMembershipSnapshot membership) throws GeneralSecurityException {
        Objects.requireNonNull(initiator, "initiator");
        Objects.requireNonNull(response, "response");
        var init = initiator.init();
        init.verifyAgainst(membership);
        response.verifyAgainst(init, membership);
        return deriveSession(init, response, initiator.ephemeralPrivateKey, response.ephemeralPublicKey(), true);
    }

    // endregion

    // region Private helpers

    /**
     * Checks a membership snapshot is the verified, current one of the agreement and names both ends as members.
     *
     * @param projectId   the agreement's project
     * @param revision    the agreement's membership revision
     * @param origin      the origin
     * @param destination the destination
     * @param membership  the membership
     * @throws GeneralSecurityException when it is not
     */
    private static void validateMembership(UUID projectId, long revision, String origin, String destination, OverlayMembershipSnapshot membership) throws GeneralSecurityException {
        Objects.requireNonNull(membership, "membership");
        if (!membership.projectId().equals(projectId) || membership.revision() != revision || !membership.verify() || !membership.allows(origin) || !membership.allows(destination)
                || !membership.isUsableAt(Instant.now())) {
            throw new GeneralSecurityException("membership snapshot is not valid for key agreement");
        }
    }

    /**
     * Derives both directions' keys and nonce prefixes from the X25519 secret, bound to the whole exchange, and wipes
     * the intermediate secrets.
     *
     * @param init          the INIT
     * @param response      the RESPONSE
     * @param privateKey    this side's ephemeral private key
     * @param peerPublicKey the other side's ephemeral public key
     * @param initiatorSide whether this side is the origin
     * @return the session
     * @throws GeneralSecurityException when the agreement or derivation fails
     */
    private static E2eSession deriveSession(InitRecord init, ResponseRecord response, PrivateKey privateKey, byte[] peerPublicKey, boolean initiatorSide)
            throws GeneralSecurityException {
        var shared = OverlayCodecSupport.deriveSharedSecret(privateKey, peerPublicKey);
        var salt = OverlayCodecSupport.sha256(OverlayCodecSupport.concat(OverlayCodecSupport.OVERLAY_DOMAIN, OverlayCodecSupport.uuidBytes(init.projectId()),
                OverlayCodecSupport.uuidBytes(init.sessionId())));
        var info = OverlayCodecSupport.concat(E2E_INFO, OverlayCodecSupport.uuidBytes(init.projectId()), OverlayCodecSupport.nodeIdBytes(init.originNodeId()),
                OverlayCodecSupport.nodeIdBytes(init.destinationNodeId()), longBytes(init.membershipRevision()), init.initNonce(), response.responseNonce(), response.transcriptHash());
        var originToDestinationKey = OverlayCodecSupport.hkdf(shared, salt, OverlayCodecSupport.concat(info, ORIGIN_TO_DESTINATION), KEY_BYTES);
        var destinationToOriginKey = OverlayCodecSupport.hkdf(shared, salt, OverlayCodecSupport.concat(info, DESTINATION_TO_ORIGIN), KEY_BYTES);
        var originToDestinationNonce = OverlayCodecSupport.hkdf(shared, salt, OverlayCodecSupport.concat(NONCE_INFO, info, ORIGIN_TO_DESTINATION), NONCE_PREFIX_BYTES);
        var destinationToOriginNonce = OverlayCodecSupport.hkdf(shared, salt, OverlayCodecSupport.concat(NONCE_INFO, info, DESTINATION_TO_ORIGIN), NONCE_PREFIX_BYTES);
        var origin = init.originNodeId();
        var destination = init.destinationNodeId();
        try {
            return initiatorSide
                    ? new E2eSession(init.projectId(), init.sessionId(), origin, destination, destination, origin, originToDestinationKey, originToDestinationNonce,
                    destinationToOriginKey, destinationToOriginNonce)
                    : new E2eSession(init.projectId(), init.sessionId(), destination, origin, origin, destination, destinationToOriginKey, destinationToOriginNonce,
                    originToDestinationKey, originToDestinationNonce);
        } finally {
            // The session holds its own copies; these must not outlive the derivation
            for (var secret : List.of(shared, originToDestinationKey, destinationToOriginKey, originToDestinationNonce, destinationToOriginNonce)) {
                Arrays.fill(secret, (byte) 0);
            }
        }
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

    /**
     * Returns fresh random bytes.
     *
     * @param length how many
     * @return the bytes
     */
    private static byte[] randomBytes(int length) {
        var value = new byte[length];
        RANDOM.nextBytes(value);
        return value;
    }

    /**
     * Encodes a key-agreement record; without a signature it is the signed part.
     *
     * @param kind               {@link #INIT} or {@link #RESPONSE}
     * @param projectId          project namespace
     * @param originNodeId       origin
     * @param destinationNodeId  destination
     * @param sessionId          E2E session
     * @param membershipRevision membership revision
     * @param nonce              this record's nonce
     * @param ephemeral          this record's ephemeral public key
     * @param transcriptHash     the INIT hash of a RESPONSE, or {@code null}
     * @param signature          the signature, or {@code null} for the signed part
     * @return the encoding
     * @throws IllegalArgumentException when it exceeds {@link #MAX_BYTES}
     */
    private static byte[] encodeRecord(int kind, UUID projectId, String originNodeId, String destinationNodeId, UUID sessionId, long membershipRevision, byte[] nonce,
            byte[] ephemeral, byte[] transcriptHash, byte[] signature) {
        var record = OverlayCodecSupport.encode(output -> {
            output.writeInt(MAGIC);
            output.writeByte(VERSION);
            output.writeByte(kind);
            OverlayCodecSupport.writeUuid(output, projectId);
            output.write(OverlayCodecSupport.nodeIdBytes(originNodeId));
            output.write(OverlayCodecSupport.nodeIdBytes(destinationNodeId));
            OverlayCodecSupport.writeUuid(output, sessionId);
            output.writeLong(membershipRevision);
            output.write(nonce);
            output.write(ephemeral);
            if (transcriptHash != null) {
                output.write(transcriptHash);
            }
            if (signature != null) {
                output.writeShort(signature.length);
                output.write(signature);
            }
        });
        if (record.length > MAX_BYTES) {
            throw new IllegalArgumentException("key-agreement record exceeds supported bound");
        }

        return record;
    }

    /**
     * Copies a fixed-length field.
     *
     * @param value  the field
     * @param length the required length
     * @param field  the field name for messages
     * @return a copy
     * @throws IllegalArgumentException when the length differs
     */
    private static byte[] fixed(byte[] value, int length, String field) {
        Objects.requireNonNull(value, field);
        if (value.length != length) {
            throw new IllegalArgumentException(field + " must contain " + length + " bytes");
        }

        return value.clone();
    }

    /**
     * Reads a record header of the expected kind.
     *
     * @param input        the stream
     * @param expectedKind {@link #INIT} or {@link #RESPONSE}
     * @throws IOException when the magic, version or kind differ
     */
    private static void readHeader(DataInputStream input, int expectedKind) throws IOException {
        if (input.readInt() != MAGIC || input.readUnsignedByte() != VERSION || input.readUnsignedByte() != expectedKind) {
            throw new IOException("unsupported key-agreement record");
        }
    }

    /**
     * Reads a length-prefixed Ed25519 signature.
     *
     * @param input the stream
     * @return the signature
     * @throws IOException when the length is not 64 or beyond the remaining input
     */
    private static byte[] readSignature(DataInputStream input) throws IOException {
        var length = input.readUnsignedShort();
        if (length != OverlayCodecSupport.SIGNATURE_BYTES || length > input.available()) {
            throw new IOException("invalid key-agreement signature");
        }

        return input.readNBytes(length);
    }

    /**
     * Reads a node ID.
     *
     * @param input the stream
     * @return the node ID
     * @throws IOException when the stream ends
     */
    private static String readNodeId(DataInputStream input) throws IOException {
        return OverlayCodecSupport.nodeId(input.readNBytes(OverlayCodecSupport.NODE_ID_BYTES));
    }

    // endregion

    // region Nested types

    /**
     * Holds the initiator's ephemeral private key and signed INIT record.
     */
    public static final class Initiator {

        /**
         * The ephemeral private key, kept only by the initiator.
         */
        private final PrivateKey ephemeralPrivateKey;

        /**
         * The signed INIT.
         */
        private final InitRecord init;

        /**
         * Creates the state.
         *
         * @param ephemeralPrivateKey the ephemeral private key
         * @param init                the signed INIT
         */
        private Initiator(PrivateKey ephemeralPrivateKey, InitRecord init) {
            this.ephemeralPrivateKey = ephemeralPrivateKey;
            this.init = init;
        }

        /**
         * Returns the signed INIT record for forwarding.
         *
         * @return INIT record
         */
        public InitRecord init() {
            return init;
        }
    }

    /**
     * Holds the responder's signed RESPONSE record and derived session.
     */
    public static final class Responder {

        /**
         * The signed RESPONSE.
         */
        private final ResponseRecord response;

        /**
         * The derived session.
         */
        private final E2eSession session;

        /**
         * Creates the state.
         *
         * @param response the signed RESPONSE
         * @param session  the derived session
         */
        private Responder(ResponseRecord response, E2eSession session) {
            this.response = response;
            this.session = session;
        }

        /**
         * Returns the signed RESPONSE record for forwarding.
         *
         * @return response record
         */
        public ResponseRecord response() {
            return response;
        }

        /**
         * Returns the responder's derived E2E session.
         *
         * @return E2E session
         */
        public E2eSession session() {
            return session;
        }
    }

    /**
     * Signed `SLK1` initiator record.
     */
    public static final class InitRecord {

        /**
         * The project namespace.
         */
        private final UUID projectId;

        /**
         * The origin.
         */
        private final String originNodeId;

        /**
         * The destination.
         */
        private final String destinationNodeId;

        /**
         * The E2E session.
         */
        private final UUID sessionId;

        /**
         * The membership revision both ends must hold.
         */
        private final long membershipRevision;

        /**
         * The initiator's fresh nonce.
         */
        private final byte[] initNonce;

        /**
         * The initiator's raw X25519 ephemeral public key.
         */
        private final byte[] ephemeralPublicKey;

        /**
         * The origin's signature.
         */
        private final byte[] signature;

        /**
         * The bytes the signature covers.
         */
        private final byte[] unsignedBytes;

        /**
         * The complete encoding.
         */
        private final byte[] encoded;

        /**
         * Creates and bounds a record.
         *
         * @param projectId          project namespace
         * @param originNodeId       origin
         * @param destinationNodeId  destination
         * @param sessionId          E2E session
         * @param membershipRevision positive membership revision
         * @param initNonce          32-byte nonce
         * @param ephemeralPublicKey 32-byte public key
         * @param signature          64-byte signature
         * @throws IllegalArgumentException when a field breaks a bound
         */
        private InitRecord(UUID projectId, String originNodeId, String destinationNodeId, UUID sessionId, long membershipRevision, byte[] initNonce, byte[] ephemeralPublicKey,
                byte[] signature) {
            this.projectId = Objects.requireNonNull(projectId, "project ID");
            OverlayCodecSupport.requireNodeId(originNodeId);
            OverlayCodecSupport.requireNodeId(destinationNodeId);
            this.originNodeId = originNodeId;
            this.destinationNodeId = destinationNodeId;
            this.sessionId = Objects.requireNonNull(sessionId, "session ID");
            if (membershipRevision <= 0) {
                throw new IllegalArgumentException("membership revision must be positive");
            }

            this.membershipRevision = membershipRevision;
            this.initNonce = fixed(initNonce, OverlayCodecSupport.NONCE_BYTES, "init nonce");
            this.ephemeralPublicKey = fixed(ephemeralPublicKey, OverlayCodecSupport.X25519_PUBLIC_KEY_BYTES, "ephemeral public key");
            this.signature = fixed(signature, OverlayCodecSupport.SIGNATURE_BYTES, "signature");
            this.unsignedBytes = encodeRecord(INIT, projectId, originNodeId, destinationNodeId, sessionId, membershipRevision, this.initNonce, this.ephemeralPublicKey, null, null);
            this.encoded = encodeRecord(INIT, projectId, originNodeId, destinationNodeId, sessionId, membershipRevision, this.initNonce, this.ephemeralPublicKey, null, this.signature);
        }

        /**
         * Decodes a bounded INIT record.
         *
         * @param bytes encoded record
         * @return decoded record
         * @throws IOException if framing or bounds are invalid
         */
        public static InitRecord decode(byte[] bytes) throws IOException {
            Objects.requireNonNull(bytes, "bytes");
            if (bytes.length == 0 || bytes.length > MAX_BYTES) {
                throw new IOException("key-agreement record exceeds supported bound");
            }

            try (var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
                readHeader(input, INIT);
                var project = OverlayCodecSupport.readUuid(input);
                var origin = readNodeId(input);
                var destination = readNodeId(input);
                var session = OverlayCodecSupport.readUuid(input);
                var revision = input.readLong();
                var nonce = input.readNBytes(OverlayCodecSupport.NONCE_BYTES);
                var ephemeral = input.readNBytes(OverlayCodecSupport.X25519_PUBLIC_KEY_BYTES);
                var signature = readSignature(input);
                OverlayCodecSupport.requireNoTrailing(input);
                var result = new InitRecord(project, origin, destination, session, revision, nonce, ephemeral, signature);
                OverlayCodecSupport.requireCanonical(result.encoded, bytes, "non-canonical key-agreement INIT");
                return result;
            } catch (EOFException | IllegalArgumentException failure) {
                throw new IOException("malformed key-agreement INIT", failure);
            }
        }

        /**
         * Verifies this INIT against the accepted project membership.
         *
         * @param membership current verified membership
         * @throws GeneralSecurityException if the signature or membership binding is invalid
         */
        public void verifyAgainst(OverlayMembershipSnapshot membership) throws GeneralSecurityException {
            validateMembership(projectId, membershipRevision, originNodeId, destinationNodeId, membership);
            if (!membership.verifiedSignature(originNodeId, unsignedBytes, signature)) {
                throw new GeneralSecurityException("invalid key-agreement INIT signature");
            }
        }

        /**
         * Returns the exact bytes covered by the durable Ed25519 signature.
         *
         * @return unsigned canonical bytes
         */
        public byte[] unsignedEncoded() {
            return unsignedBytes.clone();
        }

        /**
         * Returns the complete encoded INIT record.
         *
         * @return encoded bytes
         */
        public byte[] encoded() {
            return encoded.clone();
        }

        /**
         * Returns the project ID.
         *
         * @return project ID
         */
        public UUID projectId() {
            return projectId;
        }

        /**
         * Returns the origin node ID.
         *
         * @return origin node ID
         */
        public String originNodeId() {
            return originNodeId;
        }

        /**
         * Returns the destination node ID.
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
         * Returns the membership revision used by this agreement.
         *
         * @return membership revision
         */
        public long membershipRevision() {
            return membershipRevision;
        }

        /**
         * Returns the initiator nonce.
         *
         * @return nonce copy
         */
        public byte[] initNonce() {
            return initNonce.clone();
        }

        /**
         * Returns the raw X25519 ephemeral public key.
         *
         * @return public key copy
         */
        public byte[] ephemeralPublicKey() {
            return ephemeralPublicKey.clone();
        }

        /**
         * Creates the record with a zero signature, for signing.
         *
         * @param projectId          project namespace
         * @param originNodeId       origin
         * @param destinationNodeId  destination
         * @param sessionId          E2E session
         * @param membershipRevision membership revision
         * @param nonce              the nonce
         * @param ephemeralPublicKey the ephemeral public key
         * @return the record to sign
         */
        private static InitRecord unsigned(UUID projectId, String originNodeId, String destinationNodeId, UUID sessionId, long membershipRevision, byte[] nonce,
                byte[] ephemeralPublicKey) {
            return new InitRecord(projectId, originNodeId, destinationNodeId, sessionId, membershipRevision, nonce, ephemeralPublicKey, new byte[OverlayCodecSupport.SIGNATURE_BYTES]);
        }

        /**
         * Returns the record with its signature.
         *
         * @param unsigned  the record to sign
         * @param signature the signature over its unsigned bytes
         * @return the signed record
         */
        private static InitRecord signed(InitRecord unsigned, byte[] signature) {
            return new InitRecord(unsigned.projectId, unsigned.originNodeId, unsigned.destinationNodeId, unsigned.sessionId, unsigned.membershipRevision, unsigned.initNonce,
                    unsigned.ephemeralPublicKey, signature);
        }
    }

    /**
     * Signed `SLK1` responder record.
     */
    public static final class ResponseRecord {

        /**
         * The project namespace.
         */
        private final UUID projectId;

        /**
         * The origin.
         */
        private final String originNodeId;

        /**
         * The destination, which signs this record.
         */
        private final String destinationNodeId;

        /**
         * The E2E session.
         */
        private final UUID sessionId;

        /**
         * The membership revision both ends must hold.
         */
        private final long membershipRevision;

        /**
         * The responder's fresh nonce.
         */
        private final byte[] responseNonce;

        /**
         * The responder's raw X25519 ephemeral public key.
         */
        private final byte[] ephemeralPublicKey;

        /**
         * The SHA-256 of the INIT's unsigned bytes.
         */
        private final byte[] transcriptHash;

        /**
         * The destination's signature.
         */
        private final byte[] signature;

        /**
         * The bytes the signature covers.
         */
        private final byte[] unsignedBytes;

        /**
         * The complete encoding.
         */
        private final byte[] encoded;

        /**
         * Creates and bounds a record.
         *
         * @param projectId          project namespace
         * @param originNodeId       origin
         * @param destinationNodeId  destination
         * @param sessionId          E2E session
         * @param membershipRevision positive membership revision
         * @param responseNonce      32-byte nonce
         * @param ephemeralPublicKey 32-byte public key
         * @param transcriptHash     32-byte INIT hash
         * @param signature          64-byte signature
         * @throws IllegalArgumentException when a field breaks a bound
         */
        private ResponseRecord(UUID projectId, String originNodeId, String destinationNodeId, UUID sessionId, long membershipRevision, byte[] responseNonce, byte[] ephemeralPublicKey,
                byte[] transcriptHash, byte[] signature) {
            this.projectId = Objects.requireNonNull(projectId, "project ID");
            OverlayCodecSupport.requireNodeId(originNodeId);
            OverlayCodecSupport.requireNodeId(destinationNodeId);
            this.originNodeId = originNodeId;
            this.destinationNodeId = destinationNodeId;
            this.sessionId = Objects.requireNonNull(sessionId, "session ID");
            if (membershipRevision <= 0) {
                throw new IllegalArgumentException("membership revision must be positive");
            }

            this.membershipRevision = membershipRevision;
            this.responseNonce = fixed(responseNonce, OverlayCodecSupport.NONCE_BYTES, "response nonce");
            this.ephemeralPublicKey = fixed(ephemeralPublicKey, OverlayCodecSupport.X25519_PUBLIC_KEY_BYTES, "ephemeral public key");
            this.transcriptHash = fixed(transcriptHash, TRANSCRIPT_HASH_BYTES, "transcript hash");
            this.signature = fixed(signature, OverlayCodecSupport.SIGNATURE_BYTES, "signature");
            this.unsignedBytes = encodeRecord(RESPONSE, projectId, originNodeId, destinationNodeId, sessionId, membershipRevision, this.responseNonce, this.ephemeralPublicKey,
                    this.transcriptHash, null);
            this.encoded = encodeRecord(RESPONSE, projectId, originNodeId, destinationNodeId, sessionId, membershipRevision, this.responseNonce, this.ephemeralPublicKey,
                    this.transcriptHash, this.signature);
        }

        /**
         * Decodes a bounded RESPONSE record.
         *
         * @param bytes encoded record
         * @return decoded record
         * @throws IOException if framing or bounds are invalid
         */
        public static ResponseRecord decode(byte[] bytes) throws IOException {
            Objects.requireNonNull(bytes, "bytes");
            if (bytes.length == 0 || bytes.length > MAX_BYTES) {
                throw new IOException("key-agreement record exceeds supported bound");
            }

            try (var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
                readHeader(input, RESPONSE);
                var project = OverlayCodecSupport.readUuid(input);
                var origin = readNodeId(input);
                var destination = readNodeId(input);
                var session = OverlayCodecSupport.readUuid(input);
                var revision = input.readLong();
                var nonce = input.readNBytes(OverlayCodecSupport.NONCE_BYTES);
                var ephemeral = input.readNBytes(OverlayCodecSupport.X25519_PUBLIC_KEY_BYTES);
                var transcript = input.readNBytes(TRANSCRIPT_HASH_BYTES);
                var signature = readSignature(input);
                OverlayCodecSupport.requireNoTrailing(input);
                var result = new ResponseRecord(project, origin, destination, session, revision, nonce, ephemeral, transcript, signature);
                OverlayCodecSupport.requireCanonical(result.encoded, bytes, "non-canonical key-agreement RESPONSE");
                return result;
            } catch (EOFException | IllegalArgumentException failure) {
                throw new IOException("malformed key-agreement RESPONSE", failure);
            }
        }

        /**
         * Verifies this response against its exact INIT and membership snapshot.
         *
         * @param init       original INIT record
         * @param membership current verified membership
         * @throws GeneralSecurityException if the response is not authentic
         */
        public void verifyAgainst(InitRecord init, OverlayMembershipSnapshot membership) throws GeneralSecurityException {
            Objects.requireNonNull(init, "init");
            Objects.requireNonNull(membership, "membership");
            if (!projectId.equals(init.projectId) || !originNodeId.equals(init.originNodeId) || !destinationNodeId.equals(init.destinationNodeId) || !sessionId.equals(init.sessionId)
                    || membershipRevision != init.membershipRevision || !Arrays.equals(transcriptHash, OverlayCodecSupport.sha256(init.unsignedEncoded()))) {
                throw new GeneralSecurityException("key-agreement response transcript mismatch");
            }

            validateMembership(projectId, membershipRevision, originNodeId, destinationNodeId, membership);
            if (!membership.verifiedSignature(destinationNodeId, unsignedBytes, signature)) {
                throw new GeneralSecurityException("invalid key-agreement response signature");
            }
        }

        /**
         * Returns the exact bytes covered by the destination signature.
         *
         * @return unsigned canonical bytes
         */
        public byte[] unsignedEncoded() {
            return unsignedBytes.clone();
        }

        /**
         * Returns the complete encoded response.
         *
         * @return encoded bytes
         */
        public byte[] encoded() {
            return encoded.clone();
        }

        /**
         * Returns the project ID.
         *
         * @return project ID
         */
        public UUID projectId() {
            return projectId;
        }

        /**
         * Returns the origin node ID.
         *
         * @return origin node ID
         */
        public String originNodeId() {
            return originNodeId;
        }

        /**
         * Returns the destination node ID.
         *
         * @return destination node ID
         */
        public String destinationNodeId() {
            return destinationNodeId;
        }

        /**
         * Returns the session ID.
         *
         * @return session ID
         */
        public UUID sessionId() {
            return sessionId;
        }

        /**
         * Returns the membership revision.
         *
         * @return revision
         */
        public long membershipRevision() {
            return membershipRevision;
        }

        /**
         * Returns the responder nonce.
         *
         * @return nonce copy
         */
        public byte[] responseNonce() {
            return responseNonce.clone();
        }

        /**
         * Returns the raw X25519 ephemeral public key.
         *
         * @return public key copy
         */
        public byte[] ephemeralPublicKey() {
            return ephemeralPublicKey.clone();
        }

        /**
         * Returns the INIT transcript hash.
         *
         * @return transcript hash copy
         */
        public byte[] transcriptHash() {
            return transcriptHash.clone();
        }

        /**
         * Creates the response to an INIT with a zero signature, for signing.
         *
         * @param init               the INIT
         * @param responseNonce      the nonce
         * @param ephemeralPublicKey the ephemeral public key
         * @param transcriptHash     the INIT hash
         * @return the record to sign
         */
        private static ResponseRecord unsigned(InitRecord init, byte[] responseNonce, byte[] ephemeralPublicKey, byte[] transcriptHash) {
            return new ResponseRecord(init.projectId, init.originNodeId, init.destinationNodeId, init.sessionId, init.membershipRevision, responseNonce, ephemeralPublicKey,
                    transcriptHash, new byte[OverlayCodecSupport.SIGNATURE_BYTES]);
        }

        /**
         * Returns the record with its signature.
         *
         * @param unsigned  the record to sign
         * @param signature the signature over its unsigned bytes
         * @return the signed record
         */
        private static ResponseRecord signed(ResponseRecord unsigned, byte[] signature) {
            return new ResponseRecord(unsigned.projectId, unsigned.originNodeId, unsigned.destinationNodeId, unsigned.sessionId, unsigned.membershipRevision, unsigned.responseNonce,
                    unsigned.ephemeralPublicKey, unsigned.transcriptHash, signature);
        }
    }

    /**
     * Pairwise authenticated E2E session derived from one `SLK1` exchange.
     *
     * <p>Every sequence is used once per direction: sending never reuses one, and receiving accepts each at most once
     * within the replay window. Closing erases the keys.
     */
    public static final class E2eSession implements AutoCloseable {

        /**
         * The project namespace.
         */
        private final UUID projectId;

        /**
         * The E2E session.
         */
        private final UUID sessionId;

        /**
         * The origin of envelopes this side sends.
         */
        private final String sendOriginNodeId;

        /**
         * The destination of envelopes this side sends.
         */
        private final String sendDestinationNodeId;

        /**
         * The origin of envelopes this side accepts.
         */
        private final String receiveOriginNodeId;

        /**
         * The destination of envelopes this side accepts.
         */
        private final String receiveDestinationNodeId;

        /**
         * The sending key.
         */
        private final byte[] sendKey;

        /**
         * The sending nonce prefix.
         */
        private final byte[] sendNoncePrefix;

        /**
         * The receiving key.
         */
        private final byte[] receiveKey;

        /**
         * The receiving nonce prefix.
         */
        private final byte[] receiveNoncePrefix;

        /**
         * Sequences already received.
         */
        private final ReplayWindow replay = new ReplayWindow();

        /**
         * The next sending sequence; negative once the space is used up.
         */
        private final AtomicLong nextSequence = new AtomicLong();

        /**
         * Whether {@link #close()} has run.
         */
        private boolean closed;

        /**
         * Creates the session from copies of the derived material.
         *
         * @param projectId                project namespace
         * @param sessionId                E2E session
         * @param sendOriginNodeId         origin of sent envelopes
         * @param sendDestinationNodeId    destination of sent envelopes
         * @param receiveOriginNodeId      origin of received envelopes
         * @param receiveDestinationNodeId destination of received envelopes
         * @param sendKey                  sending key
         * @param sendNoncePrefix          sending nonce prefix
         * @param receiveKey               receiving key
         * @param receiveNoncePrefix       receiving nonce prefix
         */
        private E2eSession(UUID projectId, UUID sessionId, String sendOriginNodeId, String sendDestinationNodeId, String receiveOriginNodeId, String receiveDestinationNodeId,
                byte[] sendKey, byte[] sendNoncePrefix, byte[] receiveKey, byte[] receiveNoncePrefix) {
            this.projectId = projectId;
            this.sessionId = sessionId;
            this.sendOriginNodeId = sendOriginNodeId;
            this.sendDestinationNodeId = sendDestinationNodeId;
            this.receiveOriginNodeId = receiveOriginNodeId;
            this.receiveDestinationNodeId = receiveDestinationNodeId;
            this.sendKey = sendKey.clone();
            this.sendNoncePrefix = sendNoncePrefix.clone();
            this.receiveKey = receiveKey.clone();
            this.receiveNoncePrefix = receiveNoncePrefix.clone();
        }

        /**
         * Encrypts one bounded logical message using the next session sequence.
         *
         * @param messageId logical message ID
         * @param plaintext bounded plaintext
         * @return immutable E2E envelope
         * @throws GeneralSecurityException if encryption fails or the sequence space is used up
         */
        public synchronized OverlayEnvelope encrypt(UUID messageId, byte[] plaintext) throws GeneralSecurityException {
            ensureOpen();
            var sequence = nextSequence.getAndIncrement();
            if (sequence < 0) {
                throw new GeneralSecurityException("E2E sequence exhausted");
            }

            return seal(messageId, sequence, plaintext);
        }

        /**
         * Encrypts one bounded logical message at an explicit sequence.
         *
         * @param messageId logical message ID
         * @param sequence  non-negative sequence number
         * @param plaintext bounded plaintext
         * @return immutable E2E envelope
         * @throws GeneralSecurityException if encryption fails or the sequence was already allocated
         */
        public synchronized OverlayEnvelope encrypt(UUID messageId, long sequence, byte[] plaintext) throws GeneralSecurityException {
            ensureOpen();
            requireSealable(messageId, sequence, plaintext);
            var next = nextSequence.get();
            if (next < 0 || sequence < next) {
                throw new GeneralSecurityException("E2E sequence was already allocated");
            }

            nextSequence.set(sequence == Long.MAX_VALUE ? Long.MIN_VALUE : sequence + 1);
            return seal(messageId, sequence, plaintext);
        }

        /**
         * Decrypts and replay-checks one envelope for this exact E2E session.
         *
         * @param envelope E2E envelope
         * @return plaintext
         * @throws GeneralSecurityException if the binding, replay window, or AEAD check fails
         */
        public synchronized byte[] decrypt(OverlayEnvelope envelope) throws GeneralSecurityException {
            ensureOpen();
            Objects.requireNonNull(envelope, "envelope");
            if (!projectId.equals(envelope.projectId()) || !receiveOriginNodeId.equals(envelope.originNodeId()) || !receiveDestinationNodeId.equals(envelope.destinationNodeId())
                    || !sessionId.equals(envelope.sessionId())) {
                throw new GeneralSecurityException("E2E envelope session binding mismatch");
            }

            if (!replay.isNew(envelope.sequence())) {
                throw new GeneralSecurityException("E2E replay rejected");
            }

            // Recorded only after authentication, so a forged envelope cannot use up a sequence
            var plaintext = OverlayCodecSupport.aeadDecrypt(receiveKey, nonce(receiveNoncePrefix, envelope.sequence()), envelope.associatedData(), envelope.ciphertext());
            replay.accept(envelope.sequence());
            return plaintext;
        }

        /**
         * Erases the derived session key and prevents further use.
         */
        @Override
        public synchronized void close() {
            Arrays.fill(sendKey, (byte) 0);
            Arrays.fill(sendNoncePrefix, (byte) 0);
            Arrays.fill(receiveKey, (byte) 0);
            Arrays.fill(receiveNoncePrefix, (byte) 0);
            closed = true;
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
         * Returns the AEAD nonce of a sequence: the direction's prefix, then the sequence.
         *
         * @param noncePrefix the prefix
         * @param sequence    the sequence
         * @return the nonce
         */
        private static byte[] nonce(byte[] noncePrefix, long sequence) {
            return ByteBuffer.allocate(OverlayCodecSupport.AEAD_NONCE_BYTES).put(noncePrefix).putLong(sequence).array();
        }

        /**
         * Checks the arguments of one seal.
         *
         * @param messageId the message ID
         * @param sequence  the sequence
         * @param plaintext the plaintext
         * @throws IllegalArgumentException when the sequence is negative or the plaintext too long
         */
        private static void requireSealable(UUID messageId, long sequence, byte[] plaintext) {
            Objects.requireNonNull(messageId, "message ID");
            Objects.requireNonNull(plaintext, "plaintext");
            if (sequence < 0 || plaintext.length > OverlayEnvelope.MAX_PLAINTEXT_BYTES) {
                throw new IllegalArgumentException("plaintext or sequence exceeds supported bound");
            }
        }

        /**
         * Encrypts at a sequence already allocated.
         *
         * @param messageId the message ID
         * @param sequence  the sequence
         * @param plaintext the plaintext
         * @return the envelope
         * @throws GeneralSecurityException when encryption fails
         */
        private OverlayEnvelope seal(UUID messageId, long sequence, byte[] plaintext) throws GeneralSecurityException {
            requireSealable(messageId, sequence, plaintext);
            var ciphertextLength = Math.addExact(plaintext.length, OverlayCodecSupport.AEAD_TAG_BYTES);
            var aad = OverlayEnvelope.associatedData(projectId, messageId, sendOriginNodeId, sendDestinationNodeId, sessionId, sequence, ciphertextLength);
            var ciphertext = OverlayCodecSupport.aeadEncrypt(sendKey, nonce(sendNoncePrefix, sequence), aad, plaintext);
            return OverlayEnvelope.sealed(projectId, messageId, sendOriginNodeId, sendDestinationNodeId, sessionId, sequence, ciphertext);
        }

        /**
         * Fails once the session is closed.
         *
         * @throws GeneralSecurityException when it is closed
         */
        private void ensureOpen() throws GeneralSecurityException {
            if (closed) {
                throw new GeneralSecurityException("E2E session is closed");
            }
        }
    }

    /**
     * A sliding window of the {@value #REPLAY_WINDOW} highest received sequences.
     */
    private static final class ReplayWindow {

        /**
         * The highest accepted sequence, or -1.
         */
        private long highest = -1;

        /**
         * Bit {@code n} is set when {@code highest - n} was accepted.
         */
        private long bits;

        /**
         * Returns whether a sequence has not been accepted and is inside the window.
         *
         * @param sequence the sequence
         * @return whether it may be accepted
         */
        private boolean isNew(long sequence) {
            if (sequence < 0) {
                return false;
            }

            if (highest < 0 || sequence > highest) {
                return true;
            }

            var distance = highest - sequence;
            return distance < REPLAY_WINDOW && (bits & (1L << distance)) == 0;
        }

        /**
         * Records an accepted sequence, sliding the window when it is the new highest.
         *
         * @param sequence the sequence
         */
        private void accept(long sequence) {
            if (highest >= 0 && sequence <= highest) {
                bits |= 1L << (highest - sequence);
                return;
            }

            var distance = highest < 0 ? REPLAY_WINDOW : sequence - highest;
            bits = distance >= REPLAY_WINDOW ? 1 : (bits << distance) | 1;
            highest = sequence;
        }
    }

    // endregion
}
