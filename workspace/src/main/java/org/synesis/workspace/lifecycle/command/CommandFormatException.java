package org.synesis.workspace.lifecycle.command;

import java.io.IOException;
import java.io.Serial;

/**
 * Signals incompatible, corrupt, or unverifiable durable command state.
 */
final class CommandFormatException extends IOException {

    /**
     * Serialization version.
     */
    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * Creates a format failure with a stable diagnostic message.
     *
     * @param message stable diagnostic message
     */
    CommandFormatException(String message) {
        super(message);
    }

    /**
     * Creates a format failure with a stable diagnostic message and cause.
     *
     * @param message stable diagnostic message
     * @param cause   underlying failure
     */
    CommandFormatException(String message, Throwable cause) {
        super(message, cause);
    }
}
