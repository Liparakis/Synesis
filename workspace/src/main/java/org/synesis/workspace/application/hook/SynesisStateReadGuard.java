package org.synesis.workspace.application.hook;

import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.synesis.workspace.application.project.execution.ApplicationStatePaths;

/**
 * Keeps Claude Code's own file tools ({@code Read}, {@code Glob}, {@code Grep}) away from Synesis's state and keys
 * (ADR-0104, "Keys and the provider's own tools"). The sandbox confines {@code run_command}; these tools are the
 * provider's and run outside it, so the PreToolUse hook is the only place Synesis can refuse them.
 *
 * <p>Refused: any path with a {@code .synesis} component (the project's coordination log, the node key and the
 * operator key live under {@code .synesis/local/profile}), and anything under the application-state folders
 * ({@link ApplicationStatePaths}: other lanes' worktrees, the default Link identity, the daemon endpoint). The one
 * exception is the agent's own lane worktree, which sits inside the application state: the nearest ancestor of the
 * event's working directory that holds {@code .synesis/local/workspace-binding.json}, else the working directory. A
 * search whose root is above a protected folder and not inside the lane is refused too, because it would read the
 * folder. Deny rules in the provider's settings cannot carve that exception out, which is why this is a hook.</p>
 *
 * <p>Best effort by nature: a search rooted in the lane still reaches the lane's own tracked {@code .synesis}
 * files, which hold no key. A Codex agent has no such tool to guard: its reads go through a shell inside Codex's own
 * sandbox, which Synesis does not control (ADR-0104, residual risk).</p>
 */
final class SynesisStateReadGuard {

    // region Constants

    /**
     * The folder name of Synesis state, refused at any depth below a lane.
     */
    private static final String PROTECTED_COMPONENT = ".synesis";

    /**
     * The characters that make a segment a glob rather than a literal name.
     */
    private static final String GLOB_SYNTAX = "*?[]{}";

    /**
     * The trailing dots and spaces Windows drops from a file name, so {@code .synesis.} names {@code .synesis}.
     */
    private static final Pattern TRAILING_DOTS_AND_SPACES = Pattern.compile("[. ]+$");

    /**
     * The 8.3 short names Windows can give {@code .synesis}, which open the same folder.
     */
    private static final Pattern SHORT_NAME = Pattern.compile("synesi~\\d+");

    /**
     * The file whose presence marks a folder as a lane worktree.
     */
    private static final String LANE_MARKER = ".synesis/local/workspace-binding.json";

    /**
     * The reason given for a read of Synesis state.
     */
    private static final String REASON = "Synesis keeps its state and keys there. Read the project through the files of your own worktree and Synesis's tools, not through its state.";

    /**
     * The reason given for a search that would walk into Synesis state.
     */
    private static final String SEARCH_REASON = "That search would cover Synesis's state and keys. Search your own assigned worktree instead: pass its path as the path of the call. "
            + "Synesis's status tool reports it as the worktree (the assignedWorktree of a workspace refusal).";

    /**
     * The reason given for a call the guard could not judge, which is refused.
     */
    static final String UNDECIDED_REASON = "Synesis could not decide whether this read is allowed, so it is refused.";

    // endregion

    // region Constructors

    /**
     * Prevents instantiation of this holder of static helpers.
     */
    private SynesisStateReadGuard() {
    }

    // endregion

    // region Package methods

    /**
     * Decides one tool call.
     *
     * @param toolName  the provider's tool name
     * @param toolInput the call's input
     * @param cwd       the event's working directory, or {@code null}
     * @return the reason to refuse, or empty to leave the call to the provider's normal permission flow
     */
    static Optional<String> denial(String toolName, Map<String, Object> toolInput, String cwd) {
        if (toolName == null || toolInput == null || !List.of("Read", "Glob", "Grep").contains(toolName)) {
            return Optional.empty();
        }
        Path working = absolute(cwd == null ? "." : cwd, null);
        Path lane = lane(working);
        boolean bound = Files.isRegularFile(lane.resolve(LANE_MARKER));
        List<Path> states = ApplicationStatePaths.roots();
        List<Path> targets = new ArrayList<>();
        for (String field : List.of("file_path", "notebook_path", "path")) {
            if (toolInput.get(field) instanceof String text && !text.isBlank()) {
                targets.add(absolute(text, working));
            }
        }
        boolean search = !toolName.equals("Read");
        // A search with no path starts in the working directory.
        if (search && targets.isEmpty()) {
            targets.add(working);
        }
        Path base = targets.isEmpty() ? working : targets.getFirst();
        for (String field : List.of("pattern", "glob")) {
            if (field.equals("pattern") && toolName.equals("Grep")) {
                continue;
            }
            if (toolInput.get(field) instanceof String pattern && !pattern.isBlank()) {
                if (hasProtectedSegment(pattern)) {
                    return Optional.of(REASON);
                }
                String prefix = literalPrefix(pattern);
                if (!prefix.isEmpty()) {
                    targets.add(absolute(prefix, base));
                }
            }
        }
        for (Path target : targets) {
            if (refused(target, search, lane, states)) {
                return Optional.of(REASON);
            }
            // A search rooted in the control checkout, or in a folder above a .synesis directory, reaches the keys.
            if (search && !(bound && target.startsWith(lane)) && coversProjectState(target, working)) {
                return Optional.of(SEARCH_REASON);
            }
        }
        return Optional.empty();
    }

    // endregion

    // region Helpers

    /**
     * Tells whether reading or searching a path reaches Synesis state: a {@code .synesis} segment below the lane, or an
     * application state root (or, for a search, a folder above one).
     *
     * @param target the resolved target
     * @param search whether the call searches below the target
     * @param lane   the caller's lane worktree, or its working directory
     * @param states the application state roots
     * @return whether the call must be refused
     */
    private static boolean refused(Path target, boolean search, Path lane, List<Path> states) {
        // The exception holds for a lane worktree inside the state, not for a working directory above it (a home folder).
        boolean inLane = target.startsWith(lane) && states.stream().noneMatch(state -> state.startsWith(lane));
        // The lane's own path may run through a folder called .synesis (the state folder is ~/.synesis on Linux), so only
        // what is below the lane is judged.
        for (Path part : inLane ? lane.relativize(target) : target) {
            if (namesState(part.toString())) {
                return true;
            }
        }
        if (inLane) {
            return false;
        }
        for (Path state : states) {
            if (target.startsWith(state) || search && state.startsWith(target)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a search rooted at {@code target} would walk into a {@code .synesis} directory: the target holds one, or
     * is the working directory's project root or a folder above it.
     */
    private static boolean coversProjectState(Path target, Path working) {
        if (Files.isDirectory(target.resolve(PROTECTED_COMPONENT))) {
            return true;
        }
        for (Path current = working; current != null; current = current.getParent()) {
            if (current.startsWith(target) && Files.isDirectory(current.resolve(PROTECTED_COMPONENT))) {
                return true;
            }
        }
        return false;
    }

    /** The folder an agent may read inside the application state: its own lane worktree. */
    private static Path lane(Path working) {
        for (Path current = working; current != null; current = current.getParent()) {
            if (Files.isRegularFile(current.resolve(LANE_MARKER))) {
                return current;
            }
        }
        return working;
    }

    /**
     * Tells whether a pattern has a segment that can name a {@code .synesis} folder.
     *
     * @param pattern the glob
     * @return whether a segment can name {@code .synesis}
     */
    private static boolean hasProtectedSegment(String pattern) {
        for (String segment : pattern.split("[/\\\\]")) {
            if (namesState(segment)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Tells whether one path segment, literal or glob, can name the {@code .synesis} folder: in any case, with the
     * trailing dots and spaces Windows drops from a name, as its 8.3 short name, or as a glob that matches it. A bare
     * {@code *} or {@code **} is let through: it matches every name, and refusing it would refuse every search, so a
     * search rooted in the lane still reaches the lane's own {@code .synesis} through it (the best effort the class
     * names). A glob that cannot be parsed is taken to name it.
     *
     * @param segment one segment of a path or a glob
     * @return whether it can name {@code .synesis}
     */
    private static boolean namesState(String segment) {
        var name = TRAILING_DOTS_AND_SPACES.matcher(segment.toLowerCase(Locale.ROOT)).replaceAll("");
        if (name.equals(PROTECTED_COMPONENT) || SHORT_NAME.matcher(name).matches()) {
            return true;
        }

        if (name.equals("*") || name.equals("**") || name.chars().noneMatch(c -> GLOB_SYNTAX.indexOf(c) >= 0)) {
            return false;
        }

        try {
            return FileSystems.getDefault().getPathMatcher("glob:" + name).matches(Path.of(PROTECTED_COMPONENT));
        } catch (IllegalArgumentException malformed) {
            return true;
        }
    }

    /** The directory part of a glob before its first wildcard, which names where the search starts. */
    private static String literalPrefix(String pattern) {
        int wildcard = -1;
        for (int i = 0; i < pattern.length() && wildcard < 0; i++) {
            if ("*?[{".indexOf(pattern.charAt(i)) >= 0) {
                wildcard = i;
            }
        }
        String literal = wildcard < 0 ? pattern : pattern.substring(0, wildcard);
        int separator = Math.max(literal.lastIndexOf('/'), literal.lastIndexOf('\\'));
        return wildcard < 0 ? literal : separator < 0 ? "" : literal.substring(0, separator + 1);
    }

    /** Resolves a path as the provider would, through symbolic links where it exists; an unreadable path stays as written. */
    private static Path absolute(String text, Path base) {
        try {
            Path path = Path.of(text);
            Path resolved = path.isAbsolute() || base == null ? path.toAbsolutePath() : base.resolve(path);
            return ApplicationStatePaths.real(resolved.normalize());
        } catch (InvalidPathException malformed) {
            return Path.of("/").resolve(PROTECTED_COMPONENT);
        }
    }

    // endregion
}
