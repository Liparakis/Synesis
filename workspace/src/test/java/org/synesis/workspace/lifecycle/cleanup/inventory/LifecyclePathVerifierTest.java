package org.synesis.workspace.lifecycle.cleanup.inventory;


import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.workspace.lifecycle.ProjectAdministrativeLayout;

/**
 * Exercises lifecycle path validation and containment guarantees.
 */
class LifecyclePathVerifierTest {

    // region Constants

    /**
     * Directory name of the control checkout under the temporary directory.
     */
    private static final String CONTROL_REPO = "control-repo";

    /**
     * Project file the verifier reads to resolve the workspace root.
     */
    private static final String PROJECT_FILE = ".synesis/project.json";

    /**
     * Content of the project file.
     */
    private static final String PROJECT_JSON = "{\"projectId\":\"test-project\"}";

    // endregion

    // region Tests

    /**
     * Proves the control checkout root and a directory inside it are refused as protected.
     */
    @Test
    void rejectsControlCheckoutRootAndSubdirectories(@TempDir Path tempDir) throws Exception {
        var controlRoot = tempDir.resolve(CONTROL_REPO);
        Files.createDirectories(controlRoot.resolve(".synesis"));
        Files.writeString(controlRoot.resolve(PROJECT_FILE),
                PROJECT_JSON);

        var verifier = new LifecyclePathVerifier();

        var resultSelf = verifier.verifyPath(controlRoot, controlRoot);
        assertFalse(resultSelf.safe());
        assertEquals(CleanupReason.CONTROL_CHECKOUT_PROTECTED.code(), resultSelf.reasonCode());

        var subDir = controlRoot.resolve("src/main");
        Files.createDirectories(subDir);
        var resultSub = verifier.verifyPath(controlRoot, subDir);
        assertFalse(resultSub.safe());
        assertEquals(CleanupReason.CONTROL_CHECKOUT_PROTECTED.code(), resultSub.reasonCode());
    }

    /**
     * Proves the .git directory of the control checkout is refused as protected.
     */
    @Test
    void rejectsDotGitDirectory(@TempDir Path tempDir) throws Exception {
        var controlRoot = tempDir.resolve(CONTROL_REPO);
        Files.createDirectories(controlRoot.resolve(".synesis"));
        Files.writeString(controlRoot.resolve(PROJECT_FILE),
                PROJECT_JSON);
        var gitDir = controlRoot.resolve(".git");
        Files.createDirectories(gitDir);

        var verifier = new LifecyclePathVerifier();

        var result = verifier.verifyPath(controlRoot, gitDir);
        assertFalse(result.safe());
        assertEquals(CleanupReason.CONTROL_CHECKOUT_PROTECTED.code(), result.reasonCode());
    }

    /**
     * Proves a directory outside the workspace root is refused.
     */
    @Test
    void rejectsPathOutsideWorkspaceRoot(@TempDir Path tempDir) throws Exception {
        var controlRoot = tempDir.resolve(CONTROL_REPO);
        Files.createDirectories(controlRoot.resolve(".synesis"));
        Files.writeString(controlRoot.resolve(PROJECT_FILE),
                PROJECT_JSON);

        var outsideDir = tempDir.resolve("outside-dir");
        Files.createDirectories(outsideDir);

        var verifier = new LifecyclePathVerifier();

        var result = verifier.verifyPath(controlRoot, outsideDir);
        assertFalse(result.safe());
        assertEquals(CleanupReason.PATH_OUTSIDE_WORKSPACE_ROOT.code(), result.reasonCode());
    }

    /**
     * Proves a worktree directory under the workspace root is accepted as verified.
     */
    @Test
    void acceptsValidPathUnderWorkspaceRoot(@TempDir Path tempDir) throws Exception {
        var controlRoot = tempDir.resolve(CONTROL_REPO);
        Files.createDirectories(controlRoot.resolve(".synesis"));
        Files.writeString(controlRoot.resolve(PROJECT_FILE),
                PROJECT_JSON);

        Path workspaceRoot = LifecyclePathVerifier.resolveWorkspaceRoot(controlRoot);
        var validWorktree = workspaceRoot.resolve("worktrees/session-123");
        Files.createDirectories(validWorktree);

        var verifier = new LifecyclePathVerifier();

        var result = verifier.verifyPath(controlRoot, validWorktree);
        assertTrue(result.safe());
        assertEquals("path_verified", result.reasonCode());
    }

    /**
     * Proves the workspace root itself is refused, only paths below it being allowed.
     */
    @Test
    void rejectsTheWorkspaceRootItself(@TempDir Path tempDir) throws Exception {
        var controlRoot = tempDir.resolve(CONTROL_REPO);
        Files.createDirectories(controlRoot.resolve(".synesis"));
        Files.writeString(controlRoot.resolve(PROJECT_FILE),
                PROJECT_JSON);

        var result = new LifecyclePathVerifier().verifyPath(controlRoot, LifecyclePathVerifier.resolveWorkspaceRoot(controlRoot));

        assertFalse(result.safe());
        assertEquals(CleanupReason.PATH_OUTSIDE_WORKSPACE_ROOT.code(), result.reasonCode());
    }

    /**
     * Proves the administrative directory and a file inside it are refused as protected event-log state.
     */
    @Test
    void rejectsTheAdministrativeDirectoryAndAnythingInsideIt(@TempDir Path tempDir) throws Exception {
        var controlRoot = tempDir.resolve(CONTROL_REPO);
        Files.createDirectories(controlRoot.resolve(".synesis"));
        Files.writeString(controlRoot.resolve(PROJECT_FILE),
                PROJECT_JSON);
        Path admin = ProjectAdministrativeLayout.adminDirectory(controlRoot);
        var verifier = new LifecyclePathVerifier();

        for (Path candidate : new Path[] {admin, admin.resolve("cleanup-plans/plan.json")}) {
            var result = verifier.verifyPath(controlRoot, candidate);
            assertFalse(result.safe());
            assertEquals(CleanupReason.EVENT_LOG_PROTECTED.code(), result.reasonCode());
        }
    }

    // endregion
}
