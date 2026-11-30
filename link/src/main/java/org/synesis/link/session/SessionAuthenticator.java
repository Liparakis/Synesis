package org.synesis.link.session;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

import org.synesis.link.SynesisLink;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.link.protocol.HandshakeProof;
import org.synesis.link.protocol.HandshakeRole;
import org.synesis.link.protocol.HandshakeTranscript;

/**
 * Establishes a transport-neutral session only after both identity proofs pass.
 *
 * <p>The policy is that a session exists only for a transcript naming this node, carrying the Synesis ALPN, and
 * signed by both roles with the keys the transcript names. Callers that know the peer supply its node ID; this class
 * never performs trust-on-first-use. The same transcript fingerprint cannot be accepted twice by one
 * {@link ReplayGuard}, and it is recorded only after both proofs verified, so a forged handshake cannot use up a
 * real one's fingerprint.</p>
 *
 * @since 1.0
 */
public final class SessionAuthenticator {

    // region Constants

    /**
     * The digest a transcript fingerprint is taken with.
     */
    private static final String FINGERPRINT_DIGEST = "SHA-256";

    // endregion

    // region Constructors

    /**
     * Not instantiable: the class holds static operations only.
     */
    private SessionAuthenticator() {
    }

    // endregion

    // region Public methods

    /**
     * Creates the local proof for the supplied transcript and role.
     *
     * @param identity   local signing identity
     * @param transcript complete shared transcript
     * @param role       local role
     * @return signed proof
     * @throws GeneralSecurityException if signing fails
     */
    public static HandshakeProof createProof(NodeIdentity identity, HandshakeTranscript transcript, HandshakeRole role) throws GeneralSecurityException {
        Objects.requireNonNull(transcript, "transcript");
        Objects.requireNonNull(role, "role");
        return HandshakeProof.create(identity, transcript.version(), transcript.sessionId(), transcript.proofChallenge(role));
    }

    /**
     * Authenticates both role proofs and publishes the resulting session.
     *
     * @param localIdentity        local signing identity
     * @param expectedRemoteNodeId required trusted remote node ID, or {@code null} when the transcript decides it
     * @param transcript           complete shared transcript
     * @param localProof           local role proof
     * @param remoteProof          remote role proof
     * @param replayGuard          bounded replay guard
     * @param establishedAt        local establishment time
     * @return immutable authenticated session
     * @throws GeneralSecurityException if proof verification fails
     * @throws IllegalArgumentException if identity, ALPN, or transcript bindings fail
     * @throws IllegalStateException    if the transcript was already accepted
     */
    public static PeerSession establish(NodeIdentity localIdentity, String expectedRemoteNodeId, HandshakeTranscript transcript, HandshakeProof localProof,
            HandshakeProof remoteProof, ReplayGuard replayGuard, Instant establishedAt) throws GeneralSecurityException {
        Objects.requireNonNull(localIdentity, "local identity");
        Objects.requireNonNull(transcript, "transcript");
        Objects.requireNonNull(localProof, "local proof");
        Objects.requireNonNull(remoteProof, "remote proof");
        Objects.requireNonNull(replayGuard, "replay guard");
        Objects.requireNonNull(establishedAt, "established at");

        var localRole = roleFor(transcript, localIdentity.nodeId());
        var remoteRole = localRole.opposite();
        var remoteNodeId = transcript.nodeId(remoteRole);
        if (expectedRemoteNodeId != null && !remoteNodeId.equals(expectedRemoteNodeId)) {
            throw new IllegalArgumentException("expected remote identity does not match transcript");
        }

        if (!transcript.alpn().equals(SynesisLink.ALPN)) {
            throw new IllegalArgumentException("unexpected Synesis Link ALPN");
        }

        if (!Arrays.equals(localIdentity.publicKeyEncoded(), transcript.publicKeyEncoded(localRole))) {
            throw new IllegalArgumentException("local identity does not match transcript");
        }

        // Each proof is bound to its role's node ID and key in the transcript, so the remote proof needs no further check
        verifyProof(localProof, transcript, localRole);
        verifyProof(remoteProof, transcript, remoteRole);
        if (!replayGuard.accept(fingerprint(transcript))) {
            throw new IllegalStateException("handshake replay rejected");
        }

        return new PeerSession(localIdentity.nodeId(), remoteNodeId, transcript.publicKeyEncoded(remoteRole), transcript.sessionId(), transcript.epoch(localRole),
                transcript.epoch(remoteRole), transcript.version(), establishedAt);
    }

    // endregion

    // region Private helpers

    /**
     * Requires a proof to be signed for this transcript, by the node and key the transcript names for its role.
     *
     * @param proof      the proof
     * @param transcript the transcript
     * @param role       the role the proof speaks for
     * @throws GeneralSecurityException if the key or signature is malformed
     * @throws IllegalArgumentException if the proof does not verify or carries another key
     */
    private static void verifyProof(HandshakeProof proof, HandshakeTranscript transcript, HandshakeRole role) throws GeneralSecurityException {
        if (!proof.verify(transcript.version(), transcript.sessionId(), transcript.proofChallenge(role), transcript.nodeId(role))) {
            throw new IllegalArgumentException("invalid identity proof");
        }

        if (!Arrays.equals(proof.publicKeyEncoded(), transcript.publicKeyEncoded(role))) {
            throw new IllegalArgumentException("proof key does not match transcript");
        }
    }

    /**
     * Returns the role a node holds in a transcript.
     *
     * @param transcript the transcript
     * @param nodeId     the node
     * @return the node's role, initiator first when it holds both
     * @throws IllegalArgumentException if the node is in neither role
     */
    private static HandshakeRole roleFor(HandshakeTranscript transcript, String nodeId) {
        if (transcript.nodeId(HandshakeRole.INITIATOR).equals(nodeId)) {
            return HandshakeRole.INITIATOR;
        }

        if (transcript.nodeId(HandshakeRole.RESPONDER).equals(nodeId)) {
            return HandshakeRole.RESPONDER;
        }

        throw new IllegalArgumentException("local identity is absent from transcript");
    }

    /**
     * Returns the replay fingerprint of a transcript: the hexadecimal SHA-256 of its canonical encoding.
     *
     * @param transcript the transcript
     * @return the fingerprint
     */
    private static String fingerprint(HandshakeTranscript transcript) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance(FINGERPRINT_DIGEST).digest(transcript.encoded()));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError("SHA-256 is required by the Java platform", impossible);
        }
    }

    // endregion
}
