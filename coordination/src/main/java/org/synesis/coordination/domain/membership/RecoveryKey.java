package org.synesis.coordination.domain.membership;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Serial;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.spec.NamedParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.synesis.coordination.exception.CoordinationArgumentException;
import org.synesis.link.identity.NodeIdentity;

/**
 * The project's recovery key (ADR-0098 step 6, designer item 11): 256 random bits shown once as 24 BIP-39 English
 * words and stored nowhere. The words give the bits back, checked by BIP-39's 8-bit checksum; SHA-256 over a fixed
 * domain and the bits is the 32-byte Ed25519 seed, so the same words always give the same key. Its public half goes in
 * {@code PROJECT_SHARED} or {@code OWNER_CHANGED}; the private half exists only while a person types the words.
 */
public final class RecoveryKey {

    // region Constants

    /**
     * Random bits of a key, in bytes.
     */
    private static final int ENTROPY_BYTES = 32;

    /**
     * Words a key is written as.
     */
    private static final int WORDS = 24;

    /**
     * Bits each word carries: its position in the 2048-word list.
     */
    private static final int BITS_PER_WORD = 11;

    /**
     * Words on the BIP-39 list.
     */
    private static final int LIST_SIZE = 2048;

    /**
     * Domain separator hashed with the bits to give the seed.
     */
    private static final byte[] DOMAIN = "synesis/recovery-key/v1".getBytes(StandardCharsets.US_ASCII);

    /**
     * The BIP-39 English word list, in its order.
     */
    private static final List<String> LIST = readList();

    /**
     * Each word's position in {@link #LIST}.
     */
    private static final Map<String, Integer> INDEX = index(LIST);

    // region Fields

    /**
     * The key's random bits, owned by this key.
     */
    private final byte[] entropy;

    // region Constructors

    /**
     * Holds a copy of the bits.
     *
     * @param entropy {@link #ENTROPY_BYTES} random bytes
     */
    private RecoveryKey(byte[] entropy) {
        this.entropy = entropy.clone();
    }

    // region Public methods

    /**
     * Makes a new recovery key from fresh random bits.
     *
     * @return the key
     */
    public static RecoveryKey generate() {
        var entropy = new byte[ENTROPY_BYTES];
        new SecureRandom().nextBytes(entropy);
        return new RecoveryKey(entropy);
    }

    /**
     * Reads a recovery key back from its words, in any letter case and with any spacing between them.
     *
     * @param words the 24 words
     * @return the key
     * @throws CoordinationArgumentException when a word is not on the list, there are not 24, or the checksum fails
     */
    public static RecoveryKey fromWords(String words) {
        var given = Arrays.stream(Objects.requireNonNull(words, "words").trim().toLowerCase(Locale.ROOT).split("\\s+"))
                .filter(word -> !word.isEmpty()).toList();
        if (given.size() != WORDS) {
            throw new CoordinationArgumentException("RECOVERY_WORDS_COUNT: expected 24 words, got " + given.size());
        }

        // 24 words of 11 bits: 256 bits of entropy, then the first 8 bits of its SHA-256
        var bits = new byte[ENTROPY_BYTES + 1];
        var position = 0;
        for (var word : given) {
            var value = INDEX.get(word);
            if (value == null) {
                throw new CoordinationArgumentException("RECOVERY_WORD_UNKNOWN: " + word);
            }

            for (var bit = BITS_PER_WORD - 1; bit >= 0; bit--, position++) {
                if ((value >> bit & 1) == 1) {
                    bits[position / Byte.SIZE] |= (byte) (0x80 >>> position % Byte.SIZE);
                }
            }
        }

        var entropy = Arrays.copyOf(bits, ENTROPY_BYTES);
        var checksum = bits[ENTROPY_BYTES];
        Arrays.fill(bits, (byte) 0);
        if (sha256(entropy)[0] != checksum) {
            throw new CoordinationArgumentException("RECOVERY_WORDS_CHECKSUM: the words have a typo or are in the wrong order");
        }

        return new RecoveryKey(entropy);
    }

    /**
     * The words a person writes down.
     *
     * @return 24 words from the BIP-39 English list
     */
    public List<String> words() {
        var bits = Arrays.copyOf(entropy, ENTROPY_BYTES + 1);
        bits[ENTROPY_BYTES] = sha256(entropy)[0];
        var words = new ArrayList<String>(WORDS);
        for (var word = 0; word < WORDS; word++) {
            var value = 0;
            for (var bit = 0; bit < BITS_PER_WORD; bit++) {
                var position = word * BITS_PER_WORD + bit;
                value = value << 1 | (bits[position / Byte.SIZE] >> (Byte.SIZE - 1 - position % Byte.SIZE) & 1);
            }
            words.add(LIST.get(value));
        }
        Arrays.fill(bits, (byte) 0);
        return List.copyOf(words);
    }

    /**
     * The key itself, the same for the same words.
     *
     * @return a signing identity holding the recovery key
     * @throws IllegalStateException when this runtime has no Ed25519
     */
    public NodeIdentity identity() {
        var material = concat(DOMAIN, entropy);
        var seed = sha256(material);
        Arrays.fill(material, (byte) 0);
        try {
            var generator = KeyPairGenerator.getInstance("Ed25519");
            // The generator draws exactly the 32-byte private key from this source
            generator.initialize(NamedParameterSpec.ED25519, new FixedSeed(seed));
            return NodeIdentity.from(generator.generateKeyPair());
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException("Ed25519 is not available", unavailable);
        } finally {
            Arrays.fill(seed, (byte) 0);
        }
    }

    /**
     * The recovery key's public half, as {@code PROJECT_SHARED} and {@code OWNER_CHANGED} carry it.
     *
     * @return the X.509-encoded public key
     */
    public byte[] publicKey() {
        return identity().publicKeyEncoded();
    }

    // region Private helpers

    /**
     * Computes the SHA-256 digest of some bytes.
     *
     * @param data the bytes
     * @return the digest
     */
    private static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (GeneralSecurityException missing) {
            throw new IllegalStateException(missing);
        }
    }

    /**
     * Joins two byte arrays.
     *
     * @param left  the first part
     * @param right the second part
     * @return a new array holding both
     */
    private static byte[] concat(byte[] left, byte[] right) {
        var joined = Arrays.copyOf(left, left.length + right.length);
        System.arraycopy(right, 0, joined, left.length, right.length);
        return joined;
    }

    /**
     * Reads the bundled BIP-39 English word list.
     *
     * @return the 2048 words in their order
     * @throws IllegalStateException when the list is missing or does not hold 2048 words
     * @throws UncheckedIOException  when it cannot be read
     */
    private static List<String> readList() {
        try (var in = RecoveryKey.class.getResourceAsStream("bip39-english.txt")) {
            if (in == null) {
                throw new IllegalStateException("the BIP-39 word list is missing");
            }

            var words = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)).lines().map(String::trim)
                    .filter(line -> !line.isEmpty()).toList();
            if (words.size() != LIST_SIZE) {
                throw new IllegalStateException("the BIP-39 word list has " + words.size() + " words");
            }

            return words;
        } catch (IOException unreadable) {
            throw new UncheckedIOException(unreadable);
        }
    }

    /**
     * Maps each word of a list to its position.
     *
     * @param list the words
     * @return each word's position
     */
    private static Map<String, Integer> index(List<String> list) {
        var index = new HashMap<String, Integer>();
        for (var position = 0; position < list.size(); position++) {
            index.put(list.get(position), position);
        }
        return Map.copyOf(index);
    }

    // region Nested types

    /**
     * A random source that returns one fixed seed, so key generation is deterministic.
     */
    private static final class FixedSeed extends SecureRandom {

        /**
         * Version of the serialized form.
         */
        @Serial
        private static final long serialVersionUID = 1L;

        /**
         * The seed every request is answered with.
         */
        private final byte[] seed;

        /**
         * Holds a copy of the seed.
         *
         * @param seed the seed
         */
        private FixedSeed(byte[] seed) {
            this.seed = seed.clone();
        }

        /**
         * Fills the request with the seed.
         *
         * @param bytes the request, which must be exactly as long as the seed
         * @throws IllegalStateException when the generator asks for another length
         */
        @Override
        public void nextBytes(byte[] bytes) {
            if (bytes.length != seed.length) {
                throw new IllegalStateException("the generator asked for " + bytes.length + " bytes");
            }

            System.arraycopy(seed, 0, bytes, 0, bytes.length);
        }
    }
}
