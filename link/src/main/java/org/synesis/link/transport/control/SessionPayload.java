package org.synesis.link.transport.control;

import java.nio.ByteBuffer;
import java.util.UUID;
import org.synesis.link.protocol.HandshakeException;
import org.synesis.link.protocol.HandshakeFailureCode;
import org.synesis.link.session.SessionCloseReason;

/**
 * Internal codec for the session-scoped control payloads: a big-endian session id followed by nothing (GOODBYE_ACK),
 * the maximum payload (CONTROL_READY), or one byte (GOODBYE close reason, PROTOCOL_ERROR code).
 *
 * <p>A payload of the wrong length is malformed; one that names another session is an identity mismatch.
 */
final class SessionPayload {

    // region Constants

    /**
     * Size of the session ID.
     */
    private static final int SESSION_BYTES = 16;

    /**
     * Size of a CONTROL_READY payload.
     */
    private static final int READY_BYTES = SESSION_BYTES + Integer.BYTES;

    /**
     * Size of a payload with one tag byte.
     */
    private static final int TAGGED_BYTES = SESSION_BYTES + 1;

    // endregion

    // region Constructors

    /**
     * Not instantiable: the class holds static operations.
     */
    private SessionPayload() {
    }

    // endregion

    // region Encoding

    /**
     * Encodes CONTROL_READY, which advertises the largest payload this side accepts.
     *
     * @param sessionId the session
     * @return the payload
     */
    static byte[] ready(UUID sessionId) {
        return session(sessionId, READY_BYTES).putInt(ControlFrame.MAX_PAYLOAD).array();
    }

    /**
     * Encodes GOODBYE_ACK.
     *
     * @param sessionId the session
     * @return the payload
     */
    static byte[] acknowledgement(UUID sessionId) {
        return session(sessionId, SESSION_BYTES).array();
    }

    /**
     * Encodes GOODBYE with its close reason.
     *
     * @param sessionId the session
     * @param reason    the close reason
     * @return the payload
     */
    static byte[] goodbye(UUID sessionId, SessionCloseReason reason) {
        return session(sessionId, TAGGED_BYTES).put((byte) reason.ordinal()).array();
    }

    /**
     * Encodes PROTOCOL_ERROR with its error code.
     *
     * @param sessionId the session
     * @param code      the error code
     * @return the payload
     */
    static byte[] protocolError(UUID sessionId, ControlErrorCode code) {
        return session(sessionId, TAGGED_BYTES).put((byte) code.code).array();
    }

    // endregion

    // region Decoding

    /**
     * Returns the maximum payload the peer advertised.
     *
     * @param payload   the CONTROL_READY payload
     * @param sessionId the expected session
     * @return the advertised maximum
     * @throws HandshakeException when the payload is malformed or names another session
     */
    static int readyMaximumPayload(byte[] payload, UUID sessionId) throws HandshakeException {
        return validate(payload, READY_BYTES, sessionId).getInt(SESSION_BYTES);
    }

    /**
     * Checks a GOODBYE_ACK payload.
     *
     * @param payload   the payload
     * @param sessionId the expected session
     * @throws HandshakeException when the payload is malformed or names another session
     */
    static void requireAcknowledgement(byte[] payload, UUID sessionId) throws HandshakeException {
        validate(payload, SESSION_BYTES, sessionId);
    }

    /**
     * Returns the close reason of a GOODBYE payload.
     *
     * @param payload   the payload
     * @param sessionId the expected session
     * @return the close reason, or null when the byte is not a known reason
     * @throws HandshakeException when the payload is malformed or names another session
     */
    static SessionCloseReason goodbyeReason(byte[] payload, UUID sessionId) throws HandshakeException {
        var value = validate(payload, TAGGED_BYTES, sessionId).get(SESSION_BYTES) & 0xFF;
        var values = SessionCloseReason.values();
        return value < values.length ? values[value] : null;
    }

    /**
     * Checks a PROTOCOL_ERROR payload carries a known code.
     *
     * @param payload   the payload
     * @param sessionId the expected session
     * @throws HandshakeException when the payload is malformed, names another session or carries an unknown code
     */
    static void requireProtocolError(byte[] payload, UUID sessionId) throws HandshakeException {
        var code = validate(payload, TAGGED_BYTES, sessionId).get(SESSION_BYTES) & 0xFF;
        if (code == 0 || code > ControlErrorCode.values().length) {
            throw new HandshakeException(HandshakeFailureCode.MALFORMED_HANDSHAKE);
        }
    }

    // endregion

    // region Private helpers

    /**
     * Starts a payload with the session ID.
     *
     * @param sessionId the session
     * @param length    the payload length
     * @return the buffer, positioned after the session ID
     */
    private static ByteBuffer session(UUID sessionId, int length) {
        return ByteBuffer.allocate(length).putLong(sessionId.getMostSignificantBits()).putLong(sessionId.getLeastSignificantBits());
    }

    /**
     * Checks a payload's length and session.
     *
     * @param payload        the payload
     * @param expectedLength the required length
     * @param sessionId      the expected session
     * @return the payload wrapped, positioned after the session ID
     * @throws HandshakeException {@code MALFORMED_HANDSHAKE} for the wrong length, {@code IDENTITY_MISMATCH} for another
     *                            session
     */
    private static ByteBuffer validate(byte[] payload, int expectedLength, UUID sessionId) throws HandshakeException {
        if (payload == null || payload.length != expectedLength) {
            throw new HandshakeException(HandshakeFailureCode.MALFORMED_HANDSHAKE);
        }

        var buffer = ByteBuffer.wrap(payload);
        if (!new UUID(buffer.getLong(), buffer.getLong()).equals(sessionId)) {
            throw new HandshakeException(HandshakeFailureCode.IDENTITY_MISMATCH);
        }

        return buffer;
    }

    // endregion
}
