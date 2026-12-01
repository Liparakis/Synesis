package org.synesis.coordination.domain.capability;


import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Exercises capability-request handle validation and identity fields.
 */
class CapabilityRequestHandleTest {

    // region Constants

    /**
     * A valid handle in its canonical upper-case form.
     */
    private static final String CANONICAL_HANDLE = "req_K7F3M2X9Q4V8N2";

    // endregion

    // region Tests

    /**
     * Handles with the request prefix and a long enough body are valid while other prefixes, short bodies, null and
     * empty text are not.
     */
    @Test
    void validatesHandleFormatAndPrefix() {
        assertTrue(CapabilityRequestHandle.isValid(CANONICAL_HANDLE));
        assertTrue(CapabilityRequestHandle.isValid("req_1234567890ABCDEF"));
        assertFalse(CapabilityRequestHandle.isValid("invalid_handle"));
        assertFalse(CapabilityRequestHandle.isValid("req_short"));
        assertFalse(CapabilityRequestHandle.isValid(null));
        assertFalse(CapabilityRequestHandle.isValid(""));
    }

    /**
     * Two generated handles are valid, carry the request prefix and differ from each other.
     */
    @Test
    void secureRandomGeneratorProducesValidHandlesWithEntropy() {
        var generator = new SecureRandomCapabilityRequestHandleGenerator();
        CapabilityRequestHandle handle1 = generator.generate();
        CapabilityRequestHandle handle2 = generator.generate();

        assertNotNull(handle1);
        assertNotNull(handle2);
        assertTrue(handle1.value().startsWith("req_"));
        assertTrue(CapabilityRequestHandle.isValid(handle1.value()));
        assertNotEquals(handle1.value(), handle2.value());
    }

    /**
     * A generated handle contains none of the metadata words project, worker, session or worktree.
     */
    @Test
    void handleDoesNotEncodeMetadata() {
        var generator = new SecureRandomCapabilityRequestHandleGenerator();
        CapabilityRequestHandle handle = generator.generate();

        String val = handle.value();
        assertFalse(val.contains("project"));
        assertFalse(val.contains("worker"));
        assertFalse(val.contains("session"));
        assertFalse(val.contains("worktree"));
    }

    /**
     * Parsing text that is not a handle fails with an illegal-argument error.
     */
    @Test
    void rejectsInvalidHandleParsing() {
        assertThrows(IllegalArgumentException.class, () -> CapabilityRequestHandle.parse("bad_handle"));
    }

    /**
     * Parsing a lower-case handle yields the upper-case canonical value for both accessors.
     */
    @Test
    void parsesAndNormalizesValidHandle() {
        var handle = CapabilityRequestHandle.parse("req_k7f3m2x9q4v8n2");
        assertEquals(CANONICAL_HANDLE, handle.value());
        assertEquals(CANONICAL_HANDLE, handle.handle());
    }

    // endregion
}
