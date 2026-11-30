package org.synesis.link.transport.control;

import java.io.IOException;

/**
 * Internal bounded control-message allocation; the wire carries {@link #code}, so values are never renumbered, and an
 * unknown code fails the stream because every control message is required.
 */
enum ControlMessageType {

    /**
     * The sender finished authentication and accepts application traffic.
     */
    CONTROL_READY(1),

    /**
     * The sender asks for a graceful close.
     */
    GOODBYE(2),

    /**
     * Acknowledgement of a graceful close.
     */
    GOODBYE_ACK(3),

    /**
     * The sender closes the session for a protocol violation.
     */
    PROTOCOL_ERROR(4),

    /**
     * Application-level liveness heartbeat.
     */
    HEARTBEAT(5),

    /**
     * Acknowledgement of one heartbeat sequence.
     */
    HEARTBEAT_ACK(6);

    /**
     * The wire code.
     */
    final int code;

    /**
     * Binds a value to its wire code.
     *
     * @param code the wire code
     */
    ControlMessageType(int code) {
        this.code = code;
    }

    /**
     * Returns the type with a wire code.
     *
     * @param code the wire code
     * @return the type
     * @throws IOException when no type has it
     */
    static ControlMessageType fromCode(int code) throws IOException {
        for (var value : values()) {
            if (value.code == code) {
                return value;
            }
        }
        throw new IOException("unknown required control message");
    }
}
