package org.synesis.workspace.application.agent.completion;

import java.util.Locale;
import java.util.Objects;

/**
 * Explicit terminal outcome accepted by {@code finish_lane}.
 *
 * <p>The wire value is the only spelling a caller sends; it is matched after trimming and ignoring case.</p>
 */
public enum CompletionOutcome {

    /**
     * Publish the normal immutable snapshot and integration candidate.
     */
    SNAPSHOT("snapshot"),

    /**
     * Complete a declared clean, no-mutation intent.
     */
    NO_CHANGE("no_change");

    // region Fields

    /**
     * The stable protocol spelling of this outcome.
     */
    private final String wireValue;

    // endregion

    // region Constructors

    /**
     * Creates an outcome with its protocol spelling.
     *
     * @param wireValue the stable protocol spelling
     */
    CompletionOutcome(String wireValue) {
        this.wireValue = wireValue;
    }

    // endregion

    // region Public methods

    /**
     * Parses a protocol completion outcome.
     *
     * @param value wire value
     * @return completion outcome
     * @throws IllegalArgumentException if the value is not recognized
     */
    public static CompletionOutcome fromWire(String value) {
        Objects.requireNonNull(value, "completion outcome");
        var normalized = value.trim().toLowerCase(Locale.ROOT);
        for (var outcome : values()) {
            if (outcome.wireValue.equals(normalized)) {
                return outcome;
            }
        }

        throw new IllegalArgumentException("unknown completion outcome: " + value);
    }

    /**
     * Returns the stable protocol representation.
     *
     * @return wire value
     */
    @SuppressWarnings("unused")
    public String wireValue() {
        return wireValue;
    }

    // endregion
}
