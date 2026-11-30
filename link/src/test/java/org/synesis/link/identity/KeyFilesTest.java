package org.synesis.link.identity;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies that a key file is written once, never replaces another, and is owner-only where permissions exist.
 */
final class KeyFilesTest {

    /**
     * A second write to the same name fails and leaves the first key, and no temporary file, behind.
     */
    @Test
    void neverReplacesAnExistingKeyFile(@TempDir Path directory) throws Exception {
        var file = directory.resolve("key.bin");
        KeyFiles.writeNew(file, new byte[]{1, 2, 3});

        assertThrows(FileAlreadyExistsException.class, () -> KeyFiles.writeNew(file, new byte[]{9}));
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(file));
        try (var listing = Files.list(directory)) {
            assertEquals(1, listing.count());
        }
    }

    /**
     * On a POSIX file system the file is readable and writable by its owner only.
     */
    @Test
    void isOwnerOnlyOnPosix(@TempDir Path directory) throws Exception {
        var file = directory.resolve("key.bin");
        KeyFiles.writeNew(file, new byte[]{1});
        if (Files.getFileStore(directory).supportsFileAttributeView("posix")) {
            assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), Files.getPosixFilePermissions(file));
        }
    }
}
