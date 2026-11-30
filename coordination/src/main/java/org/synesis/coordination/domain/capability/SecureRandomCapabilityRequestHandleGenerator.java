package org.synesis.coordination.domain.capability;

import java.security.SecureRandom;
import org.synesis.coordination.exception.CoordinationNullException;

/**
 * Production implementation of {@link CapabilityRequestHandleGenerator} using {@link SecureRandom}.
 *
 * <p>Generates handles containing 128 bits (16 bytes) of cryptographic randomness,
 * formatted as {@code req_<BASE32_TOKEN>}.
 *
 * @since 1.0
 */
public final class SecureRandomCapabilityRequestHandleGenerator implements CapabilityRequestHandleGenerator {

    // region Constants

    /**
     * Crockford's base-32 alphabet: digits and capitals without I, L, O and U.
     */
    private static final char[] BASE32_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();

    /**
     * Random bytes per handle: 128 bits, above the 96 a handle requires.
     */
    private static final int TOKEN_BYTES = 16;

    // region Fields

    /**
     * The source of the handles' randomness.
     */
    private final SecureRandom random;

    // region Constructors

    /**
     * Creates a handle generator backed by a new {@link SecureRandom}.
     */
    public SecureRandomCapabilityRequestHandleGenerator() {
        this(new SecureRandom());
    }

    /**
     * Creates a handle generator backed by the supplied {@link SecureRandom}.
     *
     * @param random secure random instance
     */
    public SecureRandomCapabilityRequestHandleGenerator(SecureRandom random) {
        this.random = CoordinationNullException.requireNonNull(random, "random");
    }

    // region Public methods

    /**
     * Generates an opaque capability-request handle using the configured secure random source. Each byte becomes
     * two characters: its top five bits and its low three.
     *
     * @return a new handle
     */
    @Override
    public CapabilityRequestHandle generate() {
        var bytes = new byte[TOKEN_BYTES];
        random.nextBytes(bytes);
        var handle = new StringBuilder(CapabilityRequestHandle.PREFIX);
        for (var b : bytes) {
            var unsigned = b & 0xFF;
            handle.append(BASE32_ALPHABET[(unsigned >> 3) & 0x1F]);
            handle.append(BASE32_ALPHABET[unsigned & 0x07]);
        }
        return CapabilityRequestHandle.parse(handle.toString());
    }
}
