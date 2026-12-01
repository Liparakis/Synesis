package org.synesis.coordination.domain.membership;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.synesis.coordination.exception.CoordinationArgumentException;
import org.synesis.link.identity.NodeIdentity;

/** The recovery key's words and key derivation (ADR-0098 step 6, designer item 11). */
final class RecoveryKeyTest {

    // region Constants

    /**
     * The first word of the word list, repeated to build all-zero vectors.
     */
    private static final String ABANDON = "abandon";

    // endregion

    // region Tests

    /**
     * Each official 24-word vector reads into a key whose words are the same vector.
     */
    @ParameterizedTest
    @MethodSource("vectors")
    void aBip39VectorReadsBackToItself(String vector) {
        assertEquals(24, vector.split(" ").length);
        assertEquals(vector, String.join(" ", RecoveryKey.fromWords(vector).words()));
    }

    /**
     * Words with a wrong checksum are refused with the checksum code.
     */
    @Test
    void aWrongChecksumIsRefused() {
        CoordinationArgumentException failure = assertThrows(CoordinationArgumentException.class,
                () -> RecoveryKey.fromWords(repeat(ABANDON, 23, ABANDON)));
        assertTrue(failure.getMessage().contains("RECOVERY_WORDS_CHECKSUM"), failure.getMessage());
    }

    /**
     * An unknown word, a wrong word count, empty or blank text and null are refused with their codes.
     */
    @Test
    void anUnknownWordAndAWrongCountAreRefused() {
        CoordinationArgumentException unknown = assertThrows(CoordinationArgumentException.class,
                () -> RecoveryKey.fromWords(repeat(ABANDON, 23, "notaword")));
        assertTrue(unknown.getMessage().contains("RECOVERY_WORD_UNKNOWN"), unknown.getMessage());

        CoordinationArgumentException few = assertThrows(CoordinationArgumentException.class,
                () -> RecoveryKey.fromWords(repeat(ABANDON, 22, "art")));
        assertTrue(few.getMessage().contains("RECOVERY_WORDS_COUNT"), few.getMessage());
        assertThrows(CoordinationArgumentException.class, () -> RecoveryKey.fromWords(repeat(ABANDON, 24, "art")));
        assertThrows(CoordinationArgumentException.class, () -> RecoveryKey.fromWords(repeat(ABANDON, 11, "about")));
        assertThrows(CoordinationArgumentException.class, () -> RecoveryKey.fromWords(""));
        assertThrows(CoordinationArgumentException.class, () -> RecoveryKey.fromWords("   "));
        assertThrows(NullPointerException.class, () -> RecoveryKey.fromWords((String) null));
    }

    /**
     * Upper case and irregular whitespace give the same words and public key.
     */
    @Test
    void caseAndSpacingAreTolerated() {
        String vector = repeat("zoo", 23, "vote");
        var plain = RecoveryKey.fromWords(vector);
        var messy = RecoveryKey.fromWords("  " + vector.toUpperCase().replace(" ", " \n\t ") + "\n ");
        assertEquals(plain.words(), messy.words());
        assertArrayEquals(plain.publicKey(), messy.publicKey());
    }

    /**
     * Words typed as characters give the same public key as the same words as text.
     */
    @Test
    void typedCharactersGiveTheSameKeyAsTheSameWordsAsAString() {
        for (String words : List.of(repeat("zoo", 23, "vote"), repeat(ABANDON, 23, "art"), "  " + repeat("zoo", 23, "vote").toUpperCase().replace(" ", " \n\t ") + "\n ",
                String.join(" ", RecoveryKey.generate().words()))) {
            assertArrayEquals(RecoveryKey.fromWords(words).publicKey(), RecoveryKey.fromWords(words.toCharArray()).publicKey(), words);
        }
    }

    /**
     * Invalid words typed as characters are refused with the same messages as text, and null is refused.
     */
    @Test
    void typedCharactersAreRefusedWithTheSameMessagesAsAString() {
        for (String words : List.of("", "   ", repeat(ABANDON, 23, ABANDON), repeat(ABANDON, 23, "NotAWord"), repeat(ABANDON, 22, "art"),
                repeat(ABANDON, 24, "art"))) {
            var fromString = assertThrows(CoordinationArgumentException.class, () -> RecoveryKey.fromWords(words));
            var fromChars = assertThrows(CoordinationArgumentException.class, () -> RecoveryKey.fromWords(words.toCharArray()));
            assertEquals(fromString.getMessage(), fromChars.getMessage(), words);
        }
        assertThrows(NullPointerException.class, () -> RecoveryKey.fromWords((char[]) null));
    }

    /**
     * The same words give the same public key and identity key, and different words give another.
     */
    @Test
    void theSameWordsAlwaysGiveTheSameKeyAndDifferentWordsGiveAnother() {
        String zero = repeat(ABANDON, 23, "art");
        String ones = repeat("zoo", 23, "vote");
        assertArrayEquals(RecoveryKey.fromWords(zero).publicKey(), RecoveryKey.fromWords(zero).publicKey());
        assertArrayEquals(RecoveryKey.fromWords(zero).identity().publicKeyEncoded(), RecoveryKey.fromWords(zero).publicKey());
        assertFalse(Arrays.equals(RecoveryKey.fromWords(zero).publicKey(), RecoveryKey.fromWords(ones).publicKey()));
    }

    /**
     * A generated key has 24 words that read back to the same key, and two generated keys differ.
     */
    @Test
    void aGeneratedKeyHasTwentyFourWordsThatReadBackToTheSameKey() {
        var generated = RecoveryKey.generate();
        List<String> words = generated.words();
        assertEquals(24, words.size());
        var back = RecoveryKey.fromWords(String.join(" ", words));
        assertEquals(words, back.words());
        assertArrayEquals(generated.publicKey(), back.publicKey());
        assertNotEquals(words, RecoveryKey.generate().words());
    }

    /**
     * A signature by the key's identity verifies with its public key and fails for other messages or keys, also after a
     * round trip through words.
     */
    @Test
    void theIdentitySignsAndThePublicKeyVerifies() throws Exception {
        var key = RecoveryKey.generate();
        byte[] message = "statement".getBytes(StandardCharsets.UTF_8);
        byte[] signature = key.identity().sign(message);
        assertTrue(NodeIdentity.verifySignature(key.publicKey(), message, signature));
        assertFalse(NodeIdentity.verifySignature(key.publicKey(), "other".getBytes(StandardCharsets.UTF_8), signature));
        assertFalse(NodeIdentity.verifySignature(RecoveryKey.generate().publicKey(), message, signature));
        var again = RecoveryKey.fromWords(String.join(" ", key.words()));
        assertTrue(NodeIdentity.verifySignature(key.publicKey(), message, again.identity().sign(message)));
    }

    /**
     * The bundled word list has 2048 sorted distinct words and the official checksum.
     */
    @Test
    void theWordListIsTheOfficialEnglishList() throws Exception {
        List<String> words;
        try (InputStream in = RecoveryKey.class.getResourceAsStream("bip39-english.txt")) {
            words = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
        }
        assertEquals(2048, words.size());
        assertEquals(words.stream().sorted().toList(), words);
        assertEquals(2048, words.stream().distinct().count());
        var joined = String.join("\n", words) + "\n";
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(joined.getBytes(StandardCharsets.UTF_8));
        assertEquals("2f5eed53a4727b4bf8880d8f3f199efc90e58503646d9ff8eff3a2ed3b24dbda", HexFormat.of().formatHex(digest));
    }

    // endregion

    // region Helpers

    /**
     * Builds a word list of a word repeated that many times followed by a last word.
     */
    private static String repeat(String word, int times, String last) {
        return (word + " ").repeat(times) + last;
    }

    /**
     * Builds the vector made of the eight-word phrase repeated three times, ending with the given word.
     */
    private static String eightThrice(String last) {
        var first = "legal winner thank year wave sausage worth useful";
        return first + " " + first + " legal winner thank year wave sausage worth " + last;
    }

    /** Official BIP-39 vectors for 256 bits of entropy. */
    static Stream<String> vectors() {
        return Stream.of(
                repeat(ABANDON, 23, "art"),
                eightThrice("title"),
                "letter advice cage absurd amount doctor acoustic avoid letter advice cage absurd amount doctor acoustic avoid"
                        + " letter advice cage absurd amount doctor acoustic bless",
                repeat("zoo", 23, "vote"));
    }

    // endregion
}
