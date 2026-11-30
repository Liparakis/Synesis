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

    private static Path controlRootWithProjectId(Path temp, String projectId) throws Exception {
        Path root = temp.resolve("control");
        Files.createDirectories(root.resolve(".synesis"));
        Files.writeString(root.resolve(".synesis/project.json"), "{\"projectId\": \"" + projectId + "\"}");
        return root;
    }

    @Test
    void projectIdThatLeavesTheWorkspacesDirectoryIsRefused(@TempDir Path temp) throws Exception {
        Path escaping = controlRootWithProjectId(temp.resolve("a"), "../../elsewhere");
        Path empty = controlRootWithProjectId(temp.resolve("b"), "");

        assertThrows(IllegalStateException.class, () -> ProjectAdministrativeLayout.workspaceRoot(escaping));
        assertThrows(IllegalStateException.class, () -> ProjectAdministrativeLayout.workspaceRoot(empty));
    }

    @Test
    void plainProjectIdResolvesUnderTheWorkspacesDirectory(@TempDir Path temp) throws Exception {
        String id = UUID.randomUUID().toString();

        Path workspace = ProjectAdministrativeLayout.workspaceRoot(controlRootWithProjectId(temp, id));

        assertTrue(workspace.endsWith(id), workspace.toString());
    }
}
