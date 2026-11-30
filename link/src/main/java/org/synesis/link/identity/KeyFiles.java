package org.synesis.link.identity;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.UUID;

/**
 * Writes a key file once, completely, and readable only by its owner.
 *
 * <p>The policy is that a key file is never replaced and never visible half-written or to another user: the bytes go
 * to a sibling temporary file created owner-only, which is then hard-linked to the target name. A hard link fails
 * when the target exists, where a move would replace it, so two writers racing never overwrite each other's key; a
 * lost key is lost for good.</p>
 */
final class KeyFiles {

    // region Constants

    /**
     * Infix of the sibling temporary file, followed by a random UUID so concurrent writers never share one.
     */
    private static final String TEMPORARY_INFIX = ".tmp-";

    /**
     * The only permissions a key file has on a POSIX file system.
     */
    private static final Set<PosixFilePermission> OWNER_ONLY = Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);

    /**
     * The name of the POSIX file attribute view, whose presence decides whether permissions can be set at creation.
     */
    private static final String POSIX_VIEW = "posix";

    // endregion

    // region Constructors

    /**
     * Not instantiable: the class holds one static operation.
     */
    private KeyFiles() {
    }

    // endregion

    // region Writing

    /**
     * Writes a new key file.
     *
     * @param file  the target, which must not exist
     * @param bytes the complete file content
     * @throws FileAlreadyExistsException when the target exists, including when another writer created it first
     * @throws IOException                when the file cannot be written
     */
    static void writeNew(Path file, byte[] bytes) throws IOException {
        var parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        var temporary = file.resolveSibling(file.getFileName() + TEMPORARY_INFIX + UUID.randomUUID());
        try {
            // Created owner-only rather than restricted afterwards, so the key is never readable by others, even briefly
            Files.createFile(temporary, ownerOnly(parent));
            Files.write(temporary, bytes, StandardOpenOption.WRITE);
            publish(temporary, file);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * Gives the written temporary file its final name without ever replacing an existing file.
     *
     * @param temporary the complete temporary file
     * @param file      the target name
     * @throws FileAlreadyExistsException when the target exists
     * @throws IOException                when neither a link nor a move succeeds
     */
    private static void publish(Path temporary, Path file) throws IOException {
        try {
            Files.createLink(file, temporary);
            return;
        } catch (FileAlreadyExistsException exists) {
            throw exists;
        } catch (UnsupportedOperationException | FileSystemException noLinks) {
            // A file system without hard links falls back to a move, which can only check for the target beforehand
        }

        if (Files.exists(file)) {
            throw new FileAlreadyExistsException(file.toString());
        }

        try {
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(temporary, file);
        }
    }

    /**
     * Returns the creation attributes that make a file owner-only, where the file system has POSIX permissions.
     *
     * @param directory the directory the file is created in, or {@code null} for the current one
     * @return the owner-only attribute, or none where permissions are enforced differently, as on Windows
     * @throws IOException when the file store cannot be queried
     */
    private static FileAttribute<?>[] ownerOnly(Path directory) throws IOException {
        var store = Files.getFileStore(directory == null ? Path.of("").toAbsolutePath() : directory);
        return store.supportsFileAttributeView(POSIX_VIEW)
                ? new FileAttribute<?>[]{PosixFilePermissions.asFileAttribute(OWNER_ONLY)}
                : new FileAttribute<?>[0];
    }

    // endregion
}
