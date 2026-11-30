package org.synesis.workspace.lifecycle;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.UUID;
import org.synesis.workspace.infrastructure.filesystem.AtomicFiles;

/**
 * Maintains the narrow repository-private Git exclusion contract used by Synesis runtime state.
 *
 * <p>The service changes only {@code info/exclude}; it does not change tracked files, inspect provider ownership, or
 * claim the surrounding {@code .synesis} or {@code .codex} directories. Git exclusions affect visibility only. An
 * exclude file that is a link or not a regular file is refused rather than written through.</p>
 *
 * @since 1.0
 */
@SuppressWarnings("DuplicatedCode")
public final class RepositoryPrivateStateService {

    // region Constants

    /**
     * Exact root-anchored exclusions owned by Synesis.
     */
    public static final List<String> SYNESIS_EXCLUSIONS = List.of("/.synesis/local/", "/.synesis/coordination/", "/.codex/hooks.json");

    /**
     * Serializes the read-modify-write of exclude files within this process.
     */
    private static final Object LOCK = new Object();

    // region Constructors

    /**
     * Prevents instantiation of this static utility.
     */
    private RepositoryPrivateStateService() {
    }

    // region Public methods

    /**
     * Ensures the exact exclusions exist in the repository's canonical common Git directory while preserving unrelated
     * content.
     *
     * @param repositoryRoot checkout or linked worktree
     * @throws IOException if Git metadata or the canonical exclude file cannot be safely updated
     */
    public static void ensure(Path repositoryRoot) throws IOException {
        if (repositoryRoot == null || !Files.isDirectory(repositoryRoot)) {
            return;
        }

        Path common;
        try {
            common = new AdministrativeStateLocator().resolveGitCommonDirectory(repositoryRoot);
        } catch (IOException unavailable) {
            // A project that is not a Git checkout yet has no exclude file to maintain
            if (!Files.exists(repositoryRoot.resolve(".git"))) {
                return;
            }

            throw unavailable;
        }

        var exclude = common.resolve("info").resolve("exclude");
        synchronized (LOCK) {
            if (Files.exists(exclude, LinkOption.NOFOLLOW_LINKS) && (Files.isSymbolicLink(exclude) || !Files.isRegularFile(exclude, LinkOption.NOFOLLOW_LINKS))) {
                throw new IOException("GIT_EXCLUDE_NOT_REGULAR");
            }

            var existing = Files.exists(exclude) ? Files.readString(exclude, StandardCharsets.UTF_8) : "";
            var updated = appendMissing(existing);
            if (updated.equals(existing)) {
                return;
            }

            Files.createDirectories(exclude.getParent());
            var temporary = exclude.resolveSibling(exclude.getFileName() + ".tmp-" + UUID.randomUUID());
            Files.writeString(temporary, updated, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            AtomicFiles.replaceFromTemporary(temporary, exclude);
        }
    }

    // region Exclusion helpers

    /**
     * Appends each missing exclusion on its own line, in the file's own line ending.
     *
     * @param existing current exclude content
     * @return the content with every exclusion present
     */
    private static String appendMissing(String existing) {
        var newline = existing.contains("\r\n") ? "\r\n" : "\n";
        var result = new StringBuilder(existing);
        for (var exclusion : SYNESIS_EXCLUSIONS) {
            if (hasLine(existing, exclusion)) {
                continue;
            }

            if (!result.isEmpty() && !result.toString().endsWith("\n") && !result.toString().endsWith("\r")) {
                result.append(newline);
            }

            result.append(exclusion).append(newline);
        }

        return result.toString();
    }

    /**
     * Tells whether a line, ignoring surrounding blanks, is exactly the exclusion.
     *
     * @param content  exclude content
     * @param expected exclusion
     * @return whether it is present
     */
    private static boolean hasLine(String content, String expected) {
        return content.lines().anyMatch(line -> line.trim().equals(expected));
    }
}
