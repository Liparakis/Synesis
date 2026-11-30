package org.synesis.workspace.application.task;

import static org.synesis.workspace.application.task.SnapshotGitCommands.runGitOutput;
import static org.synesis.workspace.application.task.SnapshotGitCommands.runGitWithIndex;
import static org.synesis.workspace.application.task.SnapshotGitCommands.runGitWithIndexOutput;
import static org.synesis.workspace.application.task.WorktreeChangeInspection.inspectWorktreeChanges;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.workspace.application.task.WorktreeChangeInspection.WorktreeChanges;
import org.synesis.workspace.infrastructure.digest.Sha256;

/**
 * Builds the immutable content of a task snapshot: which changed paths are materialized, the Git
 * tree captured from a temporary index, the commit and ref that pin it, and the identity and
 * integrity values derived from it. It is separate because this is the part that decides exactly
 * which bytes are published; the temporary index guarantees HEAD, the normal index and the working
 * files are never touched.
 */
final class SnapshotTreeMaterialization {

    // region Constants

    /**
     * Paths Synesis or a provider manages in a worktree, and Python bytecode caches: never part of a snapshot, whatever
     * the lane changed.
     */
    private static final List<String> MANAGED_PATHS = List.of(".synesis", ".codex", ".claude", ".mcp.json", "__pycache__", ":(glob)**/__pycache__/**");

    // endregion

    // region Constructors

    /**
     * Prevents instantiation of this holder of static helpers.
     */
    private SnapshotTreeMaterialization() {
    }

    // endregion

    // region Package methods

    /** Implements {@link TaskSnapshotService#capabilityPublicationTreeHash(Path, String, List, List)}. */
    static String capabilityPublicationTreeHash(SnapshotArtifactPolicy artifactPolicy, Path worktree, String laneBaseCommit,
            List<ResourceSelector> claims, List<ResourceSelector> foreignClaims) throws IOException {
        if (claims == null || claims.isEmpty()) {
            throw new IOException("CAPABILITY_PUBLICATION_CLAIM_REQUIRED");
        }
        WorktreeChanges changes = inspectWorktreeChanges(worktree, laneBaseCommit, true);
        List<String> paths = materializedPaths(artifactPolicy, changes.changedPaths(), claims, false, foreignClaims);
        if (paths.isEmpty()) {
            throw new IOException("NO_CHANGES_TO_PUBLISH");
        }
        return preparedTreeHash(worktree, changes.headCommit(), paths);
    }

    /**
     * Returns the changed paths a snapshot materializes: source paths outside other lanes' claims, either every one of them
     * (when each must be claimed) or only the claimed ones.
     *
     * @param artifactPolicy the artifact policy
     * @param changedPaths   the changed paths
     * @param claims         the lane's claims
     * @param scopeToClaims  whether only claimed paths are kept, instead of refusing an unclaimed one
     * @param foreignClaims  other lanes' claims, whose paths are never published by this lane
     * @return the paths to stage
     * @throws IllegalStateException when a rejected artifact or an unclaimed path is changed
     */
    static List<String> materializedPaths(SnapshotArtifactPolicy artifactPolicy, List<String> changedPaths, List<ResourceSelector> claims,
            boolean scopeToClaims, List<ResourceSelector> foreignClaims) {
        SnapshotArtifactPolicy.Manifest manifest = artifactPolicy.classify(changedPaths);
        if (!manifest.valid()) {
            throw new IllegalStateException("SNAPSHOT_ARTIFACT_POLICY:" + manifest.rejectedArtifacts());
        }
        List<String> sourcePaths = changedPaths.stream().filter(path -> !manifest.allowedArtifacts().contains(path))
                .filter(path -> foreignClaims.stream().noneMatch(selector -> selector.overlaps(ResourceSelector.pathExact(path)))).toList();
        if (!scopeToClaims && !claims.isEmpty()
                && sourcePaths.stream().anyMatch(path -> claims.stream().noneMatch(selector -> selector.overlaps(ResourceSelector.pathExact(path))))) {
            throw new IllegalStateException("UNCLAIMED_SNAPSHOT_PATH");
        }
        return scopeToClaims ? sourcePaths.stream()
                .filter(path -> claims.stream().anyMatch(selector -> selector.overlaps(ResourceSelector.pathExact(path)))).toList() : sourcePaths;
    }

    /**
     * Builds the tree of a parent commit with the given paths staged from the worktree, through a separate index.
     *
     * @param workdir the worktree
     * @param parent  the parent commit
     * @param paths   the paths to stage, or none for every change
     * @return the tree hash
     * @throws IOException when Git fails
     */
    static String preparedTreeHash(Path workdir, String parent, List<String> paths) throws IOException {
        Path index = null;
        try {
            index = Files.createTempFile("synesis-tree-", ".index");
            Files.deleteIfExists(index);
            runGitWithIndex(workdir, index, "read-tree", parent);
            stageSourceIndex(workdir, index, paths);
            return runGitWithIndexOutput(workdir, index, "write-tree");
        } finally {
            if (index != null) {
                Files.deleteIfExists(index);
            }
        }
    }

    /**
     * Derives the stable snapshot ID of one publication.
     *
     * @param project the project identity
     * @param laneId  the lane
     * @param epoch   the lane's epoch
     * @param base    the base commit
     * @param tree    the published tree
     * @return the first 32 hex characters of the SHA-256 digest
     */
    static String stableId(String project, UUID laneId, long epoch, String base, String tree) {
        return Sha256.hex(project + "\n" + laneId + "\n" + epoch + "\n" + base + "\n" + tree).substring(0, 32);
    }

    /**
     * Reads the project ID from the project descriptor, or falls back to the checkout's path. The text is part of persisted
     * snapshot IDs, so the reading must not change.
     *
     * @param controlRoot the control checkout
     * @return the project identity text
     */
    static String projectIdentity(Path controlRoot) {
        Path metadata = controlRoot.resolve(".synesis/project.json");
        try {
            String content = Files.readString(metadata);
            int marker = content.indexOf("\"projectId\"");
            if (marker >= 0) {
                int colon = content.indexOf(':', marker);
                int first = content.indexOf('"', colon + 1);
                int second = content.indexOf('"', first + 1);
                if (first >= 0 && second > first) {
                    return content.substring(first + 1, second);
                }
            }
        } catch (IOException ignored) {
            // The canonical fallback remains deterministic for uninitialized
            // unit fixtures; production callers require project metadata.
        }
        return controlRoot.toAbsolutePath().normalize().toString().replace('\\', '/');
    }

    /**
     * Makes the snapshot commit and its ref, or returns the commit an earlier attempt made for the same tree.
     *
     * @param workdir    the worktree
     * @param parent     the parent commit
     * @param snapshotId the snapshot ID
     * @param tree       the tree to commit
     * @return the snapshot commit
     * @throws IOException when Git fails or the existing ref holds another tree
     */
    static String materializeSnapshot(Path workdir, String parent, String snapshotId, String tree) throws IOException {
        String ref = SnapshotRefs.snapshotRef(snapshotId);
        String existing;
        try {
            existing = runGitOutput(workdir, "rev-parse", "--verify", ref);
        } catch (IOException missing) {
            existing = null;
        }
        if (existing != null) {
            // The identifier binds lane, epoch, base and tree, so a ref holding this tree is this
            // snapshot whatever commit the lane has reached since. Comparing parents as well made
            // a lane that committed after publishing, and came back to the published content,
            // unable to finish.
            if (!tree.equals(runGitOutput(workdir, "rev-parse", existing + "^{tree}"))) {
                throw new IOException("SNAPSHOT_REF_CONTENT_MISMATCH");
            }
            return existing;
        }
        // Commit the already captured tree, never restage mutable files between
        // the optimistic tree check and immutable publication.
        String commit = runGitOutput(workdir, "commit-tree", tree, "-p", parent, "-m", "Synesis immutable lane snapshot " + snapshotId);
        runGitOutput(workdir, "update-ref", ref, commit, "");
        return commit;
    }

    /**
     * Derives the integrity digest of a snapshot from its commit and paths.
     *
     * @param commit the snapshot commit
     * @param paths  the published paths
     * @return the SHA-256 digest, hex-encoded
     */
    static String integrity(String commit, List<String> paths) {
        return Sha256.hex(commit + "\n" + String.join("\n", paths));
    }

    // endregion

    // region Helpers

    /**
     * Stages paths into a separate index, then unstages every path Synesis or a provider manages, which never belongs in a
     * snapshot.
     *
     * @param workdir the worktree
     * @param index   the index file
     * @param paths   the paths to stage, or none for every change
     * @throws IOException when staging fails
     */
    private static void stageSourceIndex(Path workdir, Path index, List<String> paths) throws IOException {
        // Let Git's ignore rules omit provider/admin material first.  Reset
        // explicitly managed paths from the temporary index as well, covering
        // projects that accidentally track one of those files.
        if (paths.isEmpty()) {
            runGitWithIndex(workdir, index, "add", "-A", "--", ".");
        } else {
            List<String> add = new ArrayList<>();
            add.add("add");
            add.add("-A");
            add.add("--");
            add.addAll(paths);
            runGitWithIndex(workdir, index, add.toArray(String[]::new));
        }
        for (var managed : MANAGED_PATHS) {
            try {
                runGitWithIndex(workdir, index, "reset", "--", managed);
            } catch (IOException ignored) {
                // The managed path may not exist or be tracked in this lane.
            }
        }
    }

    // endregion
}
