package org.synesis.coordination.domain.capability;


import java.util.Locale;
import java.util.regex.Pattern;
import org.synesis.coordination.exception.CoordinationArgumentException;
import org.synesis.coordination.exception.CoordinationNullException;

/**
 * Immutable cryptographic locator for a Stage 2B capability request.
 *
 * <p>Handles take the format {@code req_<random_token>} where the random token contains at least 96 bits of
 * cryptographic entropy. Handles do not encode project IDs, worker IDs, prediction IDs, session IDs, branch names, or
 * worktree paths. Possession of a handle locator alone does not grant authorization.</p>
 *
 * @param value raw handle string (e.g. {@code req_K7F3M2X9Q4V8N2})
 * @since 1.0
 */
public record CapabilityRequestHandle(String value) {

    // region Constants

    /**
     * Prefix of every handle.
     */
    static final String PREFIX = "req_";

    /**
     * Shape of a handle: the prefix and 12 to 64 letters or digits.
     */
    private static final Pattern HANDLE_PATTERN = Pattern.compile("^req_[a-zA-Z0-9]{12,64}$");

    // region Constructors

    /**
     * Compact constructor enforcing handle format bounds.
     *
     * @param value raw handle string
     * @throws IllegalArgumentException if the handle is invalid or contains prohibited metadata
     */
    public CapabilityRequestHandle {
        CoordinationNullException.requireNonNull(value, "handle value cannot be null");
        var trimmed = value.trim();
        if (!isValid(trimmed)) {
            throw new CoordinationArgumentException("Invalid capability request handle format: " + value);
        }

        value = PREFIX + trimmed.substring(PREFIX.length()).toUpperCase(Locale.ROOT);
    }

    // region Methods

    /**
     * Validates whether a handle string satisfies structural and entropy requirements.
     *
     * @param input handle string candidate
     * @return {@code true} if structurally valid
     */
    static boolean isValid(String input) {
        if (input == null || input.isBlank()) {
            return false;
        }

        return HANDLE_PATTERN.matcher(input.trim()).matches();
    }

    /**
     * Parses a raw string into a normalized {@link CapabilityRequestHandle}.
     *
     * @param input handle string candidate
     * @return validated handle instance
     * @throws IllegalArgumentException if input is invalid
     */
    public static CapabilityRequestHandle parse(String input) {
        return new CapabilityRequestHandle(input);
    }

    /**
     * Returns the handle string representation.
     *
     * @return handle string
     */
    public String handle() {
        return value;
    }
}
