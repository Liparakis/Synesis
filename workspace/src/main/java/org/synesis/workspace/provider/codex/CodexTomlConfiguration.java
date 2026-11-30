package org.synesis.workspace.provider.codex;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

import org.synesis.workspace.infrastructure.digest.Sha256;
import org.synesis.workspace.infrastructure.filesystem.AtomicFiles;

/**
 * Bounded, lossless editor for the Codex TOML MCP table.
 *
 * <p>The editor is not a TOML parser. It finds the {@code [mcp_servers.synesis]} table by its header and touches only
 * the keys Synesis owns there, leaving every other byte as it was. A file whose shape it cannot read with certainty
 * (unbalanced quotes or brackets, a second Synesis definition, an array table) is reported and never written.
 */
public final class CodexTomlConfiguration {

    // region Constants

    /**
     * The table Synesis owns.
     */
    private static final String TABLE = "mcp_servers.synesis";

    /**
     * The header of {@link #TABLE}.
     */
    private static final String HEADER = "[" + TABLE + "]";

    /**
     * The keys of {@link #TABLE} that Synesis writes or that conflict with what it writes; each may appear once.
     */
    private static final List<String> MANAGED_KEYS = List.of("enabled", "command", "args", "startup_timeout_sec", "version", "url");

    /**
     * The keys compared to decide whether the table is current.
     */
    private static final List<String> COMPARED_KEYS = List.of("command", "args");

    /**
     * A key that turns the server into a remote one, which Synesis never configures.
     */
    private static final String URL_KEY = "url";

    /**
     * A bare or dotted TOML key.
     */
    private static final String KEY_PATTERN = "[A-Za-z0-9_.-]+";

    /**
     * The key that would define every server inline, possibly Synesis among them.
     */
    private static final String SERVERS_KEY = "mcp_servers";

    /**
     * The name Synesis has in an inline server table.
     */
    private static final String SYNESIS = "synesis";

    /**
     * The server command used when the launcher is not installed as a file, on Windows.
     */
    private static final String WINDOWS_COMMAND = "synesis-mcp.exe";

    /**
     * The server command used when the launcher is not installed as a file, elsewhere.
     */
    private static final String UNIX_COMMAND = "synesis-mcp";

    /**
     * The newline used when there is no file to take one from.
     */
    private static final String DEFAULT_NEWLINE = "\r\n";

    /**
     * The suffix of the temporary file a write goes through.
     */
    private static final String TEMPORARY_SUFFIX = ".tmp-";

    // endregion

    // region Constructors

    /**
     * Prevents instantiation of this static utility.
     */
    private CodexTomlConfiguration() {
    }

    // endregion

    // region Public methods

    /**
     * Inspects the configured Codex TOML without writing it.
     *
     * @param path     config path
     * @param launcher stable launcher
     * @return inspection result
     * @throws IOException when the file cannot be read
     */
    public static Inspection inspect(Path path, Path launcher) throws IOException {
        Objects.requireNonNull(path, "path");
        if (!Files.exists(path)) {
            return new Inspection(Outcome.MISSING, "", "", "");
        }

        var bytes = Files.readAllBytes(path);
        var parsed = parse(new String(bytes, StandardCharsets.UTF_8));
        if (parsed.outcome != Outcome.UP_TO_DATE && parsed.outcome != Outcome.MIGRATION_REQUIRED) {
            return new Inspection(parsed.outcome, Sha256.hex(bytes), parsed.unrelated, parsed.synesis);
        }

        var current = canonical(parsed.parentDirect);
        var outcome = canonical(desired(launcher)).equals(current) ? Outcome.UP_TO_DATE : Outcome.MIGRATION_REQUIRED;
        return new Inspection(outcome, Sha256.hex(bytes), parsed.unrelated, Sha256.hex(current));
    }

    /**
     * Ensures the Synesis table exists and is current, preserving all other text.
     *
     * @param path     config path
     * @param launcher stable launcher
     * @return result after the operation
     * @throws IOException when the file cannot be safely updated
     */
    public static Inspection upsert(Path path, Path launcher) throws IOException {
        Objects.requireNonNull(path, "path");
        var before = inspect(path, launcher);
        if (before.outcome() == Outcome.UP_TO_DATE || before.outcome() == Outcome.MALFORMED || before.outcome() == Outcome.DUPLICATE_SYNSESIS_ENTRY || before.outcome() == Outcome.UNSUPPORTED_SCHEMA) {
            return before;
        }

        if (Files.exists(path)) {
            var text = Files.readString(path);
            var newline = text.contains("\r\n") ? "\r\n" : "\n";
            var parsed = parse(text);
            var updated = parsed.parentStart < 0 ? appendTable(text, desired(launcher), newline) : replaceParent(text, parsed, desired(launcher), newline);
            atomicWrite(path, updated);
        } else {
            Files.createDirectories(path.toAbsolutePath().normalize().getParent());
            atomicWrite(path, desired(launcher) + DEFAULT_NEWLINE);
        }

        return inspect(path, launcher);
    }

    /**
     * Removes only the Synesis table, preserving nested and unrelated TOML.
     *
     * @param path config path
     * @return true when bytes changed
     * @throws IOException when the file cannot be safely updated
     */
    @SuppressWarnings({"MethodCanBeVoid", "UnusedReturnValue"}) // Keep the public change result for external callers.
    public static boolean remove(Path path) throws IOException {
        if (!Files.exists(path)) {
            return false;
        }

        var text = Files.readString(path);
        var parsed = parse(text);
        if (parsed.outcome != Outcome.UP_TO_DATE && parsed.outcome != Outcome.MIGRATION_REQUIRED || parsed.parentStart < 0) {
            return false;
        }

        atomicWrite(path, text.substring(0, parsed.parentStart) + text.substring(parsed.parentEnd));
        return true;
    }

    // endregion

    // region Editing

    /**
     * Appends the Synesis table to a file that has none.
     *
     * @param text  the file text
     * @param table the table, with LF newlines
     * @param nl    the file's newline
     * @return the new text
     */
    private static String appendTable(String text, String table, String nl) {
        var prefix = text.isEmpty() || text.endsWith("\n") ? text : text + nl;
        return prefix + table.replace("\n", nl) + nl;
    }

    /**
     * Rewrites the Synesis table: its managed keys are replaced and every other line in it is kept.
     *
     * @param text  the file text
     * @param p     where the table is
     * @param table the desired table, with LF newlines
     * @param nl    the file's newline
     * @return the new text
     */
    private static String replaceParent(String text, Parsed p, String table, String nl) {
        var block = text.substring(p.parentStart, p.parentEnd);
        var headerEnd = block.indexOf('\n');
        var rest = block.substring(headerEnd < 0 ? block.length() : headerEnd);
        var kept = new StringBuilder();
        for (var line : rest.split("\\r?\\n", -1)) {
            var key = assignmentKey(line);
            if (key == null || !MANAGED_KEYS.contains(key)) {
                kept.append(line).append(nl);
            }
        }

        var direct = table.substring(table.indexOf('\n') + 1);
        return text.substring(0, p.parentStart) + HEADER + nl + direct + nl + kept + text.substring(p.parentEnd);
    }

    /**
     * Builds the table Synesis wants.
     *
     * @param launcher the installed launcher, or {@code null}
     * @return the table, with LF newlines
     */
    private static String desired(Path launcher) {
        var windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        var command = launcher != null && Files.isRegularFile(launcher) ? launcher.toAbsolutePath().normalize().toString() : windows ? WINDOWS_COMMAND : UNIX_COMMAND;
        return HEADER + "\n" + "command = '" + escapeLiteral(command) + "'\n" + "args = [\"mcp\", \"--provider\", \"codex\"]";
    }

    /**
     * Escapes a value for a TOML literal string.
     *
     * @param value the value
     * @return the escaped value
     */
    private static String escapeLiteral(String value) {
        return value.replace("'", "''");
    }

    /**
     * Writes a file through a sibling temporary file, so a reader never sees it half written.
     *
     * @param path the file
     * @param text its new text
     * @throws IOException when the file cannot be written
     */
    private static void atomicWrite(Path path, String text) throws IOException {
        var tmp = path.resolveSibling(path.getFileName() + TEMPORARY_SUFFIX + UUID.randomUUID());
        try {
            Files.writeString(tmp, text, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            AtomicFiles.replaceFromTemporary(tmp, path);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    // endregion

    // region Reading

    /**
     * Finds the sections of a file, checks that its quotes and brackets balance, and locates the Synesis table.
     *
     * @param text the file text
     * @return where the table is and what it holds, or why the file cannot be edited
     */
    private static Parsed parse(String text) {
        var sections = new ArrayList<Section>();
        var lines = text.split("\\r?\\n", -1);
        var offset = 0;
        var malformed = false;
        boolean single = false, dbl = false, esc = false;
        var square = 0;
        for (var line : lines) {
            var trimmed = stripComment(line).trim();
            var headerPosition = !single && !dbl && square == 0 && trimmed.startsWith("[");
            if (headerPosition) {
                var arrayTable = trimmed.startsWith("[[");
                var closing = arrayTable ? "]]" : "]";
                var openingLength = arrayTable ? 2 : 1;
                if (!trimmed.endsWith(closing) || trimmed.length() <= openingLength + closing.length()) {
                    malformed = true;
                } else {
                    var name = trimmed.substring(openingLength, trimmed.length() - closing.length()).trim();
                    sections.add(new Section(name, offset, arrayTable));
                }
            }

            for (var i = 0; i < line.length(); i++) {
                var c = line.charAt(i);
                if (c == '#' && !single && !dbl) {
                    break;
                }

                if (c == '"' && !single && !esc) {
                    dbl = !dbl;
                } else if (c == '\'' && !dbl) {
                    single = !single;
                } else if (!single && !dbl) {
                    square += c == '[' ? 1 : c == ']' ? -1 : 0;
                    malformed |= square < 0;
                }

                esc = dbl && c == '\\' && !esc;
            }

            // Each line's own terminator is skipped, so a file mixing CRLF and LF keeps exact offsets
            var end = offset + line.length();
            offset = end + (text.startsWith("\r\n", end) ? 2 : text.startsWith("\n", end) ? 1 : 0);
        }

        if (malformed || single || dbl || square != 0) {
            return Parsed.refused(Outcome.MALFORMED);
        }

        var synesisSections = sections.stream().filter(section -> section.name.equals(TABLE)).toList();
        if (synesisSections.stream().anyMatch(Section::arrayTable)) {
            return Parsed.refused(Outcome.UNSUPPORTED_SCHEMA);
        }

        if (synesisSections.size() > 1 || definesSynesisElsewhere(lines)) {
            return Parsed.refused(Outcome.DUPLICATE_SYNSESIS_ENTRY);
        }

        int start = -1, end = text.length();
        for (var s : sections) {
            if (s.name.equals(TABLE)) {
                start = s.offset;
            } else if (start >= 0 && s.offset > start) {
                end = s.offset;
                break;
            }
        }

        if (start < 0) {
            return new Parsed(Outcome.MIGRATION_REQUIRED, start, end, "", Sha256.hex(text), "");
        }

        var direct = directKeys(text.substring(start, end));
        if (direct == null) {
            return Parsed.refused(Outcome.DUPLICATE_SYNSESIS_ENTRY);
        }

        return new Parsed(Outcome.MIGRATION_REQUIRED, start, end, direct, Sha256.hex(text.substring(0, start) + text.substring(end)), direct);
    }

    /**
     * Tells whether Synesis is defined by a dotted key or an inline server table instead of its own table.
     *
     * @param lines the file's lines
     * @return {@code true} when it is
     */
    private static boolean definesSynesisElsewhere(String[] lines) {
        for (var line : lines) {
            var key = assignmentKey(line);
            if (key != null && (key.equals(TABLE) || key.startsWith(TABLE + "."))) {
                return true;
            }

            if (SERVERS_KEY.equals(key) && stripComment(line).substring(line.indexOf('=') + 1).contains(SYNESIS)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Collects the header and direct lines of the Synesis table, up to its first nested table.
     *
     * @param block the table's text
     * @return the header and direct lines, or {@code null} when a managed key repeats or the table names a URL
     */
    private static String directKeys(String block) {
        var blockLines = block.split("\\r?\\n", -1);
        var nested = blockLines.length;
        for (var i = 1; i < blockLines.length; i++) {
            if (stripComment(blockLines[i]).trim().startsWith("[")) {
                nested = i;
                break;
            }
        }

        var direct = new StringBuilder(HEADER);
        var counts = new int[MANAGED_KEYS.size()];
        for (var i = 1; i < nested; i++) {
            var key = assignmentKey(blockLines[i]);
            if (key != null) {
                var index = MANAGED_KEYS.indexOf(key);
                if (index >= 0 && ++counts[index] > 1 || key.equals(URL_KEY)) {
                    return null;
                }
            }

            direct.append('\n').append(blockLines[i]);
        }

        return direct.toString();
    }

    /**
     * Reads the key a line assigns.
     *
     * @param line one line
     * @return the key, or {@code null} when the line assigns none
     */
    private static String assignmentKey(String line) {
        var clean = stripComment(line).trim();
        var eq = clean.indexOf('=');
        if (eq <= 0) {
            return null;
        }

        var key = clean.substring(0, eq).trim();
        return key.matches(KEY_PATTERN) ? key : null;
    }

    /**
     * Reduces a table to the compared keys and their values, so formatting does not count as a difference.
     *
     * @param block the table's text
     * @return one {@code key=value} line per compared key
     */
    private static String canonical(String block) {
        var out = new StringBuilder();
        for (var line : block.split("\\r?\\n")) {
            var key = assignmentKey(line);
            if (key != null && COMPARED_KEYS.contains(key)) {
                var clean = stripComment(line);
                out.append(key).append('=').append(clean.substring(clean.indexOf('=') + 1).trim()).append('\n');
            }
        }

        return out.toString();
    }

    /**
     * Cuts a comment off a line, leaving a {@code #} inside a string alone.
     *
     * @param line one line
     * @return the line without its comment
     */
    private static String stripComment(String line) {
        boolean single = false, dbl = false, esc = false;
        for (var i = 0; i < line.length(); i++) {
            var c = line.charAt(i);
            if (c == '"' && !single && !esc) {
                dbl = !dbl;
            }

            if (c == '\'' && !dbl) {
                single = !single;
            }

            if (c == '#' && !single && !dbl) {
                return line.substring(0, i);
            }

            esc = dbl && c == '\\' && !esc;
        }

        return line;
    }

    // endregion

    // region Types

    /**
     * Configuration inspection outcome.
     */
    public enum Outcome {

        /**
         * File is absent.
         */
        MISSING,

        /**
         * Managed values already match.
         */
        UP_TO_DATE,

        /**
         * Managed values differ.
         */
        MIGRATION_REQUIRED,

        /**
         * TOML is malformed.
         */
        MALFORMED,

        /**
         * Synesis is defined more than once.
         */
        DUPLICATE_SYNSESIS_ENTRY,

        /**
         * TOML shape is not safely supported.
         */
        UNSUPPORTED_SCHEMA
    }

    /**
     * Read-only inspection result.
     *
     * @param outcome              inspection outcome
     * @param sourceHash           exact source hash
     * @param unrelatedFingerprint unrelated text fingerprint
     * @param synesisFingerprint   managed table fingerprint
     */
    public record Inspection(Outcome outcome, String sourceHash, String unrelatedFingerprint, String synesisFingerprint) {

        /**
         * Validates an inspection.
         *
         * @throws NullPointerException when a component is missing
         */
        public Inspection {
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(sourceHash, "sourceHash");
            Objects.requireNonNull(unrelatedFingerprint, "unrelatedFingerprint");
            Objects.requireNonNull(synesisFingerprint, "synesisFingerprint");
        }
    }

    /**
     * Represents one parsed TOML section and its source offset.
     *
     * @param name       the table name
     * @param offset     where its header line starts
     * @param arrayTable whether it is an array table
     */
    private record Section(String name, int offset, boolean arrayTable) {

    }

    /**
     * Holds the bounded parse result used for lossless Codex TOML merging.
     *
     * @param outcome      what was found
     * @param parentStart  where the Synesis table starts, or {@code -1} when there is none
     * @param parentEnd    where it ends
     * @param parentDirect its header and direct lines
     * @param unrelated    the fingerprint of everything else
     * @param synesis      what is reported as the table's fingerprint before comparison
     */
    private record Parsed(Outcome outcome, int parentStart, int parentEnd, String parentDirect, String unrelated, String synesis) {

        /**
         * Builds the result for a file that must not be edited.
         *
         * @param outcome why
         * @return the result
         */
        private static Parsed refused(Outcome outcome) {
            return new Parsed(outcome, -1, -1, "", "", "");
        }
    }

    // endregion
}
