package org.synesis.projectrecord.persistence;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/**
 * Replaces a project-record file in one step, so a reader sees the old bytes or the new ones and never a torn mix. It
 * is public only because the project configuration lives in another package of this module; it is not meant for other
 * modules.
 */
public final class AtomicFile {

    // region Constructors

    /**
     * Prevents instances of this static helper.
     */
    private AtomicFile() {
    }

    // endregion

    // region Public methods

    /**
     * Writes a file durably beside its target and moves it into place, creating the parent folders first.
     *
     * @param path              target file
     * @param bytes             complete new content
     * @param noProgressMessage failure message when the channel stops accepting bytes, naming the caller's file
     * @throws IOException if writing, forcing or replacing fails
     */
    public static void write(Path path, byte[] bytes, String noProgressMessage) throws IOException {
        var parent = path.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        var temporary = path.resolveSibling(path.getFileName() + ".tmp-" + UUID.randomUUID());
        try {
            try (var channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                var buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    if (channel.write(buffer) == 0) {
                        throw new IOException(noProgressMessage);
                    }
                }
                channel.force(true);
            }

            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                // A file system without atomic rename still gets a whole file, only without the one-step guarantee
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    // endregion
}
