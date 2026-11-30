package org.synesis.link.identity;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The operator key of a project (ADR-0104, owner's decision 1): an Ed25519 key kept apart from the node key, used only
 * to sign the owner's decisions, and stored encrypted under a passphrase a person types at a terminal.
 *
 * <p>The node key cannot be protected this way, because the background server uses it unattended. This key is used
 * only by commands a person runs, so it can be: the private half is encrypted with AES-256-GCM under a key derived by
 * PBKDF2-HMAC-SHA-256 from the passphrase and a random salt, and the file never holds the passphrase or the private
 * key in the clear. The public half is stored in the clear, so a command can say which key it expects without
 * asking for the passphrase. The header, public key included, is authenticated: a changed byte fails to unlock.</p>
 *
 * <p>The passphrase is never read from an environment variable or a file here; the caller gets it from a person.
 * PBKDF2 is the JDK's own memory-light derivation, so its iteration count is the whole cost an attacker with a copy
 * of the file pays per guess; the default follows OWASP's figure for PBKDF2-HMAC-SHA-256. Every seal draws a fresh
 * salt and nonce, so a GCM nonce is never reused under one derived key.</p>
 */
public final class OperatorKeyStore {

    // region Constants

    /**
     * The iteration count a new key is written with.
     */
    public static final int DEFAULT_ITERATIONS = 600_000;

    /**
     * The file marker, {@code SOK1} in ASCII.
     */
    private static final int MAGIC = 0x534F4B31;

    /**
     * The format version written after {@link #MAGIC}.
     */
    private static final int FORMAT_VERSION = 1;

    /**
     * The shortest passphrase a new key may be sealed under.
     */
    private static final int MINIMUM_NEW_PASSPHRASE = 8;

    /**
     * The largest file this store reads.
     */
    private static final int MAX_FILE_BYTES = 4096;

    /**
     * The highest iteration count accepted, so a crafted file cannot make an unlock run for hours.
     */
    private static final int MAX_ITERATIONS = 10_000_000;

    /**
     * The largest public-key encoding accepted from a file.
     */
    private static final int MAX_PUBLIC_KEY_BYTES = 256;

    /**
     * PBKDF2 salt length.
     */
    private static final int SALT_BYTES = 16;

    /**
     * AES-GCM nonce length.
     */
    private static final int NONCE_BYTES = 12;

    /**
     * AES-GCM authentication tag length, in bits.
     */
    private static final int TAG_BITS = 128;

    /**
     * Derived AES key length, in bits.
     */
    private static final int KEY_BITS = 256;

    /**
     * The JDK name of the passphrase derivation.
     */
    private static final String KDF_ALGORITHM = "PBKDF2WithHmacSHA256";

    /**
     * The JDK name of the authenticated cipher.
     */
    private static final String CIPHER_ALGORITHM = "AES/GCM/NoPadding";

    /**
     * The key algorithm of the derived key.
     */
    private static final String KEY_ALGORITHM = "AES";

    /**
     * Infix of the name a restored-over key file is moved aside to, followed by a random UUID.
     */
    private static final String BEFORE_RESTORE_INFIX = ".before-restore-";

    /**
     * Source of salts and nonces.
     */
    private static final SecureRandom RANDOM = new SecureRandom();

    // endregion

    // region Fields

    /**
     * The key file.
     */
    private final Path file;

    /**
     * The PBKDF2 iteration count a key this store creates is written with.
     */
    private final int iterations;

    // endregion

    // region Constructors

    /**
     * Binds a store to one key file with the default cost; nothing is read or created.
     *
     * @param file the key file
     */
    public OperatorKeyStore(Path file) {
        this(file, DEFAULT_ITERATIONS);
    }

    /**
     * Binds a store to one key file with a chosen cost for a key it creates, which tests lower.
     *
     * @param file       the key file
     * @param iterations PBKDF2 iterations a new key is written with
     * @throws IllegalArgumentException when {@code iterations} is below 1 or above the supported bound
     */
    public OperatorKeyStore(Path file, int iterations) {
        this.file = Objects.requireNonNull(file, "file");
        if (iterations < 1 || iterations > MAX_ITERATIONS) {
            throw new IllegalArgumentException("iterations out of bounds");
        }

        this.iterations = iterations;
    }

    // endregion

    // region Public methods

    /**
     * Whether a key file exists.
     *
     * @return whether it does
     */
    public boolean exists() {
        return Files.isRegularFile(file);
    }

    /**
     * Returns the public half without the passphrase.
     *
     * @return the X.509-encoded public key
     * @throws IOException when the file is missing or malformed
     */
    public byte[] publicKey() throws IOException {
        return read().publicKey();
    }

    /**
     * Creates a random key, encrypted under the passphrase. Never replaces a key: a lost passphrase is recovered with
     * {@link #restore} from the key's recovery words, never by an overwritten file.
     *
     * @param passphrase what the person typed; the caller clears it
     * @return the new identity, unlocked
     * @throws IOException              when a key file exists already or cannot be written
     * @throws GeneralSecurityException when the key cannot be generated or encrypted
     */
    public NodeIdentity create(char[] passphrase) throws IOException, GeneralSecurityException {
        return create(passphrase, NodeIdentity.generate());
    }

    /**
     * Stores a key made elsewhere, such as from a person's recovery words, encrypted under the passphrase. Never replaces
     * a key.
     *
     * @param passphrase what the person typed; the caller clears it
     * @param identity   the key to store
     * @return the identity
     * @throws IOException              when a key file exists already or cannot be written
     * @throws GeneralSecurityException when the key cannot be encrypted
     */
    public NodeIdentity create(char[] passphrase, NodeIdentity identity) throws IOException, GeneralSecurityException {
        requireNewPassphrase(passphrase);
        if (Files.exists(file)) {
            throw new FileAlreadyExistsException(file.toString());
        }

        KeyFiles.writeNew(file, seal(passphrase, identity));
        return identity;
    }

    /**
     * Stores a key a person restored from its recovery words, under a new passphrase. A file already here is moved
     * aside, never deleted: it may hold another key, and a lost key is lost for good.
     *
     * @param passphrase the new passphrase; the caller clears it
     * @param identity   the restored key
     * @throws IOException              when the file cannot be moved or written
     * @throws GeneralSecurityException when the key cannot be encrypted
     */
    public void restore(char[] passphrase, NodeIdentity identity) throws IOException, GeneralSecurityException {
        requireNewPassphrase(passphrase);
        var sealed = seal(passphrase, identity);
        if (Files.exists(file)) {
            Files.move(file, file.resolveSibling(file.getFileName() + BEFORE_RESTORE_INFIX + UUID.randomUUID()));
        }
        KeyFiles.writeNew(file, sealed);
    }

    /**
     * Unlocks the key.
     *
     * @param passphrase what the person typed; the caller clears it
     * @return the identity
     * @throws OperatorKeyException     {@code OPERATOR_PASSPHRASE_WRONG} when the passphrase does not open the file,
     *                                  or the file was changed
     * @throws IOException              when the file is missing or malformed
     * @throws GeneralSecurityException when the key material is invalid
     */
    public NodeIdentity unlock(char[] passphrase) throws IOException, GeneralSecurityException {
        requirePassphrase(passphrase);
        var stored = read();
        byte[] privateKey;
        try {
            privateKey = cipher(Cipher.DECRYPT_MODE, passphrase, stored.iterations(), stored.salt(), stored.nonce(), stored.header()).doFinal(stored.sealed());
        } catch (AEADBadTagException wrong) {
            throw new OperatorKeyException("OPERATOR_PASSPHRASE_WRONG");
        }

        try {
            return NodeIdentity.fromEncoded(stored.publicKey(), privateKey);
        } finally {
            Arrays.fill(privateKey, (byte) 0);
        }
    }

    // endregion

    // region Passphrase rules

    /**
     * Requires a passphrase to be present.
     *
     * @param passphrase what the person typed
     * @throws IllegalArgumentException when it is missing or empty
     */
    private static void requirePassphrase(char[] passphrase) {
        if (passphrase == null || passphrase.length == 0) {
            throw new IllegalArgumentException("passphrase must not be empty");
        }
    }

    /**
     * Requires a passphrase long enough to seal a new key under.
     *
     * @param passphrase what the person typed
     * @throws OperatorKeyException {@code OPERATOR_PASSPHRASE_TOO_SHORT} when it is shorter than the minimum
     */
    private static void requireNewPassphrase(char[] passphrase) throws OperatorKeyException {
        requirePassphrase(passphrase);
        if (passphrase.length < MINIMUM_NEW_PASSPHRASE) {
            throw new OperatorKeyException("OPERATOR_PASSPHRASE_TOO_SHORT");
        }
    }

    // endregion

    // region Encryption

    /**
     * Encrypts the private key under the passphrase with a fresh salt and nonce.
     *
     * @param passphrase the passphrase
     * @param identity   the key to seal
     * @return the complete file content
     * @throws IOException              never, since the output is in memory
     * @throws GeneralSecurityException when encryption fails
     */
    private byte[] seal(char[] passphrase, NodeIdentity identity) throws IOException, GeneralSecurityException {
        var salt = randomBytes(SALT_BYTES);
        var nonce = randomBytes(NONCE_BYTES);
        var header = header(iterations, salt, nonce, identity.publicKeyEncoded());
        var privateKey = identity.privateKeyEncodedForStore();
        byte[] sealed;
        try {
            sealed = cipher(Cipher.ENCRYPT_MODE, passphrase, iterations, salt, nonce, header).doFinal(privateKey);
        } finally {
            Arrays.fill(privateKey, (byte) 0);
        }

        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.write(header);
            out.writeInt(sealed.length);
            out.write(sealed);
        }
        return bytes.toByteArray();
    }

    /**
     * Returns a cipher keyed from the passphrase and bound to the header as associated data.
     *
     * @param mode       {@link Cipher#ENCRYPT_MODE} or {@link Cipher#DECRYPT_MODE}
     * @param passphrase the passphrase
     * @param iterations the PBKDF2 iteration count
     * @param salt       the PBKDF2 salt
     * @param nonce      the GCM nonce
     * @param header     the authenticated header
     * @return the initialised cipher
     * @throws GeneralSecurityException when the derivation or cipher is unavailable
     */
    private static Cipher cipher(int mode, char[] passphrase, int iterations, byte[] salt, byte[] nonce, byte[] header) throws GeneralSecurityException {
        var spec = new PBEKeySpec(passphrase, salt, iterations, KEY_BITS);
        try {
            var key = SecretKeyFactory.getInstance(KDF_ALGORITHM).generateSecret(spec).getEncoded();
            try {
                var cipher = Cipher.getInstance(CIPHER_ALGORITHM);
                cipher.init(mode, new SecretKeySpec(key, KEY_ALGORITHM), new GCMParameterSpec(TAG_BITS, nonce));
                cipher.updateAAD(header);
                return cipher;
            } finally {
                Arrays.fill(key, (byte) 0);
            }
        } finally {
            spec.clearPassword();
        }
    }

    /**
     * Returns fresh random bytes.
     *
     * @param length how many
     * @return the bytes
     */
    private static byte[] randomBytes(int length) {
        var bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    // endregion

    // region File format

    /**
     * Encodes the authenticated header: marker, version, cost, salt, nonce and the length-prefixed public key.
     *
     * @param iterations the PBKDF2 iteration count
     * @param salt       the PBKDF2 salt
     * @param nonce      the GCM nonce
     * @param publicKey  the X.509 public key
     * @return the header bytes
     * @throws IOException never, since the output is in memory
     */
    private static byte[] header(int iterations, byte[] salt, byte[] nonce, byte[] publicKey) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(MAGIC);
            out.writeInt(FORMAT_VERSION);
            out.writeInt(iterations);
            out.write(salt);
            out.write(nonce);
            out.writeInt(publicKey.length);
            out.write(publicKey);
        }
        return bytes.toByteArray();
    }

    /**
     * Reads and bounds the key file, checking every length before reading what it covers.
     *
     * @return the parsed file
     * @throws IOException when the file is missing, oversized, unknown, truncated or has trailing bytes
     */
    private Stored read() throws IOException {
        var bytes = Files.readAllBytes(file);
        if (bytes.length > MAX_FILE_BYTES) {
            throw new IOException("operator key file exceeds the supported bound");
        }

        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readInt() != MAGIC || in.readInt() != FORMAT_VERSION) {
                throw new IOException("unsupported operator key file");
            }

            var count = in.readInt();
            if (count < 1 || count > MAX_ITERATIONS) {
                throw new IOException("invalid operator key cost");
            }

            var salt = in.readNBytes(SALT_BYTES);
            var nonce = in.readNBytes(NONCE_BYTES);
            var publicLength = in.readInt();
            if (salt.length != SALT_BYTES || nonce.length != NONCE_BYTES || publicLength <= 0 || publicLength > MAX_PUBLIC_KEY_BYTES || publicLength > in.available()) {
                throw new IOException("invalid operator key file");
            }

            var publicKey = in.readNBytes(publicLength);
            var sealedLength = in.readInt();
            if (sealedLength <= 0 || sealedLength > in.available()) {
                throw new IOException("invalid operator key file");
            }

            var sealed = in.readNBytes(sealedLength);
            if (in.available() != 0) {
                throw new IOException("trailing operator key file data");
            }

            return new Stored(header(count, salt, nonce, publicKey), count, salt, nonce, publicKey, sealed);
        }
    }

    /**
     * One parsed key file.
     *
     * @param header     the authenticated header, re-encoded from the parsed fields
     * @param iterations the PBKDF2 iteration count
     * @param salt       the PBKDF2 salt
     * @param nonce      the GCM nonce
     * @param publicKey  the X.509 public key
     * @param sealed     the encrypted private key and its tag
     */
    private record Stored(byte[] header, int iterations, byte[] salt, byte[] nonce, byte[] publicKey, byte[] sealed) {
    }

    // endregion
}
