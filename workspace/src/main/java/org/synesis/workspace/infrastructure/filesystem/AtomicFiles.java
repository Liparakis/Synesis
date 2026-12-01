package org.synesis.workspace.infrastructure.filesystem;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Objects;

/**
 * File operations used by durable stores that write to a prepared sibling temporary file.
 *
 * <p>A destination is replaced by an atomic move whenever the filesystem supports one, so a reader sees either the
 * old content or the new, never a partial file. A filesystem without atomic moves gets a plain replacing move.
 *
 * <p>The temporary file's content is forced to the device before the move, because a filesystem may otherwise
 * commit the rename before the data, and a power cut would then leave an empty file under the destination name. On
 * POSIX the parent directory is forced after the move as well, so the rename itself survives a power cut; Windows
 * cannot open a directory for flushing and commits the rename with the file's metadata.
 */
public final class AtomicFiles {

    // region Constants

    /**
     * The attribute view that marks a POSIX filesystem, where a directory can be opened and forced.
     */
    private static final String POSIX_VIEW = "posix";

    // endregion

    // region Constructors

    /**
     * Prevents instantiation of this static utility.
     */
    private AtomicFiles() {
    }

    // endregion

    // region Public methods

    /**
     * Replaces a destination from its prepared sibling, falling back when atomic moves are not supported, and always
     * removes the temporary file after the move attempt.
     *
     * @param temporary   prepared temporary file
     * @param destination destination path
     * @throws IOException if forcing, replacement or temporary-file cleanup fails
     */
    public static void replaceFromTemporary(Path temporary, Path destination) throws IOException {
        Objects.requireNonNull(temporary, "temporary");
        Objects.requireNonNull(destination, "destination");
        try {
            force(temporary, StandardOpenOption.WRITE);
            try {
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }

        forceParentDirectory(destination);
    }

    // endregion

    // region Durability

    /**
     * Forces a file's content and metadata to the storage device.
     *
     * @param path   the file to force
     * @param option the open mode the platform needs to flush it
     * @throws IOException when the file cannot be opened or forced
     */
    private static void force(Path path, StandardOpenOption option) throws IOException {
        try (var channel = FileChannel.open(path, option)) {
            channel.force(true);
        }
    }

    /**
     * Forces the directory entry of a replaced file on a POSIX filesystem, and does nothing elsewhere.
     *
     * @param destination the replaced file
     * @throws IOException when the directory cannot be opened or forced
     */
    private static void forceParentDirectory(Path destination) throws IOException {
        var parent = destination.toAbsolutePath().getParent();
        if (parent == null || !parent.getFileSystem().supportedFileAttributeViews().contains(POSIX_VIEW)) {
            return;
        }

        force(parent, StandardOpenOption.READ);
    }

    // endregion
}
