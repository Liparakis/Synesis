package org.synesis.coordination.domain.integration;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.synesis.coordination.WireGolden.id;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.synesis.coordination.exception.CoordinationArgumentException;
import org.synesis.coordination.exception.CoordinationException;

/**
 * Behaviour of the refusal payload beyond its pinned bytes: round trip, refused encodings and the bound on output.
 */
class ValidationRefusalPayloadTest {

    // region Constants

    /**
     * ID of the integration attempt that was refused.
     */
    private static final String ATTEMPT_ID = "att_1";

    /**
     * ID of the snapshot that was validated.
     */
    private static final String SNAPSHOT_ID = "snap_1";

    /**
     * Participant that owns the refused snapshot.
     */
    private static final String OWNER_AGENT = "agt-owner";

    /**
     * Commit hash the validation ran on.
     */
    private static final String COMMIT = "commit0123";

    /**
     * Reason the validation command was refused.
     */
    private static final String REFUSAL_REASON = "non_zero_exit";

    /**
     * Maximum UTF-8 size in bytes of the recorded output.
     */
    private static final int BOUND = 8 * 1024;

    // endregion

    // region Tests

    /**
     * A refusal payload decodes equal to the original after encoding.
     */
    @Test
    void roundTripKeepsEveryField() throws Exception {
        ValidationRefusalPayload original = payload("FAIL: expected 1 but was 2\n");

        assertEquals(original, ValidationRefusalPayload.decode(original.encode()));
    }

    /**
     * A payload whose version byte is changed is refused on decode.
     */
    @Test
    void anotherVersionIsRefused() {
        byte[] encoded = payload("x").encode();
        encoded[7] = 2;

        assertThrows(CoordinationException.class, () -> ValidationRefusalPayload.decode(encoded));
    }

    /**
     * A payload with an extra trailing byte is refused on decode.
     */
    @Test
    void trailingBytesAreRefused() {
        byte[] encoded = payload("x").encode();
        byte[] longer = Arrays.copyOf(encoded, encoded.length + 1);

        assertThrows(CoordinationException.class, () -> ValidationRefusalPayload.decode(longer));
    }

    /**
     * Output one byte over the bound is refused while output at the bound is accepted.
     */
    @Test
    void outputBeyondTheBoundIsRefused() {
        assertThrows(CoordinationArgumentException.class, () -> payload("a".repeat(BOUND + 1)));
        assertDoesNotThrow(() -> payload("a".repeat(BOUND)));
    }

    /**
     * The tail of very long output keeps the end of it within the bound and builds a valid payload.
     */
    @Test
    void tailKeepsTheEndOfLongOutputWithinTheBound() {
        String tail = ValidationRefusalPayload.tail("a".repeat(20_000) + "THE FAILURE", "");

        assertTrue(utf8(tail) <= BOUND);
        assertTrue(tail.endsWith("THE FAILURE"));
        assertDoesNotThrow(() -> payload(tail));
    }

    /**
     * The tail of long multi-byte output stays within the bound without cutting a character.
     */
    @Test
    void tailNeverSplitsACharacter() {
        for (String character : new String[] {"é", "€", "😀"}) {
            String tail = ValidationRefusalPayload.tail(character.repeat(10_000), "");

            assertTrue(utf8(tail) <= BOUND, character);
            assertFalse(tail.contains("�"), character);
            assertEquals(tail.length(), tail.codePoints().filter(cp -> new String(Character.toChars(cp)).equals(character)).count() * character.length(), character);
        }
    }

    /**
     * The tail joins standard output and then error output, and omits an empty side.
     */
    @Test
    void tailPutsErrorOutputAfterStandardOutput() {
        assertEquals("out\nerr", ValidationRefusalPayload.tail("out", "err"));
        assertEquals("err", ValidationRefusalPayload.tail("", "err"));
        assertEquals("out", ValidationRefusalPayload.tail("out", ""));
        assertEquals("", ValidationRefusalPayload.tail("", ""));
    }

    /**
     * A blank command or a blank working directory is refused.
     */
    @Test
    void theCommandAndTheWorkingDirectoryAreRequired() {
        for (String blank : new String[] {"", "  "}) {
            assertThrows(CoordinationArgumentException.class, () -> new ValidationRefusalPayload(ATTEMPT_ID, SNAPSHOT_ID, id(1), id(2), id(3), 2, id(4), 2, OWNER_AGENT,
                    COMMIT, blank, ".", REFUSAL_REASON, 3, "x"), "command " + blank.length());
            assertThrows(CoordinationArgumentException.class, () -> new ValidationRefusalPayload(ATTEMPT_ID, SNAPSHOT_ID, id(1), id(2), id(3), 2, id(4), 2, OWNER_AGENT,
                    COMMIT, "[\"git\"]", blank, REFUSAL_REASON, 3, "x"), "working directory " + blank.length());
        }
    }

    /**
     * The head of a long command keeps its start within the bound without cutting a character and still builds a
     * payload.
     */
    @Test
    void headKeepsTheStartWithinTheBoundWithoutSplittingACharacter() {
        assertEquals("[\"git\",\"status\"]", ValidationRefusalPayload.head("[\"git\",\"status\"]"));
        for (String character : new String[] {"é", "€", "😀"}) {
            var text = "a" + character.repeat(10_000);

            String head = ValidationRefusalPayload.head(text);

            assertTrue(utf8(head) <= BOUND, character);
            assertTrue(text.startsWith(head), character);
            assertFalse(head.contains("�"), character);
            assertTrue(utf8(text) - utf8(head) > 0 && utf8(head) > BOUND - 4, character);
            assertDoesNotThrow(() -> new ValidationRefusalPayload(ATTEMPT_ID, SNAPSHOT_ID, id(1), id(2), id(3), 2, id(4), 2, OWNER_AGENT,
                    COMMIT, head, ".", REFUSAL_REASON, 3, "x"));
        }
    }

    // endregion

    // region Helpers

    /**
     * Builds a refusal payload with the given output.
     */
    private static ValidationRefusalPayload payload(String output) {
        return new ValidationRefusalPayload(ATTEMPT_ID, SNAPSHOT_ID, id(1), id(2), id(3), 2, id(4), 2, OWNER_AGENT,
                COMMIT, "[\"git\"]", ".", REFUSAL_REASON, 3, output);
    }

    /**
     * Returns the UTF-8 length of a text.
     */
    private static int utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    // endregion
}
