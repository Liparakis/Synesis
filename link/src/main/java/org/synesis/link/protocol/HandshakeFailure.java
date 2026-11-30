package org.synesis.link.protocol;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * Bounded wire message used to close a rejected pre-session handshake.
 *
 * <p>The message is the magic, the version and the code ordinal; {@link HandshakeFailureCode#INCOMPATIBLE_VERSION}
 * adds the sender's two-byte compatibility number. Any other length is malformed.
 */
public final class HandshakeFailure {

    // region Constants

    /**
     * The format marker, ASCII {@code SLF1}.
     */
    private static final int MAGIC = 0x534C4631;

    /**
     * The only supported format version.
     */
    private static final int VERSION = 1;

    /**
     * Length of a message without a compatibility number.
     */
    private static final int PLAIN_BYTES = Integer.BYTES + 2;

    /**
     * Length of a message that carries the sender's compatibility number.
     */
    private static final int WITH_NUMBER_BYTES = PLAIN_BYTES + Short.BYTES;

    /**
     * Offset of the version byte.
     */
    private static final int VERSION_OFFSET = Integer.BYTES;

    /**
     * Offset of the code byte.
     */
    private static final int CODE_OFFSET = VERSION_OFFSET + 1;

    // endregion

    // region Fields

    /**
     * The failure category.
     */
    private final HandshakeFailureCode code;

    /**
     * The sender's compatibility number, or 0 when the code does not carry one.
     */
    private final int senderCompatibility;

    // endregion

    // region Constructors

    /**
     * Creates a failure message.
     *
     * @param code                the category
     * @param senderCompatibility the sender's number, or 0
     */
    private HandshakeFailure(HandshakeFailureCode code, int senderCompatibility) {
        this.code = Objects.requireNonNull(code, "failure code");
        this.senderCompatibility = senderCompatibility;
    }

    // endregion

    // region Factories

    /**
     * Creates a failure message.
     *
     * @param code stable category
     * @return immutable failure message
     */
    public static HandshakeFailure create(HandshakeFailureCode code) {
        return new HandshakeFailure(code, 0);
    }

    /**
     * Creates the failure for peers whose compatibility numbers differ. It carries the sender's number so the receiver
     * can name both.
     *
     * @param senderCompatibility the number of the build sending the failure
     * @return immutable failure message of code {@link HandshakeFailureCode#INCOMPATIBLE_VERSION}
     */
    public static HandshakeFailure incompatible(int senderCompatibility) {
        return new HandshakeFailure(HandshakeFailureCode.INCOMPATIBLE_VERSION, senderCompatibility);
    }

    /**
     * Decodes a failure message.
     *
     * @param encoded exactly encoded failure bytes
     * @return decoded failure
     * @throws IOException if the message is malformed
     */
    public static HandshakeFailure decode(byte[] encoded) throws IOException {
        if (encoded == null || encoded.length < PLAIN_BYTES) {
            throw new IOException("malformed handshake failure");
        }

        var buffer = ByteBuffer.wrap(encoded);
        var codes = HandshakeFailureCode.values();
        var ordinal = encoded[CODE_OFFSET] & 0xFF;
        if (buffer.getInt() != MAGIC || encoded[VERSION_OFFSET] != VERSION || ordinal >= codes.length) {
            throw new IOException("malformed handshake failure");
        }

        var code = codes[ordinal];
        var carriesNumber = code == HandshakeFailureCode.INCOMPATIBLE_VERSION;
        if (encoded.length != (carriesNumber ? WITH_NUMBER_BYTES : PLAIN_BYTES)) {
            throw new IOException("malformed handshake failure");
        }

        return carriesNumber ? incompatible(buffer.getShort(PLAIN_BYTES) & 0xFFFF) : create(code);
    }

    // endregion

    // region Public methods

    /**
     * Identifies this message type without allocating parser state.
     *
     * @param encoded bounded candidate bytes
     * @return whether the bytes begin with the failure magic
     */
    public static boolean looksLike(byte[] encoded) {
        return encoded != null && encoded.length >= Integer.BYTES && ByteBuffer.wrap(encoded).getInt() == MAGIC;
    }

    /**
     * Returns the canonical failure encoding: six bytes, or eight for {@link HandshakeFailureCode#INCOMPATIBLE_VERSION},
     * which adds the sender's compatibility number.
     *
     * @return encoded failure
     */
    public byte[] encoded() {
        var carriesNumber = code == HandshakeFailureCode.INCOMPATIBLE_VERSION;
        var buffer = ByteBuffer.allocate(carriesNumber ? WITH_NUMBER_BYTES : PLAIN_BYTES).putInt(MAGIC).put((byte) VERSION).put((byte) code.ordinal());
        if (carriesNumber) {
            buffer.putShort((short) senderCompatibility);
        }
        return buffer.array();
    }

    /**
     * Returns the failure category.
     *
     * @return failure code
     */
    public HandshakeFailureCode code() {
        return code;
    }

    /**
     * Converts this wire value to the public exception type.
     *
     * @param localCompatibility this build's compatibility number, named beside the sender's
     * @return categorized exception
     */
    public HandshakeException exception(int localCompatibility) {
        return code == HandshakeFailureCode.INCOMPATIBLE_VERSION ? new HandshakeException(localCompatibility, senderCompatibility) : new HandshakeException(code);
    }

    // endregion
}
