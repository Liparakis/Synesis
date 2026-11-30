package org.synesis.workspace.lifecycle.process;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Binds a linked worktree to its control repository from the control side (ADR-0104, "Synesis's own Git on an agent's
 * worktree is hardened").
 *
 * <p>A linked worktree's {@code .git} file is the agent's to rewrite: it can point Git at a directory in the
 * worktree that holds a hostile {@code config}, and Git would then run a program named there the next time Synesis
 * runs a command in the worktree. So Synesis never believes that file. It asks the control repository, which
 * records each worktree under {@code worktrees/<name>/gitdir}, and names the Git directory, the common directory and
 * the work tree to Git explicitly through the environment, which takes precedence over the file.</p>
 *
 * <p>A control repository is trusted only when Synesis was handed it as a project root
 * ({@link GitProcessRunner#trustControlRoot(Path)}), never because a worktree names it.</p>
 *
 * @since 1.0
 */
public final class GitWorktreeBinding {

    // region Constants

    /**
     * The {@code .git} directories of the control checkouts Synesis was handed as project roots.
     */
    private static final Set<Path> TRUSTED_CONTROL_GIT_DIRECTORIES = ConcurrentHashMap.newKeySet();

    /**
     * The folder under Synesis's lane storage where agents' worktrees live; a repository there is never trusted.
     */
    private static final String LANE_STORAGE_SEGMENT = File.separator + "Synesis" + File.separator + "workspaces" + File.separator;

    // region Fields

    /**
     * The worktree's administrative directory, {@code <controlGit>/worktrees/<name>}.
     */
    private final Path gitDirectory;

    /**
     * The control repository's {@code .git} directory, shared by all its worktrees.
     */
    private final Path commonDirectory;

    /**
     * Real path of the worktree root.
     */
    private final Path workTree;

    // region Constructors

    /**
     * Creates a binding.
     *
     * @param gitDirectory    administrative directory
     * @param commonDirectory control repository's Git directory
     * @param workTree        worktree root
     */
    private GitWorktreeBinding(Path gitDirectory, Path commonDirectory, Path workTree) {
        this.gitDirectory = gitDirectory;
        this.commonDirectory = commonDirectory;
        this.workTree = workTree;
    }

    // region Public methods

    /**
     * Finds the administrative directory {@code <controlGit>/worktrees/<name>} that records this worktree.
     *
     * @param controlGit control repository's {@code .git} directory
     * @param workTree   root of the linked worktree
     * @return the administrative directory, or empty when the control repository does not list the worktree
     */
    public static Optional<Path> administrativeDirectory(Path controlGit, Path workTree) {
        var registered = controlGit.resolve("worktrees");
        if (!Files.isDirectory(registered)) {
            return Optional.empty();
        }

        var expected = workTree.resolve(".git");
        try (var entries = Files.list(registered)) {
            for (var entry : entries.toList()) {
                var pointer = entry.resolve("gitdir");
                if (Files.isRegularFile(pointer) && sameFile(Path.of(Files.readString(pointer, StandardCharsets.UTF_8).strip()), expected)) {
                    return Optional.of(real(entry));
                }
            }
        } catch (IOException | RuntimeException unreadable) {
            return Optional.empty();
        }

        return Optional.empty();
    }

    // region Package methods

    /**
     * Trusts a control checkout. A directory under Synesis's lane storage is refused: it is where an agent's worktree
     * lives, and a worktree an agent turned into a repository must not become a control repository that claims others.
     *
     * @param controlRoot control checkout Synesis was handed as a project root
     */
    static void trust(Path controlRoot) {
        var git = real(controlRoot).resolve(".git");
        if (Files.isDirectory(git) && !git.toString().contains(LANE_STORAGE_SEGMENT)) {
            TRUSTED_CONTROL_GIT_DIRECTORIES.add(git);
        }
    }

    /**
     * Binds the linked worktree that contains {@code directory}, when a trusted control repository lists it.
     *
     * @param directory a worktree root or a folder inside one
     * @return the binding, or {@code null} for a directory that is not a listed linked worktree
     */
    static GitWorktreeBinding of(Path directory) {
        var top = directory.toAbsolutePath().normalize();
        while (top != null && !Files.exists(top.resolve(".git"))) {
            top = top.getParent();
        }

        if (top == null || !Files.isRegularFile(top.resolve(".git"))) {
            return null;
        }

        for (var controlGit : TRUSTED_CONTROL_GIT_DIRECTORIES) {
            var administrative = administrativeDirectory(controlGit, top);
            if (administrative.isPresent()) {
                return new GitWorktreeBinding(administrative.get(), controlGit, real(top));
            }
        }

        return null;
    }

    /**
     * Names the bound directories to Git, which then ignores the worktree's own {@code .git} file.
     *
     * @param environment process environment overrides to add to
     */
    void applyTo(Map<String, String> environment) {
        environment.put("GIT_DIR", gitDirectory.toString());
        environment.put("GIT_COMMON_DIR", commonDirectory.toString());
        environment.put("GIT_WORK_TREE", workTree.toString());
    }

    // region Path helpers

    /**
     * Tells whether a recorded path names the expected file, comparing file identity when both exist.
     *
     * @param claimed  path recorded by the control repository
     * @param expected the worktree's {@code .git} file
     * @return whether they are the same file
     * @throws IOException if the identity check fails
     */
    private static boolean sameFile(Path claimed, Path expected) throws IOException {
        if (Files.exists(claimed) && Files.exists(expected)) {
            return Files.isSameFile(claimed, expected);
        }

        return claimed.toAbsolutePath().normalize().equals(expected.toAbsolutePath().normalize());
    }

    /**
     * Resolves a path to its real form, falling back to the normalized absolute path when it cannot be resolved.
     *
     * @param path path to resolve
     * @return real or normalized path
     */
    private static Path real(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException unavailable) {
            return path.toAbsolutePath().normalize();
        }
    }
}
