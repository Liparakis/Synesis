package org.synesis.workspace.lifecycle;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.synesis.workspace.lifecycle.process.GitProcessRunner;

/**
 * Validates a complete Git tree against the declared Windows/Linux portability policy.
 *
 * <p>All identities come from Git tree entries and UTF-8 bytes. The host filesystem is never enumerated, so the same
 * tree produces the same result on Windows and Linux. A tree listing larger than {@link #TREE_LISTING_MAX_BYTES} is
 * reported as {@link FindingCode#TREE_UNAVAILABLE}, because validating part of a tree would pass collisions in the
 * part never read.</p>
 */
public final class RepositoryPortabilityService {

    // region Constants

    /**
     * Largest tree listing read, about half a million entries; a larger one cannot be validated completely.
     */
    private static final int TREE_LISTING_MAX_BYTES = 64 * 1024 * 1024;

    /**
     * Path placeholder for a tree entry without the tab that separates header and path.
     */
    private static final String MALFORMED_ENTRY = "<malformed-tree-entry>";

    /**
     * Windows device names, matched against a segment's stem in upper case.
     */
    private static final Pattern RESERVED_STEM = Pattern.compile("CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]");

    /**
     * Trailing dots and spaces, which Windows drops from a name.
     */
    private static final Pattern TRAILING_DOTS_AND_SPACES = Pattern.compile("[ .]+$");

    /**
     * Git tree mode of a symbolic link.
     */
    private static final int SYMLINK_MODE = 0xA000;

    /**
     * Git tree mode of a submodule.
     */
    private static final int SUBMODULE_MODE = 0xE000;

    // region Constructors

    /**
     * Creates a repository portability validator.
     */
    public RepositoryPortabilityService() {
    }

    // region Public methods

    /**
     * Validates the complete current control tree.
     *
     * @param repositoryRoot repository worktree
     * @return portability report
     * @throws IOException when Git inspection cannot be performed
     */
    public Report preflight(Path repositoryRoot) throws IOException {
        Objects.requireNonNull(repositoryRoot, "repositoryRoot");
        var head = new String(GitProcessRunner.runBytes(repositoryRoot, "rev-parse", "--verify", "HEAD"), StandardCharsets.UTF_8).trim();
        return validateTree(repositoryRoot, head);
    }

    /**
     * Validates the complete resulting tree reached by a Git object.
     *
     * @param repositoryRoot repository worktree
     * @param treeish        commit or tree object
     * @return portability report
     * @throws IOException when Git inspection cannot be performed
     */
    public Report validateTree(Path repositoryRoot, String treeish) throws IOException {
        Objects.requireNonNull(repositoryRoot, "repositoryRoot");
        Objects.requireNonNull(treeish, "treeish");
        var raw = GitProcessRunner.runBytes(repositoryRoot, TREE_LISTING_MAX_BYTES, "ls-tree", "-r", "-z", "--full-tree", treeish);
        // The listing was read through the 64 KiB default bound, so any real repository was validated in part and its
        // last path was cut, which could pass a collision or invent a trailing-dot finding
        if (raw.length >= TREE_LISTING_MAX_BYTES) {
            return new Report(treeish, List.of(), List.of(new Finding(FindingCode.TREE_UNAVAILABLE, List.of(treeish))));
        }

        var entries = new ArrayList<TreeEntry>();
        var readFindings = new ArrayList<Finding>();
        for (var item : splitNul(raw)) {
            if (item.length != 0) {
                readEntry(item, entries, readFindings);
            }
        }

        var validated = validateEntries(treeish, entries);
        if (readFindings.isEmpty()) {
            return validated;
        }

        var combined = new ArrayList<>(validated.findings());
        combined.addAll(readFindings);
        return new Report(treeish, entries, sortFindings(combined));
    }

    // region Package methods

    /**
     * Validates a deterministic complete-tree vector without invoking Git.
     *
     * @param treeish candidate tree identity
     * @param entries complete Git tree entries
     * @return portability report
     */
    Report validateEntries(String treeish, List<TreeEntry> entries) {
        Objects.requireNonNull(treeish, "treeish");
        var immutable = List.copyOf(Objects.requireNonNull(entries, "entries"));
        var findings = new ArrayList<Finding>();
        var exact = new LinkedHashMap<String, List<String>>();
        var caseFolded = new LinkedHashMap<String, List<String>>();
        var unicode = new LinkedHashMap<String, List<String>>();
        var trailing = new LinkedHashMap<String, List<String>>();
        var symlinks = new HashSet<String>();
        for (var entry : immutable) {
            var path = entry.path();
            exact.computeIfAbsent(path, ignored -> new ArrayList<>()).add(path);
            var syntax = syntaxKey(path);
            if (syntax != null) {
                findings.add(new Finding(syntax.equals("separator") ? FindingCode.PATH_SEPARATOR_AMBIGUITY : FindingCode.PATH_SYNTAX_INVALID, List.of(path)));
            }

            if (Arrays.stream(path.split("/", -1)).anyMatch(RepositoryPortabilityService::isReserved)) {
                findings.add(new Finding(FindingCode.WINDOWS_RESERVED_NAME, List.of(path)));
            }

            caseFolded.computeIfAbsent(path.toLowerCase(Locale.ROOT), ignored -> new ArrayList<>()).add(path);
            unicode.computeIfAbsent(Normalizer.normalize(path, Normalizer.Form.NFC), ignored -> new ArrayList<>()).add(path);
            trailing.computeIfAbsent(windowsAlias(path), ignored -> new ArrayList<>()).add(path);
            if (entry.submodule()) {
                findings.add(new Finding(FindingCode.UNSUPPORTED_SUBMODULE, List.of(path)));
            }

            if (entry.symbolicLink()) {
                symlinks.add(path);
            }
        }

        addCollisions(findings, exact, FindingCode.DUPLICATE_PATH);
        addCollisions(findings, caseFolded, FindingCode.CASE_COLLISION);
        addCollisions(findings, unicode, FindingCode.UNICODE_NORMALIZATION_COLLISION);
        addCollisions(findings, trailing, FindingCode.TRAILING_ALIAS_COLLISION);
        for (var entry : immutable) {
            if (hasSymlinkAncestor(entry.path(), symlinks)) {
                findings.add(new Finding(FindingCode.SYMLINK_TRAVERSAL, List.of(entry.path())));
            }
        }

        return new Report(treeish, immutable, sortFindings(findings));
    }

    // region Tree reading

    /**
     * Reads one {@code ls-tree -z} entry, {@code <mode> <type> <object>\t<path>}, into an entry or a read finding.
     *
     * @param item         the entry's bytes
     * @param entries      entries read so far
     * @param readFindings findings for entries that cannot be read
     */
    private static void readEntry(byte[] item, List<TreeEntry> entries, List<Finding> readFindings) {
        var tab = indexOfTab(item);
        if (tab < 0) {
            readFindings.add(new Finding(FindingCode.PATH_SYNTAX_INVALID, List.of(MALFORMED_ENTRY)));
            return;
        }

        var header = new String(item, 0, tab, StandardCharsets.US_ASCII);
        String path;
        try {
            path = decodeUtf8(item, tab + 1, item.length - tab - 1);
        } catch (CharacterCodingException invalid) {
            path = "<invalid-utf8:" + HexFormat.of().formatHex(item, tab + 1, item.length) + ">";
            readFindings.add(new Finding(FindingCode.INVALID_UTF8, List.of(path)));
        }

        var fields = header.split(" ");
        if (fields.length != 3) {
            readFindings.add(new Finding(FindingCode.PATH_SYNTAX_INVALID, List.of(path)));
            return;
        }

        try {
            entries.add(new TreeEntry(path, Integer.parseInt(fields[0], 8), fields[1], fields[2]));
        } catch (NumberFormatException invalid) {
            readFindings.add(new Finding(FindingCode.PATH_SYNTAX_INVALID, List.of(path)));
        }
    }

    /**
     * Splits NUL-terminated output into its items.
     *
     * @param bytes raw output
     * @return the items, a final unterminated one included
     */
    private static byte[][] splitNul(byte[] bytes) {
        var parts = new ArrayList<byte[]>();
        var start = 0;
        for (var i = 0; i < bytes.length; i++) {
            if (bytes[i] == 0) {
                parts.add(Arrays.copyOfRange(bytes, start, i));
                start = i + 1;
            }
        }

        if (start < bytes.length) {
            parts.add(Arrays.copyOfRange(bytes, start, bytes.length));
        }

        return parts.toArray(byte[][]::new);
    }

    /**
     * Finds the first tab byte.
     *
     * @param bytes entry bytes
     * @return its index, or -1
     */
    private static int indexOfTab(byte[] bytes) {
        for (var i = 0; i < bytes.length; i++) {
            if (bytes[i] == '\t') {
                return i;
            }
        }

        return -1;
    }

    /**
     * Decodes strict UTF-8, refusing malformed input instead of replacing it.
     *
     * @param bytes  source bytes
     * @param offset start
     * @param length length
     * @return decoded text
     * @throws CharacterCodingException for bytes that are not UTF-8
     */
    private static String decodeUtf8(byte[] bytes, int offset, int length) throws CharacterCodingException {
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes, offset, length)).toString();
    }

    // region Policy

    /**
     * Classifies a path's syntax.
     *
     * @param path tree path
     * @return {@code separator} for a backslash, {@code syntax} for another invalid form, or {@code null} when valid
     */
    private static String syntaxKey(String path) {
        if (path.isBlank() || path.startsWith("/") || path.contains("\\") || path.contains("//")) {
            return path.contains("\\") ? "separator" : "syntax";
        }

        for (var segment : path.split("/", -1)) {
            if (segment.isBlank() || segment.equals(".") || segment.equals("..") || segment.endsWith(".") || segment.endsWith(" ")) {
                return "syntax";
            }
        }

        return null;
    }

    /**
     * Tells whether a segment names a Windows device, with or without an extension.
     *
     * @param segment path segment
     * @return whether it is reserved
     */
    private static boolean isReserved(String segment) {
        var dot = segment.indexOf('.');
        var stem = dot >= 0 ? segment.substring(0, dot) : segment;
        return RESERVED_STEM.matcher(stem.toUpperCase(Locale.ROOT)).matches();
    }

    /**
     * Returns the name Windows would give a path: trailing dots and spaces dropped from each segment, case folded.
     *
     * @param path tree path
     * @return Windows alias
     */
    private static String windowsAlias(String path) {
        var segments = path.split("/", -1);
        for (var i = 0; i < segments.length; i++) {
            segments[i] = TRAILING_DOTS_AND_SPACES.matcher(segments[i]).replaceFirst("");
        }

        return String.join("/", segments).toLowerCase(Locale.ROOT);
    }

    /**
     * Tells whether a proper ancestor of the path is a symbolic link. Each ancestor is looked up in a set, where every
     * path used to be compared with every link.
     *
     * @param path     tree path
     * @param symlinks paths of the symbolic links in the tree
     * @return whether the path lies under a link
     */
    private static boolean hasSymlinkAncestor(String path, Set<String> symlinks) {
        for (var slash = path.indexOf('/'); slash >= 0; slash = path.indexOf('/', slash + 1)) {
            if (symlinks.contains(path.substring(0, slash))) {
                return true;
            }
        }

        return false;
    }

    /**
     * Adds one finding for each group of more than one path.
     *
     * @param findings findings to add to
     * @param values   paths grouped by a collision key
     * @param code     finding code for a collision
     */
    private static void addCollisions(List<Finding> findings, Map<String, List<String>> values, FindingCode code) {
        for (var paths : values.values()) {
            if (paths.size() > 1) {
                findings.add(new Finding(code, paths.stream().sorted().toList()));
            }
        }
    }

    /**
     * Orders findings by code and paths, so the report is the same whatever the input order.
     *
     * @param findings findings
     * @return sorted findings
     */
    private static List<Finding> sortFindings(List<Finding> findings) {
        return findings.stream().sorted(Comparator.comparing((Finding finding) -> finding.code().name()).thenComparing(finding -> String.join("\u0000", finding.paths()))).toList();
    }

    // region Nested types

    /**
     * Stable portability finding categories.
     */
    public enum FindingCode {

        /**
         * Git could not provide the requested tree.
         */
        TREE_UNAVAILABLE,

        /**
         * A tree path is not valid UTF-8.
         */
        INVALID_UTF8,

        /**
         * A path uses a backslash or ambiguous separator.
         */
        PATH_SEPARATOR_AMBIGUITY,

        /**
         * A path contains an invalid dot segment or leading separator.
         */
        PATH_SYNTAX_INVALID,

        /**
         * Two entries differ only by case folding.
         */
        CASE_COLLISION,

        /**
         * Two entries differ only by Unicode normalization.
         */
        UNICODE_NORMALIZATION_COLLISION,

        /**
         * Two entries alias after Windows trailing-dot/space handling.
         */
        TRAILING_ALIAS_COLLISION,

        /**
         * A path contains a Windows reserved device name.
         */
        WINDOWS_RESERVED_NAME,

        /**
         * A symlink is used as a directory ancestor.
         */
        SYMLINK_TRAVERSAL,

        /**
         * A submodule entry is outside the supported snapshot model.
         */
        UNSUPPORTED_SUBMODULE,

        /**
         * Two entries have the same canonical Git path.
         */
        DUPLICATE_PATH
    }

    /**
     * One complete-tree Git entry used for deterministic validation.
     *
     * @param path     canonical decoded Git path
     * @param mode     Git tree mode
     * @param type     Git tree entry type
     * @param objectId Git object identity
     */
    public record TreeEntry(String path, int mode, String type, String objectId) {

        /**
         * Validates one decoded entry.
         */
        public TreeEntry {
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(objectId, "objectId");
        }

        /**
         * Returns whether this entry is a Git symbolic link.
         *
         * @return true for a symbolic-link tree mode or type
         */
        public boolean symbolicLink() {
            return mode == SYMLINK_MODE || "symlink".equals(type);
        }

        /**
         * Returns whether this entry is a Git submodule.
         *
         * @return true for a submodule tree mode or type
         */
        public boolean submodule() {
            return mode == SUBMODULE_MODE || "commit".equals(type);
        }
    }

    /**
     * One deterministic portability finding.
     *
     * @param code  finding category
     * @param paths affected complete-tree paths
     */
    public record Finding(FindingCode code, List<String> paths) {

        /**
         * Copies finding paths, dropping duplicates.
         */
        public Finding {
            Objects.requireNonNull(code, "code");
            paths = List.copyOf(new LinkedHashSet<>(Objects.requireNonNull(paths, "paths")));
        }
    }

    /**
     * Complete-tree portability report.
     *
     * @param treeish  validated Git tree identity
     * @param entries  complete Git tree entries
     * @param findings deterministic policy findings
     */
    public record Report(String treeish, List<TreeEntry> entries, List<Finding> findings) {

        /**
         * Copies entries and findings into deterministic immutable lists.
         */
        public Report {
            Objects.requireNonNull(treeish, "treeish");
            entries = List.copyOf(Objects.requireNonNull(entries, "entries"));
            findings = List.copyOf(Objects.requireNonNull(findings, "findings"));
        }

        /**
         * Returns whether the complete tree satisfies the policy.
         *
         * @return true when no portability finding exists
         */
        public boolean portable() {
            return findings.isEmpty();
        }
    }
}
