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
import java.util.Arrays;
import java.util.Objects;

/**
 * Keeps one node identity in a versioned binary file, written once and never replaced.
 *
 * <p>The file holds the private key in the clear, because the background server signs with it unattended; it is
 * therefore created readable only by its owner (see {@link KeyFiles}). Every length is bounded before it is read,
 * and a file with trailing bytes is refused. The store is thread-confined.</p>
 *
 * @since 1.0
 */
public final class FileIdentityStore {

    // region Constants

    /**
     * The largest file, and so the largest key encoding, this store reads.
     */
    private static final int MAX_FILE_BYTES = 32_768;

    /**
     * The format version written after {@link #MAGIC}.
     */
    private static final int FORMAT_VERSION = 1;

    /**
     * The file marker, {@code SLID} in ASCII.
     */
    private static final int MAGIC = 0x534C4944;

    // endregion

    // region Fields

    /**
     * The identity file.
     */
    private final Path path;

    // endregion

    // region Constructors

    /**
     * Creates a store for one identity file.
     *
     * @param path target file; it is not read or created by this constructor
     * @throws NullPointerException if {@code path} is {@code null}
     */
    public FileIdentityStore(Path path) {
        this.path = Objects.requireNonNull(path, "path");
    }

    // endregion

    // region Public methods

    /**
     * Loads and validates the bounded identity record.
     *
     * @return stored identity
     * @throws IOException              if the file is absent, unreadable, oversized, or malformed
     * @throws GeneralSecurityException if encoded keys are invalid
     */
    public NodeIdentity load() throws IOException, GeneralSecurityException {
        var bytes = Files.readAllBytes(path);
        try {
            return decode(bytes);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    /**
     * Writes an identity, refusing to replace one already stored.
     *
     * @param identity identity to save
     * @throws FileAlreadyExistsException if the target exists, also when another writer created it first
     * @throws IOException                if writing fails
     */
    public void save(NodeIdentity identity) throws IOException {
        Objects.requireNonNull(identity, "identity");
        if (Files.exists(path)) {
            throw new FileAlreadyExistsException(path.toString());
        }

        var bytes = encode(identity);
        try {
            KeyFiles.writeNew(path, bytes);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    // endregion

    // region Codec

    /**
     * Encodes the identity record: marker, version, then the public and private key encodings, each length-prefixed.
     *
     * @param identity the identity to encode
     * @return the file content, which holds the private key; the caller clears it
     * @throws IOException never, since the output is in memory
     */
    private static byte[] encode(NodeIdentity identity) throws IOException {
        var publicKey = identity.publicKeyEncoded();
        var privateKey = identity.privateKeyEncodedForStore();
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            output.writeInt(MAGIC);
            output.writeInt(FORMAT_VERSION);
            output.writeInt(publicKey.length);
            output.write(publicKey);
            output.writeInt(privateKey.length);
            output.write(privateKey);
        } finally {
            Arrays.fill(privateKey, (byte) 0);
        }
        return bytes.toByteArray();
    }

    /**
     * Decodes an identity record, refusing an oversized, unknown, truncated or trailing one.
     *
     * @param bytes the file content
     * @return the identity
     * @throws IOException              if the record is malformed
     * @throws GeneralSecurityException if the key encodings are invalid
     */
    private static NodeIdentity decode(byte[] bytes) throws IOException, GeneralSecurityException {
        if (bytes.length > MAX_FILE_BYTES) {
            throw new IOException("identity file exceeds the supported bound");
        }

        try (var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (input.readInt() != MAGIC || input.readInt() != FORMAT_VERSION) {
                throw new IOException("unsupported identity file format");
            }

            var publicKey = readBounded(input);
            var privateKey = readBounded(input);
            try {
                if (input.available() != 0) {
                    throw new IOException("trailing identity file data");
                }

                return NodeIdentity.fromEncoded(publicKey, privateKey);
            } finally {
                Arrays.fill(privateKey, (byte) 0);
            }
        }
    }

    /**
     * Reads one length-prefixed field, checking the length against what remains before reading it.
     *
     * @param input the record
     * @return the field bytes
     * @throws IOException if the length is not positive or exceeds the remaining bytes
     */
    private static byte[] readBounded(DataInputStream input) throws IOException {
        var length = input.readInt();
        if (length <= 0 || length > MAX_FILE_BYTES || length > input.available()) {
            throw new IOException("invalid identity key length");
        }

        return input.readNBytes(length);
    }

    // endregion
}
