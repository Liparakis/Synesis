package org.synesis.workspace.application.task;

import static org.synesis.workspace.application.task.SnapshotGitCommands.gitRevParse;
import static org.synesis.workspace.application.task.SnapshotGitCommands.runGitOutput;
import static org.synesis.workspace.lifecycle.process.GitProcessRunner.isAncestor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import org.synesis.coordination.domain.task.TaskSnapshotRecord;

/**
 * Reads what a worker worktree contains relative to a base commit: whether it is dirty, which
 * paths changed, and how a path compares with a given commit. It performs only read-only Git
 * inspection and applies no publication policy, so the snapshot-materialization and
 * publishability decisions can share one definition of "what changed".
 */
final class WorktreeChangeInspection {

    // region Types

    /**
     * What a worktree holds relative to its lane's base.
     *
     * @param dirty        whether the worktree has uncommitted changes
     * @param headCommit   the worktree's {@code HEAD}
     * @param baseCommit   the base the changes are measured from
     * @param changedPaths the changed paths
     */
    record WorktreeChanges(boolean dirty, String headCommit, String baseCommit, List<String> changedPaths) {

    }

    // endregion

    // region Constructors

    /**
     * Prevents instantiation of this holder of static helpers.
     */
    private WorktreeChangeInspection() {
    }

    // endregion

    // region Package methods

    /**
     * Returns the base of a worktree with no recorded lane base: the parent of {@code HEAD}, or the empty tree for a first
     * commit, or nothing when neither can be read.
     *
     * @param workdir the worktree
     * @return the base, or an empty string
     */
    static String deriveBaseCommit(Path workdir) {
        try {
            return runGitOutput(workdir, "rev-parse", "HEAD^");
        } catch (IOException e) {
            try {
                return runGitOutput(workdir, "hash-object", "-t", "tree", "/dev/null");
            } catch (IOException e2) {
                return "";
            }
        }
    }

    /**
     * Inspects what a worktree holds relative to its lane's base.
     *
     * @param worktree            the worktree
     * @param laneBaseCommit      the lane's recorded base, or {@code null}
     * @param includeAllUntracked whether untracked files inside untracked folders count
     * @return the worktree's changes
     * @throws IOException when Git fails
     */
    static WorktreeChanges inspectWorktreeChanges(Path worktree, String laneBaseCommit, boolean includeAllUntracked) throws IOException {
        String status = includeAllUntracked ? runGitOutput(worktree, "status", "--porcelain", "--untracked-files=all") : runGitOutput(worktree, "status", "--porcelain");
        boolean dirty = !status.isBlank();
        String headCommit = gitRevParse(worktree);
        String baseCommit = laneBaseCommit == null || laneBaseCommit.isBlank() ? dirty ? headCommit : deriveBaseCommit(worktree) : laneBaseCommit;
        return new WorktreeChanges(dirty, headCommit, baseCommit, deriveChangedPaths(worktree, baseCommit, dirty));
    }

    /**
     * Lists the paths changed since a base: committed changes, and the working tree's when asked. A Git failure lists none.
     *
     * @param workdir            the worktree
     * @param baseCommit         the base
     * @param includeWorkingTree whether uncommitted and untracked changes count
     * @return the changed paths in Git's order, distinct, at most {@link TaskSnapshotRecord#MAX_CHANGED_PATHS}
     */
    static List<String> deriveChangedPaths(Path workdir, String baseCommit, boolean includeWorkingTree) {
        if (baseCommit.isBlank()) {
            return List.of();
        }
        try {
            // A set: the same path is listed by the committed and the working-tree diff, and a list lookup made this quadratic
            var paths = new LinkedHashSet<String>();
            String committed = runGitOutput(workdir, "diff", "--name-only", baseCommit, "HEAD");
            String working = includeWorkingTree ? runGitOutput(workdir, "diff", "--name-only", "HEAD") : "";
            String untracked = includeWorkingTree ? runGitOutput(workdir, "ls-files", "--others", "--exclude-standard") : "";
            String output = committed + "\n" + working + "\n" + untracked;
            for (String line : output.split("\\r?\\n")) {
                String trimmed = line.trim();
                if (!trimmed.isBlank()) {
                    paths.add(trimmed);
                    if (paths.size() >= TaskSnapshotRecord.MAX_CHANGED_PATHS) {
                        break;
                    }
                }
            }
            return List.copyOf(paths);
        } catch (Exception ex) {
            throw new IllegalStateException("SNAPSHOT_DIFF_INSPECTION_FAILED", ex);
        }
    }

    /** Implements {@link TaskSnapshotService#snapshotBaseForBoundWorktree(Path, String, String)}. */
    static String snapshotBaseForBoundWorktree(Path workerWorktreePath, String intentBaseCommit, String bindingBaseCommit) throws IOException {
        Objects.requireNonNull(workerWorktreePath, "workerWorktreePath");
        if (intentBaseCommit == null || intentBaseCommit.isBlank() || bindingBaseCommit == null || bindingBaseCommit.isBlank() || intentBaseCommit.equals(bindingBaseCommit)) {
            return intentBaseCommit;
        }
        String worktreeHead = gitRevParse(workerWorktreePath);
        if (isAncestor(workerWorktreePath, intentBaseCommit, bindingBaseCommit) && isAncestor(workerWorktreePath, bindingBaseCommit, worktreeHead)) {
            return bindingBaseCommit;
        }
        return intentBaseCommit;
    }

    /**
     * Tells whether a path differs between the worktree and a commit, including being present in only one of them.
     *
     * @param workdir the worktree
     * @param commit  the commit
     * @param path    the repository-relative path
     * @return whether the path differs
     * @throws IOException when Git fails other than for a missing path
     */
    static boolean differsFromCommit(Path workdir, String commit, String path) throws IOException {
        String normalized = path.replace('\\', '/');
        boolean presentInCommit;
        try {
            runGitOutput(workdir, "cat-file", "-e", commit + ":" + normalized);
            presentInCommit = true;
        } catch (IOException missingPath) {
            presentInCommit = false;
        }
        if (!presentInCommit) {
            return Files.exists(workdir.resolve(normalized));
        }
        Path currentPath = workdir.resolve(normalized);
        if (!Files.exists(currentPath)) {
            return true;
        }
        String committedHash = runGitOutput(workdir, "rev-parse", commit + ":" + normalized);
        String currentHash = runGitOutput(workdir, "hash-object", "--", normalized);
        return !committedHash.equals(currentHash);
    }

    /** Implements {@link TaskSnapshotService#isCleanWorktree(Path)}. */
    static boolean isCleanWorktree(Path workerWorktreePath) throws IOException {
        Objects.requireNonNull(workerWorktreePath, "workerWorktreePath");
        return runGitOutput(workerWorktreePath, "status", "--porcelain", "--untracked-files=all").isBlank();
    }

    // endregion
}
