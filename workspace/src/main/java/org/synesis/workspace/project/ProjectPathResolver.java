package org.synesis.workspace.project;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;

import org.synesis.projectrecord.guardrail.ScopeMatcher;

/**
 * Resolves trusted hook paths to normalized project-relative scopes.
 *
 * <p>The result is taken from the target's real on-disk path, not from how the caller spelled it. Scope matching is
 * case-sensitive, so on a case-insensitive filesystem {@code SRC/protocol/Foo.java} would otherwise slip past a
 * {@code src/protocol/**} constraint, and a symbolic link to a protected directory would do the same.</p>
 */
public final class ProjectPathResolver {

    // region Constructors

    /**
     * Prevents instantiation of this static utility.
     */
    private ProjectPathResolver() {
    }

    // endregion

    // region Public methods

    /**
     * Resolves an absolute or project-relative path.
     *
     * @param projectRoot project root directory
     * @param rawPath     raw path from the provider payload
     * @return normalized project-relative path in its on-disk spelling, or {@code null} for blank input
     * @throws IllegalArgumentException if the path, or what it links to, lies outside the project root, or cannot be
     *                                  resolved
     */
    public static String resolve(Path projectRoot, String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }

        var root = Objects.requireNonNull(projectRoot, "projectRoot").toAbsolutePath().normalize();
        var spelled = Path.of(rawPath);
        var target = (spelled.isAbsolute() ? spelled : root.resolve(spelled)).normalize();
        if (!target.startsWith(root)) {
            throw new IllegalArgumentException("Target path outside project root: " + rawPath);
        }

        var realRoot = realPath(root, rawPath);
        var realTarget = realPath(target, rawPath);
        if (!realTarget.startsWith(realRoot)) {
            throw new IllegalArgumentException("Target path outside project root: " + rawPath);
        }

        return ScopeMatcher.normalizePath(realRoot.relativize(realTarget).toString());
    }

    // endregion

    // region Resolution

    /**
     * Resolves links and the on-disk case of the deepest existing ancestor, then appends the part that does not exist
     * yet, such as the name of a file about to be created.
     *
     * @param path    absolute normalized path
     * @param rawPath caller's spelling, for the error message
     * @return real path of the existing part followed by the rest
     * @throws IllegalArgumentException if the existing part cannot be resolved
     */
    private static Path realPath(Path path, String rawPath) {
        var existing = path;
        // A dangling link counts as existing, so it fails to resolve instead of being treated as a new file
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
        }

        if (existing == null) {
            return path;
        }

        try {
            return existing.toRealPath().resolve(existing.relativize(path));
        } catch (IOException failure) {
            throw new IllegalArgumentException("Cannot resolve target path: " + rawPath, failure);
        }
    }

    // endregion
}
