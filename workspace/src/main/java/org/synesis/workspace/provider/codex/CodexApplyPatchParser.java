package org.synesis.workspace.provider.codex;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Parses only the bounded file-directive grammar used by Codex {@code apply_patch}.
 *
 * <p>The parser reports which files a patch touches and how, so a hook can check them before Codex applies it. It
 * never reads hunk content. A directive it does not know, a path that could leave the project, or a patch over any
 * bound makes the whole patch invalid, because a hook must not approve a patch whose effect it cannot name. An exact
 * repeat of a change is reported once.
 */
public final class CodexApplyPatchParser {

    // region Constants

    /**
     * Longest patch accepted, in characters.
     */
    private static final int MAX_PATCH_LENGTH = 64 * 1024;

    /**
     * Most lines accepted in one patch.
     */
    private static final int MAX_LINES = 4_096;

    /**
     * Most distinct file changes accepted in one patch.
     */
    private static final int MAX_FILES = 64;

    /**
     * Longest path accepted in a directive.
     */
    private static final int MAX_PATH_LENGTH = 512;

    /**
     * The fewest lines a patch can have: the two markers around one directive.
     */
    private static final int MIN_LINES = 3;

    /**
     * The first line of every patch.
     */
    private static final String BEGIN_PATCH = "*** Begin Patch";

    /**
     * The last line of every patch.
     */
    private static final String END_PATCH = "*** End Patch";

    /**
     * The directive that renames the file of the Update File directive before it.
     */
    private static final String MOVE_TO = "*** Move to:";

    /**
     * The marker an update hunk may end with; it names no file.
     */
    private static final String END_OF_FILE = "*** End of File";

    /**
     * The prefix of every directive; a hunk line never starts with it.
     */
    private static final String DIRECTIVE_PREFIX = "*** ";

    /**
     * The directives that each name one file, with the operation they stand for.
     */
    private static final Map<String, Operation> FILE_DIRECTIVES = Map.of("*** Add File:", Operation.ADD, "*** Update File:", Operation.UPDATE, "*** Delete File:", Operation.DELETE);

    /**
     * A Windows drive prefix, absolute ({@code C:/}) or drive-relative ({@code C:name}).
     */
    private static final Pattern DRIVE_PREFIX = Pattern.compile("^[A-Za-z]:.*");

    /**
     * Separates the parts of a change's identity; it cannot appear in an accepted path.
     */
    private static final String KEY_SEPARATOR = "\u0000";

    // endregion

    // region Constructors

    /**
     * Creates the bounded parser.
     */
    public CodexApplyPatchParser() {
    }

    // endregion

    // region Public methods

    /**
     * Parses a complete, bounded Codex patch without applying it.
     *
     * @param patch complete patch text
     * @return normalized file changes or a bounded error
     */
    public ParseResult parse(String patch) {
        if (patch == null || patch.isBlank()) {
            return invalid("Patch is empty");
        }

        if (patch.length() > MAX_PATCH_LENGTH) {
            return invalid("Patch exceeds the maximum accepted size");
        }

        var lines = patch.strip().split("\\R", -1);
        if (lines.length > MAX_LINES || lines.length < MIN_LINES || !BEGIN_PATCH.equals(lines[0]) || !END_PATCH.equals(lines[lines.length - 1])) {
            return invalid("Patch markers are missing or malformed");
        }

        var unique = new LinkedHashMap<String, FileChange>();
        // The change of the latest file directive, when it was an Update File: the only change a move can rename
        FileChange openUpdate = null;
        for (var index = 1; index < lines.length - 1; index++) {
            var line = lines[index];
            var directive = fileDirective(line);
            if (directive != null) {
                var operation = FILE_DIRECTIVES.get(directive);
                var change = change(operation, pathAfter(line, directive), null);
                if (change == null) {
                    return invalid("Malformed " + directive.substring(DIRECTIVE_PREFIX.length(), directive.length() - 1) + " directive");
                }

                unique.putIfAbsent(key(change), change);
                openUpdate = operation == Operation.UPDATE ? change : null;
            } else if (line.startsWith(MOVE_TO)) {
                var destination = safePath(pathAfter(line, MOVE_TO));
                if (destination == null || unique.isEmpty()) {
                    return invalid("Move directive has no preceding source file");
                }

                if (openUpdate == null) {
                    return invalid("Move directive must follow an Update File directive");
                }

                unique.remove(key(openUpdate));
                var move = change(Operation.MOVE, openUpdate.sourcePath(), destination);
                unique.putIfAbsent(key(move), move);
                openUpdate = null;
            } else if (line.startsWith(DIRECTIVE_PREFIX) && !line.equals(END_OF_FILE)) {
                return invalid("Unsupported patch directive");
            }

            if (unique.size() > MAX_FILES) {
                return invalid("Patch contains too many file changes");
            }
        }

        if (unique.isEmpty()) {
            return invalid("Patch contains no file directives");
        }

        return new ParseResult(new ArrayList<>(unique.values()), null);
    }

    // endregion

    // region Directives

    /**
     * Finds the file directive a line starts with.
     *
     * @param line one patch line
     * @return the directive, or {@code null} when the line starts with none
     */
    private static String fileDirective(String line) {
        return FILE_DIRECTIVES.keySet().stream().filter(line::startsWith).findFirst().orElse(null);
    }

    /**
     * Returns the path a directive names.
     *
     * @param line      the directive line
     * @param directive the directive it starts with
     * @return the trimmed rest of the line
     */
    private static String pathAfter(String line, String directive) {
        return line.substring(directive.length()).trim();
    }

    /**
     * Builds a change from validated paths.
     *
     * @param operation   the operation
     * @param source      the raw source path
     * @param destination the raw destination path, or {@code null} for an operation other than a move
     * @return the change, or {@code null} when a path is unsafe
     */
    private static FileChange change(Operation operation, String source, String destination) {
        var safeSource = safePath(source);
        var safeDestination = destination == null ? null : safePath(destination);
        if (safeSource == null || destination != null && safeDestination == null) {
            return null;
        }

        return new FileChange(operation, safeSource, safeDestination);
    }

    /**
     * Accepts a path only when it is relative and stays inside the project: no root, drive, empty, {@code .} or
     * {@code ..} segment, and no NUL or line break.
     *
     * @param raw the path as written in the patch
     * @return the path with forward slashes, or {@code null} when it is unsafe
     */
    private static String safePath(String raw) {
        if (raw == null || raw.isBlank() || raw.length() > MAX_PATH_LENGTH || raw.indexOf('\0') >= 0 || raw.indexOf('\r') >= 0 || raw.indexOf('\n') >= 0) {
            return null;
        }

        var path = raw.replace('\\', '/');
        if (path.startsWith("/") || DRIVE_PREFIX.matcher(path).matches()) {
            return null;
        }

        for (var segment : path.split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                return null;
            }
        }

        try {
            var normalized = Path.of(path).normalize();
            return normalized.isAbsolute() || normalized.startsWith("..") ? null : path;
        } catch (RuntimeException failure) {
            return null;
        }
    }

    /**
     * Identifies a change, so an exact repeat is reported once.
     *
     * @param change the change
     * @return its identity
     */
    private static String key(FileChange change) {
        return change.operation() + KEY_SEPARATOR + change.sourcePath() + KEY_SEPARATOR + change.destinationPath();
    }

    /**
     * Builds a failed result.
     *
     * @param message what was wrong
     * @return the result
     */
    private static ParseResult invalid(String message) {
        return new ParseResult(List.of(), message);
    }

    // endregion

    // region Types

    /**
     * Supported file-level patch operations.
     */
    public enum Operation {

        /**
         * Adds a file.
         */
        ADD,

        /**
         * Updates a file.
         */
        UPDATE,

        /**
         * Deletes a file.
         */
        DELETE,

        /**
         * Moves a file from source to destination.
         */
        MOVE
    }

    /**
     * One normalized file-level patch operation.
     *
     * @param operation       operation kind
     * @param sourcePath      normalized source path
     * @param destinationPath normalized destination path for moves
     */
    public record FileChange(Operation operation, String sourcePath, String destinationPath) {

        /**
         * Validates the operation shape.
         *
         * @throws IllegalArgumentException when the operation or source is missing, a move has no destination, or
         *                                  another operation has one
         */
        public FileChange {
            if (operation == null || sourcePath == null || sourcePath.isBlank()) {
                throw new IllegalArgumentException("Patch change requires an operation and source path");
            }

            if (operation == Operation.MOVE && (destinationPath == null || destinationPath.isBlank())) {
                throw new IllegalArgumentException("Move change requires a destination path");
            }

            if (operation != Operation.MOVE && destinationPath != null) {
                throw new IllegalArgumentException("Only move changes have a destination path");
            }
        }
    }

    /**
     * Bounded parser result.
     *
     * @param changes      normalized file changes
     * @param errorMessage bounded parse error, or {@code null} on success
     */
    public record ParseResult(List<FileChange> changes, String errorMessage) {

        /**
         * Copies changes and validates the result state.
         */
        public ParseResult {
            changes = List.copyOf(changes == null ? List.of() : changes);
        }

        /**
         * Returns whether the patch was parsed successfully.
         *
         * @return success state
         */
        public boolean valid() {
            return errorMessage == null && !changes.isEmpty();
        }
    }

    // endregion
}
