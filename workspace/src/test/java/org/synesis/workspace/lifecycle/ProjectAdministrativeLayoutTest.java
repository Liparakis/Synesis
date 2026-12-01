package org.synesis.workspace.lifecycle;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies that the project id read from the committed project file stays one path segment.
 */
class ProjectAdministrativeLayoutTest {

    // region Tests

    /**
     * Proves a project id that climbs out of the workspaces directory, and an empty one, are both refused.
     */
    @Test
    void projectIdThatLeavesTheWorkspacesDirectoryIsRefused(@TempDir Path temp) throws Exception {
        var escaping = controlRootWithProjectId(temp.resolve("a"), "../../elsewhere");
        var empty = controlRootWithProjectId(temp.resolve("b"), "");

        assertThrows(IllegalStateException.class, () -> ProjectAdministrativeLayout.workspaceRoot(escaping));
        assertThrows(IllegalStateException.class, () -> ProjectAdministrativeLayout.workspaceRoot(empty));
    }

    /**
     * Proves a UUID project id resolves to a workspace root whose last segment is that id.
     */
    @Test
    void plainProjectIdResolvesUnderTheWorkspacesDirectory(@TempDir Path temp) throws Exception {
        var id = UUID.randomUUID().toString();

        var workspace = ProjectAdministrativeLayout.workspaceRoot(controlRootWithProjectId(temp, id));

        assertTrue(workspace.endsWith(id), workspace.toString());
    }

    // endregion

    // region Helpers

    /**
     * Creates a control root whose committed project file carries the given project id.
     */
    private static Path controlRootWithProjectId(Path temp, String projectId) throws Exception {
        var root = temp.resolve("control");
        Files.createDirectories(root.resolve(".synesis"));
        Files.writeString(root.resolve(".synesis/project.json"), "{\"projectId\": \"" + projectId + "\"}");
        return root;
    }

    // endregion
}
