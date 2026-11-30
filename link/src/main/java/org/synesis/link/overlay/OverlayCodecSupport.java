package org.synesis.link.overlay;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.interfaces.XECPublicKey;
import java.security.spec.NamedParameterSpec;
import java.security.spec.XECPublicKeySpec;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.KDF;
import javax.crypto.KeyAgreement;
import javax.crypto.spec.HKDFParameterSpec;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.synesis.link.identity.NodeIdentity;

/**
 * Package-private validation and cryptographic helpers for the overlay wire records.
 *
 * <p>Validation of values to encode fails with {@link IllegalArgumentException}; decoding fails with
 * {@link IOException}. Every decoded record must re-encode to the same bytes, so signed bytes are never malleable.
 */
final class OverlayCodecSupport {

    // region Constants

    /**
     * Size of a raw node ID.
     */
    static final int NODE_ID_BYTES = 32;

    /**
     * Largest encoded public key.
     */
    static final int MAX_PUBLIC_KEY_BYTES = 256;

    /**
     * Size of an Ed25519 signature.
     */
    static final int SIGNATURE_BYTES = 64;

    /**
     * Size of a raw X25519 public key.
     */
    static final int X25519_PUBLIC_KEY_BYTES = 32;

    /**
     * Size of a key-agreement nonce.
     */
    static final int NONCE_BYTES = 32;

    /**
     * Size of a ChaCha20-Poly1305 nonce.
     */
    static final int AEAD_NONCE_BYTES = 12;

    /**
     * Size of a ChaCha20-Poly1305 tag.
     */
    static final int AEAD_TAG_BYTES = 16;

    /**
     * Largest end-to-end plaintext.
     */
    static final int MAX_PLAINTEXT_BYTES = 3_840;

    /**
     * Largest end-to-end ciphertext.
     */
    static final int MAX_CIPHERTEXT_BYTES = MAX_PLAINTEXT_BYTES + AEAD_TAG_BYTES;

    /**
     * Domain separator of the overlay protocol.
     */
    static final byte[] OVERLAY_DOMAIN = "synesis-overlay-v1".getBytes(StandardCharsets.US_ASCII);

    /**
     * Magic of an end-to-end envelope, ASCII {@code SLE1}.
     */
    private static final int SLE1_MAGIC = 0x534C4531;

    /**
     * Magic of a key-agreement record, ASCII {@code SLK1}.
     */
    private static final int SLK1_MAGIC = 0x534C4B31;

    /**
     * The textual prefix of a node ID.
     */
    private static final String NODE_ID_PREFIX = "sl1-";

    /**
     * Longest field a two-byte length prefix can describe.
     */
    private static final int MAX_FIELD_BYTES = 0xffff;

    /**
     * Nanoseconds per millisecond.
     */
    private static final int NANOS_PER_MILLI = 1_000_000;

    /**
     * HKDF-SHA256 can expand to at most 255 hash lengths.
     */
    private static final int MAX_HKDF_BYTES = 255 * 32;

    /**
     * The AEAD transformation.
     */
    private static final String AEAD = "ChaCha20-Poly1305";

    // endregion

    // region Constructors

    /**
     * Not instantiable: the class holds static helpers.
     */
    private OverlayCodecSupport() {
    }

    // endregion

    // region Validation

    /**
     * Checks a node ID's form.
     *
     * @param nodeId the node ID
     * @throws IllegalArgumentException when it is not a node ID
     */
    static void requireNodeId(String nodeId) {
        Objects.requireNonNull(nodeId, "node ID");
        if (!NodeIdentity.isNodeId(nodeId)) {
            throw new IllegalArgumentException("invalid node ID");
        }
    }

    /**
     * Checks an inner record is an end-to-end envelope or a key-agreement record.
     *
     * @param record the record
     * @throws IllegalArgumentException when it is truncated or of another type
     */
    static void requireLogicalRecord(byte[] record) {
        Objects.requireNonNull(record, "logical record");
        if (record.length < Integer.BYTES) {
            throw new IllegalArgumentException("logical record is truncated");
        }

        var magic = ByteBuffer.wrap(record).getInt();
        if (magic != SLE1_MAGIC && magic != SLK1_MAGIC) {
            throw new IllegalArgumentException("unsupported logical record type");
        }
    }

    /**
     * Checks an instant has millisecond precision, the precision the wire carries.
     *
     * @param value the instant
     * @param field the field name for messages
     * @throws IllegalArgumentException when it has finer precision
     */
    static void requireMillis(Instant value, String field) {
        Objects.requireNonNull(value, field);
        if (value.getNano() % NANOS_PER_MILLI != 0) {
            throw new IllegalArgumentException(field + " must have millisecond precision");
        }
    }

    // endregion

    // region Encoding

    /**
     * Returns the raw bytes of a node ID.
     *
     * @param nodeId the node ID
     * @return its 32 bytes
     */
    static byte[] nodeIdBytes(String nodeId) {
        requireNodeId(nodeId);
        return HexFormat.of().parseHex(nodeId.substring(NODE_ID_PREFIX.length()));
    }

    /**
     * Returns the node ID of raw bytes.
     *
     * @param bytes 32 bytes
     * @return the node ID
     * @throws IllegalArgumentException when there are not 32 bytes
     */
    static String nodeId(byte[] bytes) {
        Objects.requireNonNull(bytes, "node ID bytes");
        if (bytes.length != NODE_ID_BYTES) {
            throw new IllegalArgumentException("node ID must contain 32 bytes");
        }

        return NODE_ID_PREFIX + HexFormat.of().formatHex(bytes);
    }

    /**
     * Writes a UUID as two longs.
     *
     * @param output the stream
     * @param value  the UUID
     * @throws IOException when the stream fails
     */
    static void writeUuid(DataOutputStream output, UUID value) throws IOException {
        output.writeLong(value.getMostSignificantBits());
        output.writeLong(value.getLeastSignificantBits());
    }

    /**
     * Returns the 16 bytes of a UUID.
     *
     * @param value the UUID
     * @return its bytes
     */
    static byte[] uuidBytes(UUID value) {
        return encode(output -> writeUuid(output, value));
    }

    /**
     * Writes a non-empty bounded field with its two-byte length prefix.
     *
     * @param output the stream
     * @param bytes  the field
     * @param max    the largest length
     * @param field  the field name for messages
     * @throws IOException when the stream fails
     */
    static void writeBytes(DataOutputStream output, byte[] bytes, int max, String field) throws IOException {
        Objects.requireNonNull(bytes, field);
        if (bytes.length == 0 || bytes.length > max || bytes.length > MAX_FIELD_BYTES) {
            throw new IllegalArgumentException(field + " exceeds its bound");
        }

        output.writeShort(bytes.length);
        output.write(bytes);
    }

    /**
     * Writes the fields of one record into memory, which cannot fail with an I/O error.
     *
     * @param fields writes the fields
     * @return the bytes
     */
    static byte[] encode(FieldWriter fields) {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            fields.write(output);
        } catch (IOException impossible) {
            throw new AssertionError(impossible);
        }
        return bytes.toByteArray();
    }

    /**
     * Concatenates byte arrays.
     *
     * @param values the arrays
     * @return their concatenation
     */
    static byte[] concat(byte[]... values) {
        var length = 0;
        for (var value : values) {
            length = Math.addExact(length, Objects.requireNonNull(value, "value").length);
        }
        var result = ByteBuffer.allocate(length);
        for (var value : values) {
            result.put(value);
        }
        return result.array();
    }

    // endregion

    // region Decoding

    /**
     * Reads a UUID written by {@link #writeUuid}.
     *
     * @param input the stream
     * @return the UUID
     * @throws IOException when the stream ends
     */
    static UUID readUuid(DataInputStream input) throws IOException {
        return new UUID(input.readLong(), input.readLong());
    }

    /**
     * Reads a non-empty bounded length-prefixed field.
     *
     * @param input the stream
     * @param max   the largest length
     * @param field the field name for messages
     * @return the field
     * @throws IOException when the length is zero, too long, or beyond the remaining input
     */
    static byte[] readBytes(DataInputStream input, int max, String field) throws IOException {
        var length = input.readUnsignedShort();
        if (length == 0 || length > max || length > input.available()) {
            throw new IOException("invalid " + field + " length");
        }

        return input.readNBytes(length);
    }

    /**
     * Rejects input left after a record.
     *
     * @param input the stream
     * @throws IOException when bytes remain
     */
    static void requireNoTrailing(DataInputStream input) throws IOException {
        if (input.available() != 0) {
            throw new IOException("trailing overlay record bytes");
        }
    }

    /**
     * Rejects a decoded record whose canonical re-encoding differs from the input, which is what keeps signed bytes
     * non-malleable.
     *
     * @param reencoded the canonical re-encoding
     * @param original  the input
     * @param message   the failure message
     * @throws IOException when they differ
     */
    static void requireCanonical(byte[] reencoded, byte[] original, String message) throws IOException {
        if (!Arrays.equals(reencoded, original)) {
            throw new IOException(message);
        }
    }

    // endregion

    // region Cryptography

    /**
     * Returns the SHA-256 digest of bytes.
     *
     * @param bytes the bytes
     * @return the digest
     */
    static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError("SHA-256 is required by the Java platform", impossible);
        }
    }

    /**
     * Returns the raw little-endian public key of an X25519 key pair.
     *
     * @param keyPair the key pair
     * @return the 32-byte public key
     * @throws IllegalArgumentException when it is not an X25519 key pair
     */
    static byte[] x25519PublicKeyBytes(KeyPair keyPair) {
        if (!(keyPair.getPublic() instanceof XECPublicKey publicKey)) {
            throw new IllegalArgumentException("X25519 public key is required");
        }

        return littleEndian(publicKey.getU(), X25519_PUBLIC_KEY_BYTES);
    }

    /**
     * Derives an X25519 shared secret, refusing the all-zero result of a small-order peer key.
     *
     * @param privateKey      this side's private key
     * @param remotePublicKey the peer's raw public key
     * @return the shared secret
     * @throws GeneralSecurityException when the agreement fails or yields all zeros
     */
    static byte[] deriveSharedSecret(PrivateKey privateKey, byte[] remotePublicKey) throws GeneralSecurityException {
        var agreement = KeyAgreement.getInstance("X25519");
        agreement.init(privateKey);
        agreement.doPhase(x25519PublicKey(remotePublicKey), true);
        var sharedSecret = agreement.generateSecret();
        if (Arrays.equals(sharedSecret, new byte[sharedSecret.length])) {
            throw new GeneralSecurityException("X25519 produced an all-zero shared secret");
        }

        return sharedSecret;
    }

    /**
     * Derives key material with HKDF-SHA256.
     *
     * @param sharedSecret the input key material
     * @param salt         the salt
     * @param info         the context
     * @param length       the output length
     * @return the derived bytes
     * @throws GeneralSecurityException when derivation fails
     */
    static byte[] hkdf(byte[] sharedSecret, byte[] salt, byte[] info, int length) throws GeneralSecurityException {
        if (length <= 0 || length > MAX_HKDF_BYTES) {
            throw new IllegalArgumentException("invalid HKDF output length");
        }

        var parameters = HKDFParameterSpec.ofExtract().addSalt(salt).addIKM(sharedSecret).thenExpand(info, length);
        return KDF.getInstance("HKDF-SHA256").deriveData(parameters);
    }

    /**
     * Encrypts with ChaCha20-Poly1305.
     *
     * @param keyBytes  the key
     * @param nonce     the nonce, unique per key
     * @param aad       the authenticated data
     * @param plaintext the plaintext
     * @return the ciphertext with its tag
     * @throws GeneralSecurityException when encryption fails
     */
    static byte[] aeadEncrypt(byte[] keyBytes, byte[] nonce, byte[] aad, byte[] plaintext) throws GeneralSecurityException {
        return aead(Cipher.ENCRYPT_MODE, keyBytes, nonce, aad, plaintext);
    }

    /**
     * Decrypts and authenticates with ChaCha20-Poly1305.
     *
     * @param keyBytes   the key
     * @param nonce      the nonce
     * @param aad        the authenticated data
     * @param ciphertext the ciphertext with its tag
     * @return the plaintext
     * @throws GeneralSecurityException when authentication fails
     */
    static byte[] aeadDecrypt(byte[] keyBytes, byte[] nonce, byte[] aad, byte[] ciphertext) throws GeneralSecurityException {
        return aead(Cipher.DECRYPT_MODE, keyBytes, nonce, aad, ciphertext);
    }

    // endregion

    // region Private helpers

    /**
     * Runs one ChaCha20-Poly1305 operation.
     *
     * @param mode     {@link Cipher#ENCRYPT_MODE} or {@link Cipher#DECRYPT_MODE}
     * @param keyBytes the key
     * @param nonce    the nonce
     * @param aad      the authenticated data
     * @param input    the input
     * @return the output
     * @throws GeneralSecurityException when the operation fails
     */
    private static byte[] aead(int mode, byte[] keyBytes, byte[] nonce, byte[] aad, byte[] input) throws GeneralSecurityException {
        var cipher = Cipher.getInstance(AEAD);
        cipher.init(mode, new SecretKeySpec(keyBytes, "ChaCha20"), new IvParameterSpec(nonce));
        cipher.updateAAD(aad);
        return cipher.doFinal(input);
    }

    /**
     * Parses a raw little-endian X25519 public key.
     *
     * @param raw 32 bytes
     * @return the key
     * @throws GeneralSecurityException when the key cannot be built
     */
    private static PublicKey x25519PublicKey(byte[] raw) throws GeneralSecurityException {
        if (raw == null || raw.length != X25519_PUBLIC_KEY_BYTES) {
            throw new IllegalArgumentException("X25519 public key must contain 32 bytes");
        }

        var bigEndian = raw.clone();
        reverse(bigEndian);
        return KeyFactory.getInstance("X25519").generatePublic(new XECPublicKeySpec(NamedParameterSpec.X25519, new BigInteger(1, bigEndian)));
    }

    /**
     * Encodes a non-negative number as fixed-length little-endian bytes.
     *
     * @param value  the number
     * @param length the length
     * @return the bytes
     */
    private static byte[] littleEndian(BigInteger value, int length) {
        var bigEndian = value.toByteArray();
        var result = new byte[length];
        for (var index = 0; index < length; index++) {
            var source = bigEndian.length - 1 - index;
            result[index] = source >= 0 ? bigEndian[source] : 0;
        }
        return result;
    }

    /**
     * Reverses bytes in place.
     *
     * @param bytes the bytes
     */
    private static void reverse(byte[] bytes) {
        for (int left = 0, right = bytes.length - 1; left < right; left++, right--) {
            var value = bytes[left];
            bytes[left] = bytes[right];
            bytes[right] = value;
        }
    }

    // endregion

    /**
     * Writes the fields of one record.
     */
    @FunctionalInterface
    interface FieldWriter {

        /**
         * Writes the fields.
         *
         * @param output the stream
         * @throws IOException when the stream fails
         */
        void write(DataOutputStream output) throws IOException;
    }
}
