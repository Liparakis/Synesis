package org.synesis.workspace.infrastructure.json;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Exercises bounded provider JSON parsing and serialization.
 */
class ProviderJsonTest {

    @Test
    void preservesIntegralJsonNumbersForJsonRpcIdentifiers() {
        Object parsed = ProviderJson.parse("{\"id\":0,\"fraction\":1.5}");

        Map<?, ?> object = assertInstanceOf(Map.class, parsed);
        assertInstanceOf(Long.class, object.get("id"));
        assertEquals("{\"id\":0,\"fraction\":1.5}", ProviderJson.write(object));
    }

    @Test
    void refusesNestingDeeperThanTheBoundInsteadOfOverflowingTheStack() {
        var tooDeep = "[".repeat(ProviderJson.MAX_DEPTH + 1) + "]".repeat(ProviderJson.MAX_DEPTH + 1);
        var deepest = "[".repeat(ProviderJson.MAX_DEPTH) + "]".repeat(ProviderJson.MAX_DEPTH);

        assertThrows(IllegalArgumentException.class, () -> ProviderJson.parse(tooDeep));
        assertThrows(IllegalArgumentException.class, () -> ProviderJson.parse("{\"a\":".repeat(100_000)));
        assertInstanceOf(java.util.List.class, ProviderJson.parse(deepest));
    }

    @Test
    void readsUnicodeEscapesAndWritesControlCharactersEscaped() {
        assertEquals("\u00e9\u001b\ud83d\ude00", ProviderJson.parse("\"\\u00e9\\u001B\\ud83d\\ude00\""));
        assertEquals("\"a\\u001b[31m\\u0000\\n\"", ProviderJson.write("a\u001b[31m\u0000\n"));
        assertThrows(IllegalArgumentException.class, () -> ProviderJson.parse("\"\\u12\""));
        assertThrows(IllegalArgumentException.class, () -> ProviderJson.parse("\"\\u12zz\""));
    }

    @Test
    void refusesNumbersOutsideTheJsonGrammar() {
        for (var invalid : new String[] {"+1", "01", "1.", ".5", "-", "1e", "--1"}) {
            assertThrows(IllegalArgumentException.class, () -> ProviderJson.parse(invalid), invalid);
        }
        assertEquals(-12L, ProviderJson.parse("-12"));
        assertEquals(1.5e3, ProviderJson.parse("1.5E+3"));
    }
}
