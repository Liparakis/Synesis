package org.synesis.link.identity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;

/**
 * Loads or creates the one long-term identity of a profile directory.
 *
 * <p>Creation never replaces an existing identity, and a corrupt or inconsistent profile fails closed. The private
 * file is owned by {@link FileIdentityStore}; a public metadata file is written beside it for inspection and must
 * match the loaded identity byte for byte.</p>
 *
 * @since 1.0
 */
public final class IdentityBootstrap {

    // region Constants

    /**
     * The private identity file, relative to the profile directory.
     */
    private static final String PRIVATE_FILE = "identity.bin";

    /**
     * The public metadata file, relative to the profile directory.
     */
    private static final String PUBLIC_FILE = "identity.pub";

    /**
     * The variable that points a test or lab at its own profile directory.
     */
    private static final String PROFILE_VARIABLE = "SYNESIS_LINK_PROFILE";

    /**
     * The Windows variable naming the per-user local application data directory.
     */
    private static final String LOCAL_APP_DATA_VARIABLE = "LOCALAPPDATA";

    /**
     * Owner-only permissions for the metadata file on a POSIX file system.
     */
    private static final Set<PosixFilePermission> OWNER_ONLY = Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);

    /**
     * Inspection detail: no identity exists yet.
     */
    private static final String IDENTITY_MISSING = "IDENTITY_MISSING";

    /**
     * Inspection detail: the profile directory cannot be read or written.
     */
    private static final String PROFILE_INACCESSIBLE = "PROFILE_INACCESSIBLE";

    /**
     * Inspection detail: the identity and its metadata load and agree.
     */
    private static final String IDENTITY_VALID = "IDENTITY_VALID";

    /**
     * Inspection detail: the identity or its metadata is unreadable, malformed or inconsistent.
     */
    private static final String IDENTITY_CORRUPT = "IDENTITY_CORRUPT";

    // endregion

    // region Fields

    /**
     * The profile directory.
     */
    private final Path directory;

    // endregion

    // region Constructors

    /**
     * Creates a bootstrapper rooted at one profile directory.
     *
     * @param directory profile directory
     */
    public IdentityBootstrap(Path directory) {
        this.directory = Objects.requireNonNull(directory, "directory");
    }

    // endregion

    // region Public methods

    /**
     * Returns the platform-local default Synesis profile directory: {@code SYNESIS_LINK_PROFILE} when set, else
     * {@code %LOCALAPPDATA%\Synesis\Link} on Windows, else {@code ~/.synesis/link}.
     *
     * @return default profile directory
     */
    public static Path defaultDirectory() {
        var testProfile = System.getenv(PROFILE_VARIABLE);
        if (testProfile != null && !testProfile.isBlank()) {
            return Path.of(testProfile);
        }

        var local = System.getenv(LOCAL_APP_DATA_VARIABLE);
        return local == null || local.isBlank()
                ? Path.of(System.getProperty("user.home"), ".synesis", "link")
                : Path.of(local, "Synesis", "Link");
    }

    /**
     * Loads a valid existing identity or creates one on first use.
     *
     * @return immutable identity and whether it was newly created
     * @throws IOException              if storage is missing, corrupt, or inconsistent
     * @throws GeneralSecurityException if key material is invalid
     */
    public Result loadOrCreate() throws IOException, GeneralSecurityException {
        Files.createDirectories(directory);
        var store = new FileIdentityStore(directory.resolve(PRIVATE_FILE));
        // A file whose existence cannot be determined is loaded, and so fails, rather than overwritten
        if (!Files.notExists(directory.resolve(PRIVATE_FILE))) {
            return loadExisting(store);
        }

        var created = NodeIdentity.generate();
        try {
            store.save(created);
        } catch (FileAlreadyExistsException concurrentCreation) {
            return loadExisting(store);
        }
        writeMetadata(created);
        return new Result(created, true);
    }

    /**
     * Inspects profile and existing identity state without creating or changing any path or file.
     *
     * @return read-only inspection result with redacted detail
     */
    public Inspection inspect() {
        var absolute = directory.toAbsolutePath();
        try {
            if (Files.notExists(absolute)) {
                var parent = absolute.getParent();
                var accessible = parent != null && Files.isDirectory(parent) && Files.isReadable(parent) && Files.isWritable(parent);
                return new Inspection(accessible, false, true, "", IDENTITY_MISSING);
            }

            if (!Files.isDirectory(absolute) || !Files.isReadable(absolute) || !Files.isWritable(absolute)) {
                return new Inspection(false, false, false, "", PROFILE_INACCESSIBLE);
            }

            var privatePath = absolute.resolve(PRIVATE_FILE);
            if (Files.notExists(privatePath)) {
                return new Inspection(true, false, true, "", IDENTITY_MISSING);
            }

            var identity = new FileIdentityStore(privatePath).load();
            requireMetadata(identity);
            return new Inspection(true, true, true, identity.nodeId(), IDENTITY_VALID);
        } catch (Exception failure) {
            // Any failure to read or match is reported as corruption, without the detail, which could name key bytes
            return new Inspection(true, true, false, "", IDENTITY_CORRUPT);
        }
    }

    // endregion

    // region Metadata

    /**
     * Loads the stored identity, writing its metadata file if a crash left only the private file.
     *
     * @param store the profile's identity store
     * @return the identity, not newly created
     * @throws IOException              if the identity or its metadata is unreadable or inconsistent
     * @throws GeneralSecurityException if key material is invalid
     */
    private Result loadExisting(FileIdentityStore store) throws IOException, GeneralSecurityException {
        var loaded = store.load();
        if (Files.notExists(directory.resolve(PUBLIC_FILE))) {
            writeMetadata(loaded);
        }
        requireMetadata(loaded);
        return new Result(loaded, false);
    }

    /**
     * Returns the exact metadata text an identity has.
     *
     * @param identity the identity
     * @return the version line, node ID line and hexadecimal public-key line
     */
    private static String metadata(NodeIdentity identity) {
        return "version=1\nnodeId=" + identity.nodeId() + "\npublicKey=" + HexFormat.of().formatHex(identity.publicKeyEncoded()) + "\n";
    }

    /**
     * Writes the metadata file, which must not exist yet.
     *
     * @param identity the identity it describes
     * @throws IOException if the file exists or cannot be written
     */
    private void writeMetadata(NodeIdentity identity) throws IOException {
        var path = directory.resolve(PUBLIC_FILE);
        Files.writeString(path, metadata(identity), StandardCharsets.US_ASCII, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        try {
            Files.setPosixFilePermissions(path, OWNER_ONLY);
        } catch (UnsupportedOperationException notPosix) {
            // Windows and other non-POSIX stores enforce permissions differently
        }
    }

    /**
     * Requires the metadata file to exist and to describe exactly this identity.
     *
     * @param identity the loaded identity
     * @throws IOException if the file is missing, unreadable or describes another identity
     */
    private void requireMetadata(NodeIdentity identity) throws IOException {
        var path = directory.resolve(PUBLIC_FILE);
        if (Files.notExists(path)) {
            throw new IOException("local identity metadata is missing");
        }

        if (!metadata(identity).equals(Files.readString(path, StandardCharsets.US_ASCII))) {
            throw new IOException("local identity metadata is inconsistent");
        }
    }

    // endregion

    // region Results

    /**
     * Result of one load-or-create operation.
     *
     * @param identity loaded or created identity
     * @param created  whether the identity was created during this operation
     */
    public record Result(NodeIdentity identity, boolean created) {

        /**
         * Validates the non-null identity result.
         */
        public Result {
            Objects.requireNonNull(identity, "identity");
        }
    }

    /**
     * Read-only profile inspection with no secret material.
     *
     * @param profileAccessible whether the profile can support local access
     * @param identityPresent   whether a private identity file exists
     * @param identityValid     whether existing identity and public metadata agree
     * @param nodeId            validated node ID, or an empty string
     * @param detail            stable diagnostic detail
     */
    public record Inspection(boolean profileAccessible, boolean identityPresent, boolean identityValid, String nodeId, String detail) {

        /**
         * Validates non-null safe inspection values.
         */
        public Inspection {
            Objects.requireNonNull(nodeId, "nodeId");
            Objects.requireNonNull(detail, "detail");
        }
    }

    // endregion
}
