package org.synesis.link.protocol;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import org.synesis.link.SynesisLink;
import org.synesis.link.identity.NodeIdentity;

/**
 * Canonical, bounded data shared by both sides of an authenticated session.
 *
 * <p>The transcript is immutable. Its role-specific challenge is signed by a node proof, so a proof cannot be moved to
 * another session, role, ALPN, epoch, nonce, or identity pair without invalidating the signature. Both node IDs must
 * be derived from their public keys.
 *
 * @since 1.0
 */
public final class HandshakeTranscript {

    // region Constants

    /**
     * Maximum nonce size.
     */
    static final int MAX_NONCE_BYTES = 64;

    /**
     * Maximum invitation-capability size carried by a transcript.
     */
    static final int MAX_INVITATION_CAPABILITY_BYTES = 64;

    /**
     * Maximum encoded transcript size.
     */
    public static final int MAX_BYTES = 4_096;

    /**
     * The format marker, ASCII {@code SLT1}.
     */
    private static final int MAGIC = 0x534C5431;

    /**
     * Largest UTF-8 ALPN.
     */
    private static final int MAX_ALPN_BYTES = 64;

    /**
     * Largest UTF-8 node ID.
     */
    private static final int MAX_NODE_ID_BYTES = 128;

    /**
     * Largest encoded public key.
     */
    private static final int MAX_KEY_BYTES = 256;

    /**
     * The failure message of an invalid required field.
     */
    private static final String FIELD_MESSAGE = "invalid bounded transcript field";

    // endregion

    // region Fields

    /**
     * The negotiated protocol version.
     */
    private final ProtocolVersion version;

    /**
     * The negotiated application protocol.
     */
    private final String alpn;

    /**
     * The session ID.
     */
    private final UUID sessionId;

    /**
     * The initiator's session epoch.
     */
    private final long initiatorEpoch;

    /**
     * The responder's session epoch.
     */
    private final long responderEpoch;

    /**
     * The initiator's fresh nonce.
     */
    private final byte[] initiatorNonce;

    /**
     * The responder's fresh nonce.
     */
    private final byte[] responderNonce;

    /**
     * The invitation capability, empty for ordinary sessions.
     */
    private final byte[] invitationCapability;

    /**
     * The initiator's node ID.
     */
    private final String initiatorNodeId;

    /**
     * The initiator's X.509 public key.
     */
    private final byte[] initiatorPublicKey;

    /**
     * The responder's node ID.
     */
    private final String responderNodeId;

    /**
     * The responder's X.509 public key.
     */
    private final byte[] responderPublicKey;

    /**
     * The canonical encoding.
     */
    private final byte[] encoded;

    // endregion

    // region Constructors

    /**
     * Creates and validates a transcript.
     *
     * @param version              protocol version
     * @param alpn                 application protocol
     * @param sessionId            session ID
     * @param initiatorEpoch       initiator epoch
     * @param responderEpoch       responder epoch
     * @param initiatorNonce       initiator nonce
     * @param responderNonce       responder nonce
     * @param invitationCapability capability, or empty
     * @param initiatorNodeId      initiator node ID
     * @param initiatorPublicKey   initiator public key
     * @param responderNodeId      responder node ID
     * @param responderPublicKey   responder public key
     * @throws IllegalArgumentException when a field breaks a bound or a node ID does not match its key
     */
    private HandshakeTranscript(ProtocolVersion version, String alpn, UUID sessionId, long initiatorEpoch, long responderEpoch, byte[] initiatorNonce, byte[] responderNonce,
            byte[] invitationCapability, String initiatorNodeId, byte[] initiatorPublicKey, String responderNodeId, byte[] responderPublicKey) {
        this.version = Objects.requireNonNull(version, "version");
        this.alpn = requireText(alpn, MAX_ALPN_BYTES, "ALPN");
        this.sessionId = Objects.requireNonNull(sessionId, "session ID");
        if (initiatorEpoch < 0 || responderEpoch < 0) {
            throw new IllegalArgumentException("session epochs must be non-negative");
        }

        this.initiatorEpoch = initiatorEpoch;
        this.responderEpoch = responderEpoch;
        this.initiatorNonce = CodecSupport.boundedBytes(initiatorNonce, MAX_NONCE_BYTES, "nonce");
        this.responderNonce = CodecSupport.boundedBytes(responderNonce, MAX_NONCE_BYTES, "nonce");
        this.invitationCapability = copyCapability(invitationCapability);
        this.initiatorNodeId = requireText(initiatorNodeId, MAX_NODE_ID_BYTES, "initiator node ID");
        this.initiatorPublicKey = CodecSupport.boundedBytes(initiatorPublicKey, MAX_KEY_BYTES, "initiator public key");
        this.responderNodeId = requireText(responderNodeId, MAX_NODE_ID_BYTES, "responder node ID");
        this.responderPublicKey = CodecSupport.boundedBytes(responderPublicKey, MAX_KEY_BYTES, "responder public key");
        if (!NodeIdentity.deriveNodeId(this.initiatorPublicKey).equals(this.initiatorNodeId) || !NodeIdentity.deriveNodeId(this.responderPublicKey).equals(this.responderNodeId)) {
            throw new IllegalArgumentException("node ID does not match public key");
        }

        this.encoded = encode();
    }

    // endregion

    // region Factories

    /**
     * Creates a transcript from both canonical public identities.
     *
     * @param version            protocol version
     * @param alpn               negotiated application protocol
     * @param sessionId          fresh session ID
     * @param initiatorEpoch     initiator session epoch
     * @param responderEpoch     responder session epoch
     * @param initiatorNonce     fresh initiator nonce
     * @param responderNonce     fresh responder nonce
     * @param initiatorNodeId    initiator node ID
     * @param initiatorPublicKey initiator X.509 public key
     * @param responderNodeId    responder node ID
     * @param responderPublicKey responder X.509 public key
     * @return immutable canonical transcript
     */
    public static HandshakeTranscript create(ProtocolVersion version, String alpn, UUID sessionId, long initiatorEpoch, long responderEpoch, byte[] initiatorNonce,
            byte[] responderNonce, String initiatorNodeId, byte[] initiatorPublicKey, String responderNodeId, byte[] responderPublicKey) {
        return create(version, alpn, sessionId, initiatorEpoch, responderEpoch, initiatorNonce, responderNonce, new byte[0], initiatorNodeId, initiatorPublicKey, responderNodeId,
                responderPublicKey);
    }

    /**
     * Creates a transcript with an optional invitation capability bound into the signed proof challenge.
     *
     * @param version              protocol version
     * @param alpn                 negotiated application protocol
     * @param sessionId            fresh session ID
     * @param initiatorEpoch       initiator session epoch
     * @param responderEpoch       responder session epoch
     * @param initiatorNonce       fresh initiator nonce
     * @param responderNonce       fresh responder nonce
     * @param invitationCapability bearer capability, or empty for ordinary sessions
     * @param initiatorNodeId      initiator node ID
     * @param initiatorPublicKey   initiator X.509 public key
     * @param responderNodeId      responder node ID
     * @param responderPublicKey   responder X.509 public key
     * @return immutable canonical transcript
     */
    public static HandshakeTranscript create(ProtocolVersion version, String alpn, UUID sessionId, long initiatorEpoch, long responderEpoch, byte[] initiatorNonce,
            byte[] responderNonce, byte[] invitationCapability, String initiatorNodeId, byte[] initiatorPublicKey, String responderNodeId, byte[] responderPublicKey) {
        return new HandshakeTranscript(version, alpn, sessionId, initiatorEpoch, responderEpoch, initiatorNonce, responderNonce, invitationCapability, initiatorNodeId,
                initiatorPublicKey, responderNodeId, responderPublicKey);
    }

    /**
     * Creates a transcript using two identities and the Synesis Link ALPN.
     *
     * @param version        protocol version
     * @param sessionId      fresh session ID
     * @param initiatorEpoch initiator session epoch
     * @param responderEpoch responder session epoch
     * @param initiatorNonce fresh initiator nonce
     * @param responderNonce fresh responder nonce
     * @param initiator      initiator identity
     * @param responder      responder identity
     * @return immutable canonical transcript
     */
    public static HandshakeTranscript forIdentities(ProtocolVersion version, UUID sessionId, long initiatorEpoch, long responderEpoch, byte[] initiatorNonce,
            byte[] responderNonce, NodeIdentity initiator, NodeIdentity responder) {
        Objects.requireNonNull(initiator, "initiator identity");
        Objects.requireNonNull(responder, "responder identity");
        return create(version, SynesisLink.ALPN, sessionId, initiatorEpoch, responderEpoch, initiatorNonce, responderNonce, initiator.nodeId(), initiator.publicKeyEncoded(),
                responder.nodeId(), responder.publicKeyEncoded());
    }

    /**
     * Decodes a bounded canonical transcript without trusting its identities.
     *
     * @param value encoded transcript
     * @return immutable transcript requiring proof verification
     * @throws IOException if framing, bounds, or identity bindings are invalid
     */
    public static HandshakeTranscript decode(byte[] value) throws IOException {
        Objects.requireNonNull(value, "transcript");
        if (value.length == 0 || value.length > MAX_BYTES) {
            throw new IOException("handshake transcript exceeds supported bound");
        }

        try (var input = new DataInputStream(new ByteArrayInputStream(value))) {
            if (input.readInt() != MAGIC) {
                throw new IOException("unknown handshake transcript");
            }

            var version = new ProtocolVersion(input.readUnsignedByte(), input.readUnsignedByte());
            var alpn = CodecSupport.readText(input, MAX_ALPN_BYTES, FIELD_MESSAGE);
            var sessionId = new UUID(input.readLong(), input.readLong());
            var initiatorEpoch = input.readLong();
            var responderEpoch = input.readLong();
            var initiatorNonce = CodecSupport.readBytes(input, MAX_NONCE_BYTES, FIELD_MESSAGE);
            var responderNonce = CodecSupport.readBytes(input, MAX_NONCE_BYTES, FIELD_MESSAGE);
            var invitationCapability = readOptionalBytes(input);
            var initiatorNodeId = CodecSupport.readText(input, MAX_NODE_ID_BYTES, FIELD_MESSAGE);
            var initiatorPublicKey = CodecSupport.readBytes(input, MAX_KEY_BYTES, FIELD_MESSAGE);
            var responderNodeId = CodecSupport.readText(input, MAX_NODE_ID_BYTES, FIELD_MESSAGE);
            var responderPublicKey = CodecSupport.readBytes(input, MAX_KEY_BYTES, FIELD_MESSAGE);
            if (input.available() != 0) {
                throw new IOException("trailing handshake transcript bytes");
            }

            var transcript = create(version, alpn, sessionId, initiatorEpoch, responderEpoch, initiatorNonce, responderNonce, invitationCapability, initiatorNodeId,
                    initiatorPublicKey, responderNodeId, responderPublicKey);
            CodecSupport.requireCanonical(value, transcript.encoded, "non-canonical handshake transcript");
            return transcript;
        } catch (EOFException | IllegalArgumentException exception) {
            throw new IOException("malformed handshake transcript", exception);
        }
    }

    // endregion

    // region Public methods

    /**
     * Returns the canonical transcript bytes.
     *
     * @return fresh encoded bytes
     */
    public byte[] encoded() {
        return encoded.clone();
    }

    /**
     * Returns the invitation capability bound into this transcript.
     *
     * @return a copy, empty for ordinary non-invitation sessions
     */
    public byte[] invitationCapability() {
        return invitationCapability.clone();
    }

    /**
     * Returns the role-specific bytes to be challenged by a proof.
     *
     * @param role proof role
     * @return SHA-256 challenge bytes
     */
    public byte[] proofChallenge(HandshakeRole role) {
        Objects.requireNonNull(role, "role");
        return CodecSupport.sha256(encoded, new byte[]{(byte) role.ordinal()});
    }

    /**
     * Returns the node ID for a role.
     *
     * @param role role to inspect
     * @return role's node ID
     */
    public String nodeId(HandshakeRole role) {
        return role == HandshakeRole.INITIATOR ? initiatorNodeId : responderNodeId;
    }

    /**
     * Returns the public key for a role.
     *
     * @param role role to inspect
     * @return fresh X.509 public-key bytes
     */
    public byte[] publicKeyEncoded(HandshakeRole role) {
        return (role == HandshakeRole.INITIATOR ? initiatorPublicKey : responderPublicKey).clone();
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
     * Returns the negotiated protocol version.
     *
     * @return protocol version
     */
    public ProtocolVersion version() {
        return version;
    }

    /**
     * Returns the ALPN value included in the transcript.
     *
     * @return ALPN
     */
    public String alpn() {
        return alpn;
    }

    /**
     * Returns the epoch for a role.
     *
     * @param role role to inspect
     * @return non-negative session epoch
     */
    public long epoch(HandshakeRole role) {
        return role == HandshakeRole.INITIATOR ? initiatorEpoch : responderEpoch;
    }

    // endregion

    // region Private helpers

    /**
     * Checks that a text is non-empty and fits its bound in UTF-8. Unlike {@link CodecSupport#boundedText}, a
     * whitespace-only value is accepted.
     *
     * @param value    the text
     * @param maxBytes the largest UTF-8 length
     * @param label    the field name for messages
     * @return the text
     * @throws IllegalArgumentException when it is empty or too long
     */
    private static String requireText(String value, int maxBytes, String label) {
        Objects.requireNonNull(value, label);
        var length = value.getBytes(StandardCharsets.UTF_8).length;
        if (length == 0 || length > maxBytes) {
            throw new IllegalArgumentException(label + " exceeds supported bound");
        }

        return value;
    }

    /**
     * Copies an invitation capability, which may be empty.
     *
     * @param value the capability
     * @return a copy
     * @throws IllegalArgumentException when it is longer than {@value #MAX_INVITATION_CAPABILITY_BYTES} bytes
     */
    private static byte[] copyCapability(byte[] value) {
        Objects.requireNonNull(value, "invitation capability");
        if (value.length > MAX_INVITATION_CAPABILITY_BYTES) {
            throw new IllegalArgumentException("invitation capability exceeds supported bound");
        }

        return value.clone();
    }

    /**
     * Reads the length-prefixed invitation capability, which may be empty.
     *
     * @param input the stream
     * @return the capability
     * @throws IOException when the length is too long or beyond the remaining input
     */
    private static byte[] readOptionalBytes(DataInputStream input) throws IOException {
        var length = input.readUnsignedShort();
        if (length > MAX_INVITATION_CAPABILITY_BYTES || length > input.available()) {
            throw new IOException("invalid optional transcript field");
        }

        return input.readNBytes(length);
    }

    /**
     * Encodes every field in canonical order.
     *
     * @return the canonical bytes
     * @throws IllegalArgumentException when the encoding exceeds {@link #MAX_BYTES}
     */
    private byte[] encode() {
        try {
            var bytes = new ByteArrayOutputStream();
            try (var output = new DataOutputStream(bytes)) {
                output.writeInt(MAGIC);
                output.writeByte(version.major());
                output.writeByte(version.minor());
                CodecSupport.writeText(output, alpn);
                output.writeLong(sessionId.getMostSignificantBits());
                output.writeLong(sessionId.getLeastSignificantBits());
                output.writeLong(initiatorEpoch);
                output.writeLong(responderEpoch);
                CodecSupport.writeBytes(output, initiatorNonce);
                CodecSupport.writeBytes(output, responderNonce);
                CodecSupport.writeBytes(output, invitationCapability);
                CodecSupport.writeText(output, initiatorNodeId);
                CodecSupport.writeBytes(output, initiatorPublicKey);
                CodecSupport.writeText(output, responderNodeId);
                CodecSupport.writeBytes(output, responderPublicKey);
            }
            if (bytes.size() > MAX_BYTES) {
                throw new IllegalArgumentException("handshake transcript exceeds supported bound");
            }

            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new AssertionError("byte array output cannot fail", impossible);
        }
    }

    // endregion
}
