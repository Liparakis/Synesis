package org.synesis.link.transport.control;

import java.nio.ByteBuffer;
import java.util.UUID;

/**
 * Internal fixed-size codec for authenticated heartbeat payloads.
 *
 * <p>The payload is a version byte, the session ID, the sequence, the related sequence (the highest received for a
 * heartbeat, the acknowledged one for an acknowledgement, or -1 for none) and an echoed marker. Whether a payload is an
 * acknowledgement comes from the control message type, not from the payload.
 *
 * @param sessionId       the session the payload belongs to
 * @param sequence        the sender's sequence, non-negative
 * @param relatedSequence the related sequence, or -1
 * @param marker          the echoed marker, non-negative
 * @param ack             whether this is an acknowledgement
 */
record HeartbeatMessage(UUID sessionId, long sequence, long relatedSequence, long marker, boolean ack) {

    // region Constants

    /**
     * The only supported payload version.
     */
    static final byte VERSION = 1;

    /**
     * The payload size: version, session ID and three longs.
     */
    static final int BYTES = 41;

    /**
     * The related sequence that means none.
     */
    private static final long NO_SEQUENCE = -1;

    // endregion

    // region Factories

    /**
     * Creates a heartbeat.
     *
     * @param sessionId       the session
     * @param sequence        the sequence
     * @param highestReceived the highest sequence received from the peer, or -1
     * @param marker          the marker to echo
     * @return the heartbeat
     * @throws IllegalArgumentException when a field is out of range
     */
    static HeartbeatMessage heartbeat(UUID sessionId, long sequence, long highestReceived, long marker) {
        return create(sessionId, sequence, highestReceived, marker, false);
    }

    /**
     * Creates an acknowledgement.
     *
     * @param sessionId        the session
     * @param sequence         the acknowledged sequence
     * @param receiverSequence the receiver's own sequence, or -1
     * @param marker           the echoed marker
     * @return the acknowledgement
     * @throws IllegalArgumentException when a field is out of range
     */
    static HeartbeatMessage acknowledgement(UUID sessionId, long sequence, long receiverSequence, long marker) {
        return create(sessionId, sequence, receiverSequence, marker, true);
    }

    /**
     * Decodes a payload of any session.
     *
     * @param encoded the payload
     * @param ack     whether it is an acknowledgement
     * @return the message
     * @throws IllegalArgumentException when the payload is invalid
     */
    static HeartbeatMessage decode(byte[] encoded, boolean ack) {
        return decode(encoded, null, ack);
    }

    /**
     * Decodes a payload, requiring the expected session when one is given.
     *
     * @param encoded         the payload
     * @param expectedSession the required session, or {@code null}
     * @param ack             whether it is an acknowledgement
     * @return the message
     * @throws IllegalArgumentException when the payload is invalid or names another session
     */
    static HeartbeatMessage decode(byte[] encoded, UUID expectedSession, boolean ack) {
        if (encoded == null || encoded.length != BYTES) {
            throw new IllegalArgumentException("invalid heartbeat length");
        }

        var buffer = ByteBuffer.wrap(encoded);
        if (buffer.get() != VERSION) {
            throw new IllegalArgumentException("unsupported heartbeat version");
        }

        var sessionId = new UUID(buffer.getLong(), buffer.getLong());
        if (expectedSession != null && !expectedSession.equals(sessionId)) {
            throw new IllegalArgumentException("heartbeat session mismatch");
        }

        var sequence = buffer.getLong();
        var related = buffer.getLong();
        var marker = buffer.getLong();
        if (!validSequences(sequence, related, marker)) {
            throw new IllegalArgumentException("invalid heartbeat sequence");
        }

        return create(sessionId, sequence, related, marker, ack);
    }

    // endregion

    // region Encoding

    /**
     * Encodes this message.
     *
     * @return the payload
     */
    byte[] encoded() {
        return ByteBuffer.allocate(BYTES)
                .put(VERSION)
                .putLong(sessionId.getMostSignificantBits())
                .putLong(sessionId.getLeastSignificantBits())
                .putLong(sequence)
                .putLong(relatedSequence)
                .putLong(marker)
                .array();
    }

    // endregion

    // region Private helpers

    /**
     * Creates a validated message.
     *
     * @param sessionId the session
     * @param sequence  the sequence
     * @param related   the related sequence
     * @param marker    the marker
     * @param ack       whether it is an acknowledgement
     * @return the message
     * @throws IllegalArgumentException when a field is out of range
     */
    private static HeartbeatMessage create(UUID sessionId, long sequence, long related, long marker, boolean ack) {
        if (sessionId == null || !validSequences(sequence, related, marker)) {
            throw new IllegalArgumentException("invalid heartbeat fields");
        }

        return new HeartbeatMessage(sessionId, sequence, related, marker, ack);
    }

    /**
     * Returns whether the numeric fields are in range.
     *
     * @param sequence the sequence
     * @param related  the related sequence
     * @param marker   the marker
     * @return whether sequence and marker are non-negative and the related sequence is at least -1
     */
    private static boolean validSequences(long sequence, long related, long marker) {
        return sequence >= 0 && related >= NO_SEQUENCE && marker >= 0;
    }

    // endregion
}
