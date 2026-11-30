package org.synesis.workspace.application.provider;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.synesis.workspace.infrastructure.digest.Sha256;

/**
 * Lists the files that setting up a project for agents created or changed, so {@code synesis init}
 * can tell the person every place it wrote to, inside the project and outside it (ADR-0103 stage 2).
 *
 * <p>Only the places setup can write are watched: Synesis's own {@code .synesis} directory, Git's
 * private exclude file, {@code AGENTS.md}, the files the caller names (the registry of known projects
 * in Synesis's per-computer state folder), and, for every registered provider, its project
 * configuration, its MCP configuration (the user-wide Codex file among them), the instruction
 * file an earlier version wrote, and its installed manual. The isolated worktree a connected agent
 * is given lives in Synesis's own per-computer workspace folder and is reported by the provider
 * install that creates it, not here. Watching these instead of walking the
 * project keeps the cost independent of the project's size and never reads user code. The file
 * contents are compared by hash and are not kept or printed. A file Synesis removed is reported by
 * the caller that removed it.</p>
 */
public final class TouchedFiles {

    // region Constants

    /**
     * Synesis's own folder in the project, watched only for whether it exists.
     */
    private static final String PROJECT_STATE = ".synesis";

    /**
     * What stands for the state folder in a snapshot, since its content is not compared.
     */
    private static final String DIRECTORY_MARKER = "directory";

    /**
     * Git's private exclude file, relative to the project.
     */
    private static final String GIT_EXCLUDE = ".git/info/exclude";

    /**
     * The shared agent instructions file, relative to the project.
     */
    private static final String AGENTS_FILE = "AGENTS.md";

    // endregion

    // region Fields

    /**
     * The absolute, normalized project root.
     */
    private final Path root;

    /**
     * Further files outside this class's knowledge that setup writes.
     */
    private final List<Path> elsewhere;

    /**
     * The hash of every watched path that existed before setup.
     */
    private final Map<Path, String> before;

    // endregion

    // region Constructors

    /**
     * Creates a snapshot.
     *
     * @param root      the project root
     * @param elsewhere further files watched
     * @param before    the watched paths' hashes
     */
    private TouchedFiles(Path root, List<Path> elsewhere, Map<Path, String> before) {
        this.root = root;
        this.elsewhere = elsewhere;
        this.before = before;
    }

    // endregion

    // region Public operations

    /**
     * Records the watched paths as they are now.
     *
     * @param projectRoot project root
     * @param elsewhere   further files setup writes that this class does not know, such as the registry of known projects
     * @return a snapshot to ask {@link #changes()} of after setup
     */
    public static TouchedFiles watch(Path projectRoot, List<Path> elsewhere) {
        var root = projectRoot.toAbsolutePath().normalize();
        return new TouchedFiles(root, List.copyOf(elsewhere), snapshot(root, elsewhere));
    }

    /**
     * Compares the watched paths with the snapshot.
     *
     * @return created and changed paths, project paths first, each group in path order
     */
    public List<Entry> changes() {
        var inside = new ArrayList<Entry>();
        var outside = new ArrayList<Entry>();
        snapshot(root, elsewhere).forEach((path, hash) -> {
            var was = before.get(path);
            if (hash.equals(was)) {
                return;
            }

            var kind = was == null ? Kind.CREATED : Kind.CHANGED;
            if (path.startsWith(root)) {
                inside.add(new Entry(kind, relative(path)));
            } else {
                outside.add(new Entry(kind, path.toString()));
            }
        });
        inside.addAll(outside);
        return List.copyOf(inside);
    }

    // endregion

    // region Helpers

    /**
     * Spells a project path relative to the root with {@code /} separators, the state folder with a trailing one.
     *
     * @param path a path inside the project
     * @return the relative spelling
     */
    private String relative(Path path) {
        var text = root.relativize(path).toString().replace('\\', '/');
        return path.getFileName().toString().equals(PROJECT_STATE) ? text + "/" : text;
    }

    /**
     * Hashes every watched path that exists now.
     *
     * @param root      the project root
     * @param elsewhere further files watched
     * @return the hashes, in path order
     */
    private static Map<Path, String> snapshot(Path root, List<Path> elsewhere) {
        var state = new TreeMap<Path, String>();
        // Only whether the state directory exists: its files change on every command and are not setup's output
        if (Files.isDirectory(root.resolve(PROJECT_STATE))) {
            state.put(root.resolve(PROJECT_STATE), DIRECTORY_MARKER);
        }
        record(state, root.resolve(GIT_EXCLUDE));
        record(state, root.resolve(AGENTS_FILE));
        elsewhere.forEach(file -> record(state, file));
        var manuals = new ProviderManualService();
        for (var provider : ProviderRegistry.providers()) {
            record(state, provider.configurationPath(root));
            record(state, provider.mcpConfigurationPath(root));
            provider.retiredProjectInstructions(root).ifPresent(path -> record(state, path));
            var manual = manuals.skillDirectory(provider.id());
            // The empty file installation takes its cross-process lock on stays beside the manual
            record(state, manual.resolveSibling(ProviderManualService.MANUAL_NAME + ".lock"));
            if (Files.isDirectory(manual)) {
                try (var files = Files.walk(manual)) {
                    files.filter(Files::isRegularFile).forEach(file -> record(state, file));
                } catch (IOException unreadable) {
                    // A manual that cannot be listed is reported by the provider install that wrote it
                }
            }
        }
        return state;
    }

    /**
     * Records the hash of one regular file, or the name of the failure that kept it from being read.
     *
     * @param state the snapshot
     * @param path  the file, or {@code null} when the provider has none
     */
    private static void record(Map<Path, String> state, Path path) {
        if (path == null || !Files.isRegularFile(path)) {
            return;
        }

        var key = path.toAbsolutePath().normalize();
        try {
            state.put(key, Sha256.hex(path));
        } catch (IOException unreadable) {
            state.put(key, unreadable.getClass().getSimpleName());
        }
    }

    // endregion

    // region Types

    /**
     * What happened to a watched path.
     */
    public enum Kind {
        /**
         * The path did not exist before.
         */
        CREATED,
        /**
         * The path existed and its content changed.
         */
        CHANGED
    }

    /**
     * One created or changed path.
     *
     * @param kind what happened
     * @param path the path, relative to the project root with {@code /} separators when inside it,
     *             otherwise absolute
     */
    public record Entry(Kind kind, String path) {
    }

    // endregion
}
