package org.synesis.projectrecord.domain;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Immutable bounded evidence reference included in a decision signature.
 *
 * <p>Kept as a class rather than a record so the digest array is copied in and out and compared by content.</p>
 */
@SuppressWarnings("ClassCanBeRecord")
public final class DecisionEvidence {

    // region Constants

    /**
     * Maximum UTF-8 size of the evidence kind.
     */
    static final int MAX_KIND_BYTES = 64;

    /**
     * Maximum UTF-8 size of the evidence reference.
     */
    static final int MAX_REFERENCE_BYTES = 1_024;

    // endregion

    // region Fields

    /**
     * Short evidence kind, such as {@code constraint}.
     */
    private final String kind;

    /**
     * What the evidence points at.
     */
    private final String reference;

    /**
     * SHA-256 digest of the referenced content.
     */
    private final byte[] digest;

    // endregion

    // region Constructors

    /**
     * Creates one evidence reference.
     *
     * @param kind      short evidence kind
     * @param reference bounded evidence reference
     * @param digest    exactly 32 SHA-256 bytes
     * @throws NullPointerException     if an argument is null
     * @throws IllegalArgumentException if a bound or digest length is invalid
     */
    public DecisionEvidence(String kind, String reference, byte[] digest) {
        this.kind = DecisionRecord.text(kind, MAX_KIND_BYTES, "kind");
        this.reference = DecisionRecord.text(reference, MAX_REFERENCE_BYTES, "reference");
        Objects.requireNonNull(digest, "digest");
        if (digest.length != DecisionRecord.DIGEST_BYTES) {
            throw new IllegalArgumentException("evidence digest must be 32 bytes");
        }
        this.digest = digest.clone();
    }

    // endregion

    // region Public methods

    /**
     * Returns the evidence kind, safe to display after newline escaping.
     *
     * @return evidence kind
     */
    public String kind() {
        return kind;
    }

    /**
     * Returns the evidence reference, safe to display after newline escaping.
     *
     * @return evidence reference
     */
    String reference() {
        return reference;
    }

    /**
     * Returns a copy of the SHA-256 evidence digest.
     *
     * @return digest bytes
     */
    public byte[] digest() {
        return digest.clone();
    }

    /**
     * Returns the lowercase hexadecimal evidence digest.
     *
     * @return digest text
     */
    public String digestHex() {
        return HexFormat.of().formatHex(digest);
    }

    /**
     * Compares kind, reference and digest bytes.
     *
     * @param other object to compare
     * @return true for evidence with the same content
     */
    @Override
    public boolean equals(Object other) {
        return other instanceof DecisionEvidence value && kind.equals(value.kind) && reference.equals(value.reference) && Arrays.equals(digest, value.digest);
    }

    /**
     * Hashes kind, reference and digest bytes, consistent with {@link #equals(Object)}.
     *
     * @return hash code
     */
    @Override
    public int hashCode() {
        return Objects.hash(kind, reference, Arrays.hashCode(digest));
    }

    // endregion
}
