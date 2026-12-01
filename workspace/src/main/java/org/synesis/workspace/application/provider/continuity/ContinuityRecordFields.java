package org.synesis.workspace.application.provider.continuity;

import java.util.Map;

import org.synesis.workspace.infrastructure.json.JsonFields;

/**
 * Reads the required fields of the continuity records this package persists.
 *
 * <p>Every store here reports a bad record as an {@link IllegalArgumentException} naming the missing field, which its
 * loader turns into its own refusal, so the stores share these readers instead of each keeping a copy.
 */
final class ContinuityRecordFields {

    // region Constructors

    /**
     * Prevents instantiation of this static utility.
     */
    private ContinuityRecordFields() {
    }

    // endregion

    // region Package methods

    /**
     * Reads a required text field.
     *
     * @param value the parsed record
     * @param key   the field
     * @return its non-blank text
     * @throws IllegalArgumentException when it is missing or blank
     */
    static String text(Map<String, Object> value, String key) {
        return JsonFields.requiredText(value, key, IllegalArgumentException::new);
    }

    /**
     * Reads a required number field.
     *
     * @param value the parsed record
     * @param key   the field
     * @return its number
     * @throws IllegalArgumentException when it is missing
     */
    static Number number(Map<String, Object> value, String key) {
        if (!(value.get(key) instanceof Number number)) {
            throw new IllegalArgumentException("missing " + key);
        }

        return number;
    }

    // endregion
}
