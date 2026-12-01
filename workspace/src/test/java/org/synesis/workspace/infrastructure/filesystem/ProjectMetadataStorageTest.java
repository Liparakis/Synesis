package org.synesis.workspace.infrastructure.filesystem;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.DosFileAttributeView;
import org.junit.jupiter.api.Test;

/**
 * Verifies the canonical project metadata boundary and local visibility policy.
 */
final class ProjectMetadataStorageTest {

    /**
     * Proves that ensuring the storage creates the canonical metadata root and applies the platform's visibility
     * policy, hidden on Windows and not applicable elsewhere.
     */
    @Test
    void createsCanonicalRootAndUsesPlatformVisibilityPolicy() throws Exception {
        Path project = Files.createTempDirectory("synesis-storage-create-");
        var storage = new ProjectMetadataStorage();

        ProjectMetadataStorage.VisibilityResult result = storage.ensure(project);

        assertTrue(Files.isDirectory(project.resolve(".synesis")));
        assertEquals(project.resolve(".synesis").toAbsolutePath().normalize(), storage.root(project));
        DosFileAttributeView dos = Files.getFileAttributeView(storage.root(project),
                DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (dos == null) {
            assertFalse(result.applicable());
            assertFalse(result.hidden());
        } else {
            assertTrue(result.applicable());
            assertTrue(result.hidden());
            assertEquals(Boolean.TRUE, Files.getAttribute(storage.root(project), "dos:hidden",
                    LinkOption.NOFOLLOW_LINKS));
        }
    }

    /**
     * Proves that the hidden attribute is restored after it is cleared, and that the metadata file content stays the
     * same.
     */
    @Test
    void reensuresHiddenAfterPresentationAttributeIsLostWithoutChangingMetadata() throws Exception {
        Path project = Files.createTempDirectory("synesis-storage-reensure-");
        var storage = new ProjectMetadataStorage();
        storage.ensure(project);
        Path metadata = storage.projectMetadata(project);
        Files.writeString(metadata, "{\"projectId\":\"stable\"}\n");
        byte[] before = Files.readAllBytes(metadata);
        DosFileAttributeView dos = Files.getFileAttributeView(storage.root(project),
                DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (dos == null) {
            return;
        }
        dos.setHidden(false);

        ProjectMetadataStorage.VisibilityResult result = storage.ensure(project);

        assertTrue(result.hidden());
        assertEquals(Boolean.TRUE, Files.getAttribute(storage.root(project), "dos:hidden",
                LinkOption.NOFOLLOW_LINKS));
        assertEquals(java.util.Arrays.toString(before),
                java.util.Arrays.toString(Files.readAllBytes(metadata)));
    }

    /**
     * Proves that a failure to apply visibility is reported only as a diagnostic and leaves the metadata file valid
     * and unchanged.
     */
    @Test
    void visibilityFailureIsDiagnosticOnlyAndLeavesMetadataValid() throws Exception {
        Path project = Files.createTempDirectory("synesis-storage-failure-");
        var storage = new ProjectMetadataStorage(_ -> {
            throw new IOException("access denied");
        });
        Path metadata = storage.projectMetadata(project);
        Files.createDirectories(metadata.getParent());
        Files.writeString(metadata, "{\"projectId\":\"stable\"}\n");
        byte[] before = Files.readAllBytes(metadata);

        ProjectMetadataStorage.VisibilityResult result = storage.ensure(project);

        assertFalse(result.hidden());
        assertTrue(result.applicable());
        assertEquals("HIDDEN_APPLY_FAILED", result.diagnostic());
        assertEquals(java.util.Arrays.toString(before),
                java.util.Arrays.toString(Files.readAllBytes(metadata)));
        assertTrue(Files.isRegularFile(metadata));
    }

    /**
     * Proves that a policy that reports the hidden attribute as not applicable is accepted as is, and the metadata
     * root is still created.
     */
    @Test
    void unixLikePolicyDoesNotRequireExtraVisibilityMutationWhenDosViewIsAbsent() throws Exception {
        Path project = Files.createTempDirectory("synesis-storage-unix-");
        var storage = new ProjectMetadataStorage(_ ->
                new ProjectMetadataStorage.VisibilityResult(false, false, "DOS_HIDDEN_NOT_APPLICABLE"));

        ProjectMetadataStorage.VisibilityResult result = storage.ensure(project);

        assertFalse(result.hidden());
        assertFalse(result.applicable());
        assertEquals("DOS_HIDDEN_NOT_APPLICABLE", result.diagnostic());
        assertTrue(Files.isDirectory(project.resolve(".synesis")));
    }

    /**
     * Proves that a metadata root that is a symbolic link is refused and its external target is not written to.
     */
    @Test
    void refusesMetadataRootSymlinkWithoutFollowingExternalTarget() throws Exception {
        Path project = Files.createTempDirectory("synesis-storage-link-");
        Path external = Files.createTempDirectory("synesis-storage-external-");
        try {
            Files.createSymbolicLink(project.resolve(".synesis"), external);
        } catch (UnsupportedOperationException | IOException unsupported) {
            return;
        }

        assertThrows(IOException.class, () -> new ProjectMetadataStorage().ensure(project));
        assertFalse(Files.exists(external.resolve("project.json")));
    }
}
