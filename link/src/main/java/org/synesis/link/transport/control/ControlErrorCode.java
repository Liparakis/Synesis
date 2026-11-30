package org.synesis.link.transport.control;

/**
 * Internal bounded protocol-error allocation; the wire carries {@link #code}, so values are never renumbered.
 */
enum ControlErrorCode {

    /**
     * A control frame could not be parsed.
     */
    MALFORMED_FRAME(1),

    /**
     * A control frame exceeded its bound.
     */
    OVERSIZED_FRAME(2),

    /**
     * A payload named another session.
     */
    INVALID_SESSION(3),

    /**
     * A message arrived in a state that does not allow it.
     */
    ILLEGAL_STATE(4),

    /**
     * A second control stream was opened.
     */
    DUPLICATE_CONTROL_STREAM(5),

    /**
     * A message type this build does not support.
     */
    UNSUPPORTED_MESSAGE(6),

    /**
     * A terminal message arrived twice.
     */
    DUPLICATE_TERMINAL_MESSAGE(7),

    /**
     * The stream ended before a graceful close.
     */
    UNEXPECTED_STREAM_END(8),

    /**
     * Heartbeat payload or sequence invariant failed.
     */
    INVALID_HEARTBEAT(9),

    /**
     * A heartbeat sequence reached the non-negative wire limit.
     */
    HEARTBEAT_SEQUENCE_EXHAUSTED(10);

    /**
     * The wire code.
     */
    final int code;

    /**
     * Binds a value to its wire code.
     *
     * @param code the wire code
     */
    ControlErrorCode(int code) {
        this.code = code;
    }
}
