package org.synesis.workspace.application.integration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.synesis.workspace.lifecycle.ProjectAdministrativeLayout;
import org.synesis.workspace.lifecycle.process.GitProcessRunner;

/**
 * Locates and removes the disposable Git worktrees Synesis keeps outside the control checkout,
 * under {@code <local app data or ~/.synesis>/Synesis/workspaces/<project-id>/<kind>}.
 */
final class ExternalWorktrees {

    // region Constructors

    /**
     * Prevents instantiation of this holder of static helpers.
     */
    private ExternalWorktrees() {
    }

    // endregion

    // region Package methods

    /**
     * Resolves the external directory that holds one kind of disposable worktree for a project.
     *
     * @param projectRoot control project root path
     * @param kind        worktree kind, such as {@code integration} or {@code validation}
     * @return absolute external directory
     * @throws IllegalStateException if the project file names an id that is not one plain path segment
     */
    static Path root(Path projectRoot, String kind) {
        return ProjectAdministrativeLayout.workspaceRoot(projectRoot).resolve(kind);
    }

    /**
     * Removes a worktree with {@code git worktree remove --force}, run from the worktree's own top
     * level (or the path itself when Git cannot name one). Absent worktrees and Git failures are
     * ignored: the caller's outcome is already decided, and doctor reports abandoned worktrees.
     *
     * @param worktreePath worktree directory, or {@code null}
     */
    static void removeBestEffort(Path worktreePath) {
        if (worktreePath == null || !Files.exists(worktreePath)) {
            return;
        }
        try {
            GitProcessRunner.run(topLevelOrSelf(worktreePath), "worktree", "remove", "--force", worktreePath.toString());
        } catch (IOException ignored) {
        }
    }

    // endregion

    // region Helpers

    /**
     * Returns the top level of the Git checkout that holds a path, or the path itself when Git cannot say.
     *
     * @param path the path
     * @return the checkout's top level
     */
    private static Path topLevelOrSelf(Path path) {
        try {
            return Path.of(GitProcessRunner.run(path, "rev-parse", "--show-toplevel")).toAbsolutePath().normalize();
        } catch (IOException failure) {
            return path;
        }
    }

    // endregion
}
