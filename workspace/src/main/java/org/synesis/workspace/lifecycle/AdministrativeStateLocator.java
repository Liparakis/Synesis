package org.synesis.workspace.lifecycle;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import org.synesis.workspace.infrastructure.digest.Sha256;
import org.synesis.workspace.lifecycle.process.GitProcessRunner;
import org.synesis.workspace.lifecycle.process.GitRepositoryLayout;

/**
 * Resolves Synesis administrative state from the canonical Git common directory rather than from a mutable worktree
 * path or a project UUID.
 *
 * <p>The locator deliberately keeps administrative journals outside the control checkout. A linked worktree and its
 * main checkout therefore share one administrative identity, while unrelated repositories remain isolated. The
 * returned paths are ordinary local paths; this class does not create a daemon, service, or database.</p>
 */
public final class AdministrativeStateLocator {

    // region Constants

    /**
     * Name of the application directory under the host's local state root.
     */
    private static final String APPLICATION_DIRECTORY = "Synesis";

    // region Fields

    /**
     * Local state directory that holds every repository's administrative state.
     */
    private final Path stateRoot;

    // region Constructors

    /**
     * Creates a locator using the current host environment.
     */
    public AdministrativeStateLocator() {
        this(applicationStateRoot());
    }

    /**
     * Creates a locator rooted at an explicit local state directory.
     *
     * @param stateRoot local state directory used for repository administration
     */
    public AdministrativeStateLocator(Path stateRoot) {
        this.stateRoot = normalize(stateRoot, "stateRoot");
    }

    // region Public methods

    /**
     * Derives a stable repository identity from a canonical common directory.
     *
     * @param commonDirectory canonical Git common directory
     * @return lower-case SHA-256 identity
     */
    public static String identity(Path commonDirectory) {
        Objects.requireNonNull(commonDirectory, "commonDirectory");
        return Sha256.hex(canonicalPath(commonDirectory).toString().replace('\\', '/'));
    }

    /**
     * Returns the host-appropriate local Synesis state root.
     *
     * @return local state root
     */
    public static Path applicationStateRoot() {
        var os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String base;
        if (os.contains("win")) {
            base = System.getenv("LOCALAPPDATA");
            if (base == null || base.isBlank()) {
                base = Path.of(System.getProperty("user.home"), "AppData", "Local").toString();
            }
        } else if (os.contains("mac")) {
            base = Path.of(System.getProperty("user.home"), "Library", "Application Support").toString();
        } else {
            base = System.getenv("XDG_STATE_HOME");
            if (base == null || base.isBlank()) {
                base = Path.of(System.getProperty("user.home"), ".local", "state").toString();
            }
        }

        return Path.of(base).toAbsolutePath().normalize().resolve(APPLICATION_DIRECTORY);
    }

    /**
     * Resolves the canonical administrative state for a repository.
     *
     * @param repositoryRoot repository worktree or checkout
     * @return resolved repository identity and administrative paths
     * @throws IOException when Git cannot resolve the common directory
     */
    public Resolution resolve(Path repositoryRoot) throws IOException {
        var root = normalize(repositoryRoot, "repositoryRoot");
        var common = resolveGitCommonDirectory(root);
        var identity = identity(common);
        var admin = stateRoot.resolve("repositories").resolve(identity).resolve("admin");
        return new Resolution(root, common, identity, admin, admin.resolve("baseline"), admin.resolve("reset"), admin.resolve("index"));
    }

    /**
     * Resolves the canonical Git common directory for a repository.
     *
     * @param repositoryRoot repository worktree or checkout
     * @return canonical Git common directory
     * @throws IOException when the repository is not a valid Git checkout
     */
    public Path resolveGitCommonDirectory(Path repositoryRoot) throws IOException {
        var root = normalize(repositoryRoot, "repositoryRoot");
        // Read from the checkout when its layout is a plain one: this is asked on every tool call, and a Git process each
        // time was most of what a call cost
        var onDisk = GitRepositoryLayout.commonDirectory(root);
        if (onDisk.isPresent()) {
            return canonicalPath(onDisk.get());
        }

        // A directory with no .git in it or above it is in no repository. Synesis checks a provider in such a directory on
        // every admission, and asked Git about it each time
        if (GitRepositoryLayout.mayBeInsideARepository(root)) {
            try {
                var result = GitProcessRunner.runResult(root, "rev-parse", "--path-format=absolute", "--git-common-dir");
                if (result.exitCode() == 0 && !result.output().isBlank()) {
                    return canonicalPath(root.resolve(result.output()));
                }
            } catch (IOException unavailable) {
                // Git could not be asked, so there is no answer
            }
        }

        // Neither the layout nor Git names a common directory. Guessing one from a bare look at .git gave a repository
        // identity to a directory that held no repository, and to a linked worktree the identity of its own Git
        // directory instead of the shared one
        throw new IOException("GIT_COMMON_DIRECTORY_UNAVAILABLE");
    }

    // region Path helpers

    /**
     * Makes a path absolute and normalized.
     *
     * @param path path
     * @param name parameter name for the null check
     * @return absolute normalized path
     */
    private static Path normalize(Path path, String name) {
        return Objects.requireNonNull(path, name).toAbsolutePath().normalize();
    }

    /**
     * Resolves a path to its real form, falling back to the normalized absolute path when it does not exist.
     *
     * @param path path
     * @return canonical path
     */
    private static Path canonicalPath(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException unavailable) {
            return path.toAbsolutePath().normalize();
        }
    }

    // region Nested types

    /**
     * Resolved administrative identity and journal roots.
     *
     * @param repositoryRoot     requested repository root
     * @param commonDirectory    canonical Git common directory
     * @param repositoryIdentity stable common-directory identity
     * @param administrativeRoot external Synesis administrative root
     * @param baselineRoot       baseline transaction state
     * @param resetRoot          reset transaction state
     * @param indexRoot          real-index synchronization state
     */
    public record Resolution(Path repositoryRoot, Path commonDirectory, String repositoryIdentity, Path administrativeRoot, Path baselineRoot, Path resetRoot, Path indexRoot) {

        /**
         * Validates and normalizes the resolved paths.
         */
        public Resolution {
            repositoryRoot = normalize(repositoryRoot, "repositoryRoot");
            commonDirectory = normalize(commonDirectory, "commonDirectory");
            Objects.requireNonNull(repositoryIdentity, "repositoryIdentity");
            administrativeRoot = normalize(administrativeRoot, "administrativeRoot");
            baselineRoot = normalize(baselineRoot, "baselineRoot");
            resetRoot = normalize(resetRoot, "resetRoot");
            indexRoot = normalize(indexRoot, "indexRoot");
        }
    }
}
