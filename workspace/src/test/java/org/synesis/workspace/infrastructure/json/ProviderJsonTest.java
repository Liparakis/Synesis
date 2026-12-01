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

    /**
     * Proves that integral JSON numbers parse as {@code Long} and round-trip unchanged, so JSON-RPC identifiers keep
     * their type, while fractions stay fractions.
     */
    @Test
    void preservesIntegralJsonNumbersForJsonRpcIdentifiers() {
        Object parsed = ProviderJson.parse("{\"id\":0,\"fraction\":1.5}");

        Map<?, ?> object = assertInstanceOf(Map.class, parsed);
        assertInstanceOf(Long.class, object.get("id"));
        assertEquals("{\"id\":0,\"fraction\":1.5}", ProviderJson.write(object));
    }

    /**
     * Proves that nesting beyond the depth bound is refused with a plain exception, both for arrays and for objects,
     * while nesting exactly at the bound is accepted.
     */
    @Test
    void refusesNestingDeeperThanTheBoundInsteadOfOverflowingTheStack() {
        var tooDeep = "[".repeat(ProviderJson.MAX_DEPTH + 1) + "]".repeat(ProviderJson.MAX_DEPTH + 1);
        var deepest = "[".repeat(ProviderJson.MAX_DEPTH) + "]".repeat(ProviderJson.MAX_DEPTH);

        assertThrows(IllegalArgumentException.class, () -> ProviderJson.parse(tooDeep));
        assertThrows(IllegalArgumentException.class, () -> ProviderJson.parse("{\"a\":".repeat(100_000)));
        assertInstanceOf(java.util.List.class, ProviderJson.parse(deepest));
    }

    /**
     * Proves that unicode escapes are decoded, control characters are written back escaped, and malformed escapes are
     * refused.
     */
    @Test
    void readsUnicodeEscapesAndWritesControlCharactersEscaped() {
        assertEquals("\u00e9\u001b\ud83d\ude00", ProviderJson.parse("\"\\u00e9\\u001B\\ud83d\\ude00\""));
        assertEquals("\"a\\u001b[31m\\u0000\\n\"", ProviderJson.write("a\u001b[31m\u0000\n"));
        assertThrows(IllegalArgumentException.class, () -> ProviderJson.parse("\"\\u12\""));
        assertThrows(IllegalArgumentException.class, () -> ProviderJson.parse("\"\\u12zz\""));
    }

    /**
     * Proves that numbers outside the JSON grammar are refused and that valid negative and exponent forms parse.
     */
    @Test
    void refusesNumbersOutsideTheJsonGrammar() {
        for (var invalid : new String[] {"+1", "01", "1.", ".5", "-", "1e", "--1"}) {
            assertThrows(IllegalArgumentException.class, () -> ProviderJson.parse(invalid), invalid);
        }
        assertEquals(-12L, ProviderJson.parse("-12"));
        assertEquals(1.5e3, ProviderJson.parse("1.5E+3"));
    }
}
