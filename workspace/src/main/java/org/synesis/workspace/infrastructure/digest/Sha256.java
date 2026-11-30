package org.synesis.workspace.infrastructure.digest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Computes lower-case hexadecimal SHA-256 digests for persisted identifiers and fingerprints.
 */
public final class Sha256 {

    // region Constants

    /**
     * The JCA name of the algorithm.
     */
    private static final String ALGORITHM = "SHA-256";

    /**
     * Bytes read from a file per digest update.
     */
    private static final int BUFFER_BYTES = 8192;

    // endregion

    // region Constructors

    /**
     * Prevents instantiation of this static utility.
     */
    private Sha256() {
    }

    // endregion

    // region Public methods

    /**
     * Returns a fresh SHA-256 digest for callers that hash several inputs incrementally.
     *
     * @return a new SHA-256 message digest
     * @throws IllegalStateException if the JVM lacks SHA-256, which the Java platform guarantees
     */
    public static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance(ALGORITHM);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required of every Java platform implementation", impossible);
        }
    }

    /**
     * Hashes bytes.
     *
     * @param bytes the content to hash
     * @return the 64-character lower-case hexadecimal digest
     */
    public static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(newDigest().digest(bytes));
    }

    /**
     * Hashes the UTF-8 encoding of text.
     *
     * @param text the text to hash
     * @return the 64-character lower-case hexadecimal digest
     */
    public static String hex(String text) {
        return hex(text.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Hashes the content of a file without loading it whole.
     *
     * @param file the file to hash
     * @return the 64-character lower-case hexadecimal digest
     * @throws IOException if the file cannot be read
     */
    public static String hex(Path file) throws IOException {
        var digest = newDigest();
        try (var input = Files.newInputStream(file)) {
            var buffer = new byte[BUFFER_BYTES];
            for (int count; (count = input.read(buffer)) >= 0;) {
                digest.update(buffer, 0, count);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    // endregion
}
