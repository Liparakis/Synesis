package org.synesis.workspace.application.integration;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies that the external worktree folder accepts only a project id that is one plain path segment.
 */
final class ExternalWorktreesProposalFixTest {

    // region Tests

    /**
     * A project id that climbs out of its directory, and an empty one, are both refused.
     *
     * @param temp temporary directory
     * @throws Exception when the fixture cannot be written
     */
    @Test
    void pathShapedOrEmptyProjectIdIsRefused(@TempDir Path temp) throws Exception {
        for (var projectId : new String[] {"../../elsewhere", ""}) {
            var root = controlRootWithProjectId(temp.resolve(UUID.randomUUID().toString()), projectId);

            assertThrows(IllegalStateException.class, () -> ExternalWorktrees.root(root, "integration"), projectId);
        }
    }

    /**
     * A UUID project id is used as it is.
     *
     * @param temp temporary directory
     * @throws Exception when the fixture cannot be written
     */
    @Test
    void plainProjectIdIsUsed(@TempDir Path temp) throws Exception {
        var id = UUID.randomUUID().toString();
        var root = controlRootWithProjectId(temp, id);

        assertTrue(ExternalWorktrees.root(root, "integration").endsWith(Path.of(id, "integration")));
    }

    // endregion

    // region Helpers

    /**
     * Creates a control root whose committed project file carries the given project id.
     *
     * @param temp      the parent directory
     * @param projectId the id to write
     * @return the control root
     * @throws Exception when the file cannot be written
     */
    private static Path controlRootWithProjectId(Path temp, String projectId) throws Exception {
        var root = temp.resolve("control");
        Files.createDirectories(root.resolve(".synesis"));
        Files.writeString(root.resolve(".synesis/project.json"), "{\"projectId\": \"" + projectId + "\"}");
        return root;
    }

    // endregion
}
