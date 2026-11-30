package org.synesis.workspace.lifecycle.process;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.synesis.workspace.infrastructure.digest.Sha256;

/**
 * Captures the semantic staged state of a Git index separately from incidental index bytes such as stat and
 * untracked-cache metadata.
 *
 * <p>Two captures compare as a non-semantic refresh when only the raw index bytes differ, so recovery can tell a Git
 * stat refresh apart from staged work it must not overwrite. A change of sparse or split index mode is never compared
 * semantically, because the entry listing does not mean the same thing across those modes.
 */
public final class SemanticIndexFingerprint {

    // region Constants

    /**
     * Bounded output retained for complete structured index inspections.
     */
    private static final int INDEX_INSPECTION_MAX_OUTPUT_BYTES = 16 * 1024 * 1024;

    /**
     * Configuration key, as Git reports it, that turns on the sparse index.
     */
    private static final String SPARSE_INDEX_KEY = "index.sparse";

    /**
     * Configuration key, as Git reports it, that turns on the split index.
     */
    private static final String SPLIT_INDEX_KEY = "core.splitindex";

    /**
     * Tree identity reported for an index that cannot be written as a tree because it holds conflicts.
     */
    private static final String UNMERGED_TREE = "UNMERGED";

    /**
     * Failure code for an index listing that does not have the shape {@code ls-files -v --stage} produces.
     */
    private static final String INDEX_CORRUPT = "INDEX_CORRUPT";

    /**
     * Failure code for an index file that cannot be located or is not a regular file.
     */
    private static final String INDEX_UNAVAILABLE = "INDEX_UNAVAILABLE";

    /**
     * Failure code for a Git inspection that failed without output.
     */
    private static final String GIT_COMMAND_FAILED = "GIT_COMMAND_FAILED";

    // region Constructors

    /**
     * Prevents instantiation of this static utility.
     */
    private SemanticIndexFingerprint() {
    }

    // region Public methods

    /**
     * Captures the current index semantics and raw-byte digest.
     *
     * @param repositoryRoot repository worktree
     * @return semantic index fingerprint
     * @throws IOException when the index cannot be inspected
     */
    public static Fingerprint capture(Path repositoryRoot) throws IOException {
        var root = Objects.requireNonNull(repositoryRoot, "repositoryRoot").toAbsolutePath().normalize();
        var raw = rawIndexDigest(root);
        var stages = new LinkedHashMap<String, List<String>>();
        var blobs = new LinkedHashMap<String, String>();
        var modes = new LinkedHashMap<String, String>();
        // A set keeps first-seen order and makes the per-entry check constant time; a list made it quadratic in conflicts
        var unmerged = new LinkedHashSet<String>();
        var intentToAdd = new ArrayList<String>();
        var skip = new ArrayList<String>();
        var assume = new ArrayList<String>();
        for (var entry : parseEntries(root)) {
            stages.computeIfAbsent(entry.path(), ignored -> new ArrayList<>()).add(Integer.toString(entry.stage()));
            blobs.put(entry.path(), entry.blob());
            modes.put(entry.path(), entry.mode());
            if (entry.stage() != 0) {
                unmerged.add(entry.path());
            }

            if (entry.intentToAdd()) {
                intentToAdd.add(entry.path());
            }

            if (entry.tag() == 'S' || entry.tag() == 's') {
                skip.add(entry.path());
            }

            if (entry.tag() == 'h' || entry.tag() == 'H') {
                assume.add(entry.path());
            }
        }

        var tree = indexTreeId(root);
        var modeConfig = indexModeConfig(root);
        var sparse = "true".equalsIgnoreCase(modeConfig.get(SPARSE_INDEX_KEY));
        var split = "true".equalsIgnoreCase(modeConfig.get(SPLIT_INDEX_KEY));
        var extensions = new ArrayList<String>();
        if (sparse) {
            extensions.add("sparse-index");
        }

        if (split) {
            extensions.add("split-index");
        }

        return new Fingerprint(raw, tree, new ArrayList<>(stages.keySet()), blobs, modes, stages, new ArrayList<>(unmerged), intentToAdd, skip, assume, sparse, split, extensions);
    }

    /**
     * Compares two captures without treating raw cache bytes as staged work.
     *
     * @param before transaction-start fingerprint
     * @param after  current fingerprint
     * @return semantic comparison result
     */
    public static Comparison compare(Fingerprint before, Fingerprint after) {
        Objects.requireNonNull(before, "before");
        Objects.requireNonNull(after, "after");
        if (!before.relevantExtensions().equals(after.relevantExtensions()) || before.sparseIndexMode() != after.sparseIndexMode() || before.splitIndexMode() != after.splitIndexMode()) {
            return Comparison.INDEX_EXTENSION_UNSUPPORTED;
        }

        if (before.rawIndexDigest().equals(after.rawIndexDigest())) {
            return Comparison.EXACT;
        }

        return before.semanticEquals(after) ? Comparison.NONSEMANTIC_REFRESH : Comparison.SEMANTIC_STATE_CHANGED;
    }

    /**
     * Returns the tree the current index would commit, or {@code UNMERGED} when it has none.
     *
     * <p>Callers that only need to confirm the staged tree use this instead of a full capture, which costs several
     * further Git processes.</p>
     *
     * @param repositoryRoot repository worktree
     * @return staged tree identity
     * @throws IOException when Git cannot be started
     */
    public static String indexTreeId(Path repositoryRoot) throws IOException {
        var root = Objects.requireNonNull(repositoryRoot, "repositoryRoot").toAbsolutePath().normalize();
        try {
            return requiredOutput(GitProcessRunner.runResult(root, "write-tree"));
        } catch (IOException unmergedIndex) {
            return UNMERGED_TREE;
        }
    }

    // region Index inspection

    /**
     * Reads every index entry with its status tag in one listing, so staged identity and the skip-worktree and
     * assume-unchanged flags come from the same view of the index.
     *
     * @param root repository worktree
     * @return index entries in listing order
     * @throws IOException if the listing fails or does not have the expected shape
     */
    private static List<Entry> parseEntries(Path root) throws IOException {
        var output = runIndexInspection(root, "ls-files", "-v", "--stage", "-z");
        var intentPaths = intentToAddPaths(root);
        var entries = new ArrayList<Entry>();
        for (var item : output.split("\\u0000")) {
            if (item.isBlank()) {
                continue;
            }

            var tab = item.indexOf('\t');
            if (tab < 0) {
                throw new IOException(INDEX_CORRUPT);
            }

            var header = item.substring(0, tab).split(" ");
            if (header.length != 4 || header[0].length() != 1) {
                throw new IOException(INDEX_CORRUPT);
            }

            int stage;
            try {
                stage = Integer.parseInt(header[3]);
            } catch (NumberFormatException invalid) {
                throw new IOException(INDEX_CORRUPT, invalid);
            }

            var path = item.substring(tab + 1);
            entries.add(new Entry(path, header[1], header[2], stage, intentPaths.contains(path), header[0].charAt(0)));
        }

        return List.copyOf(entries);
    }

    /**
     * Lists the paths that differ from the index as added, which is how an intent-to-add entry shows.
     *
     * @param root repository worktree
     * @return the paths, as a set so each entry's lookup is constant time rather than a scan of the whole list
     * @throws IOException if the inspection fails
     */
    private static Set<String> intentToAddPaths(Path root) throws IOException {
        var output = runIndexInspection(root, "diff", "--diff-filter=A", "--name-only", "-z");
        var paths = new HashSet<String>();
        for (var path : output.split("\\u0000")) {
            if (!path.isBlank()) {
                paths.add(path);
            }
        }

        return paths;
    }

    /**
     * Reads the index-format settings in one query. Git reports configuration keys in lower case and exits nonzero
     * when neither is set, which means both modes are off.
     *
     * @param root repository worktree
     * @return setting values by lower-case key
     * @throws IOException if Git cannot be started
     */
    private static Map<String, String> indexModeConfig(Path root) throws IOException {
        var result = GitProcessRunner.runResult(root, "config", "--bool", "--get-regexp", "^(index\\.sparse|core\\.splitindex)$");
        var values = new LinkedHashMap<String, String>();
        if (result.exitCode() != 0) {
            return values;
        }

        for (var line : result.output().split("\\R")) {
            var setting = line.trim().split("\\s+", 2);
            if (setting.length == 2) {
                // A later line for the same key is the value Git itself would apply
                values.put(setting[0], setting[1]);
            }
        }

        return values;
    }

    /**
     * Digests the physical index file.
     *
     * @param root repository worktree
     * @return SHA-256 of the index bytes, or of no bytes for an unborn repository without an index
     * @throws IOException if the index cannot be located or read
     */
    private static String rawIndexDigest(Path root) throws IOException {
        var result = GitProcessRunner.runResult(root, "rev-parse", "--git-path", "index");
        if (result.exitCode() != 0) {
            throw new IOException(INDEX_UNAVAILABLE);
        }

        var index = root.resolve(result.output().trim()).normalize();
        if (!Files.exists(index)) {
            // An unborn repository legitimately has no physical index yet, so its empty index is represented deterministically
            return Sha256.hex(new byte[0]);
        }

        if (!Files.isRegularFile(index)) {
            throw new IOException(INDEX_UNAVAILABLE);
        }

        try {
            return Sha256.hex(Files.readAllBytes(index));
        } catch (Exception failure) {
            throw new IOException("INDEX_DIGEST_UNAVAILABLE", failure);
        }
    }

    /**
     * Runs a structured index inspection under the large output bound.
     *
     * @param root repository worktree
     * @param args Git arguments
     * @return trimmed output
     * @throws IOException if Git fails
     */
    private static String runIndexInspection(Path root, String... args) throws IOException {
        return requiredOutput(GitProcessRunner.runResult(root, INDEX_INSPECTION_MAX_OUTPUT_BYTES, args));
    }

    /**
     * Returns a successful inspection's output, or fails with Git's own output.
     *
     * @param result Git result
     * @return trimmed output
     * @throws IOException if Git exited nonzero
     */
    private static String requiredOutput(GitProcessRunner.Result result) throws IOException {
        if (result.exitCode() != 0) {
            throw new IOException(result.output().isBlank() ? GIT_COMMAND_FAILED : result.output());
        }

        return result.output().trim();
    }

    // region Nested types

    /**
     * Semantic comparison categories used by recovery decisions.
     */
    public enum Comparison {

        /**
         * Raw and semantic identity are unchanged.
         */
        EXACT,

        /**
         * Raw bytes changed but staged semantics are equivalent.
         */
        NONSEMANTIC_REFRESH,

        /**
         * Staged semantics changed and cannot be overwritten safely.
         */
        SEMANTIC_STATE_CHANGED,

        /**
         * Relevant unsupported index mode or extension changed.
         */
        INDEX_EXTENSION_UNSUPPORTED
    }

    /**
     * Immutable captured index fingerprint.
     *
     * @param rawIndexDigest       physical index-file digest
     * @param indexTreeId          staged tree identity
     * @param stagedEntryPaths     staged entry paths
     * @param stagedBlobIds        staged blob IDs by path
     * @param entryModes           entry modes by path
     * @param entryStages          index stages by path
     * @param unmergedEntries      unmerged paths
     * @param intentToAddFlags     intent-to-add paths
     * @param skipWorktreeFlags    skip-worktree paths
     * @param assumeUnchangedFlags assume-unchanged paths
     * @param sparseIndexMode      whether sparse-index mode is active
     * @param splitIndexMode       whether split-index mode is active
     * @param relevantExtensions   relevant index-extension identities
     */
    public record Fingerprint(String rawIndexDigest, String indexTreeId, List<String> stagedEntryPaths, Map<String, String> stagedBlobIds, Map<String, String> entryModes, Map<String, List<String>> entryStages,
                              List<String> unmergedEntries, List<String> intentToAddFlags, List<String> skipWorktreeFlags, List<String> assumeUnchangedFlags, boolean sparseIndexMode, boolean splitIndexMode,
                              List<String> relevantExtensions) {

        /**
         * Copies all collections into immutable values.
         */
        public Fingerprint {
            Objects.requireNonNull(rawIndexDigest, "rawIndexDigest");
            Objects.requireNonNull(indexTreeId, "indexTreeId");
            stagedEntryPaths = List.copyOf(stagedEntryPaths);
            stagedBlobIds = Map.copyOf(stagedBlobIds);
            entryModes = Map.copyOf(entryModes);
            entryStages = entryStages.entrySet().stream().collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, entry -> List.copyOf(entry.getValue())));
            unmergedEntries = List.copyOf(unmergedEntries);
            intentToAddFlags = List.copyOf(intentToAddFlags);
            skipWorktreeFlags = List.copyOf(skipWorktreeFlags);
            assumeUnchangedFlags = List.copyOf(assumeUnchangedFlags);
            relevantExtensions = List.copyOf(relevantExtensions);
        }

        /**
         * Reconstructs a fingerprint from a JSON-safe diagnostic projection.
         *
         * @param map serialized fingerprint
         * @return reconstructed fingerprint
         */
        @SuppressWarnings("unchecked")
        public static Fingerprint fromMap(Map<String, Object> map) {
            Objects.requireNonNull(map, "map");
            return new Fingerprint(String.valueOf(map.get("rawIndexDigest")),
                    String.valueOf(map.get("indexTreeId")),
                    (List<String>) map.get("stagedEntryPaths"),
                    (Map<String, String>) map.get("stagedBlobIds"),
                    (Map<String, String>) map.get("entryModes"),
                    (Map<String, List<String>>) map.get("entryStages"),
                    (List<String>) map.get("unmergedEntries"),
                    (List<String>) map.get("intentToAddFlags"),
                    (List<String>) map.get("skipWorktreeFlags"),
                    (List<String>) map.get("assumeUnchangedFlags"),
                    Boolean.parseBoolean(String.valueOf(map.get("sparseIndexMode"))),
                    Boolean.parseBoolean(String.valueOf(map.get("splitIndexMode"))),
                    (List<String>) map.get("relevantExtensions"));
        }

        /**
         * Returns a JSON-safe diagnostic projection of this fingerprint.
         *
         * @return serialized fingerprint map
         */
        public Map<String, Object> toMap() {
            var values = new LinkedHashMap<String, Object>();
            values.put("rawIndexDigest", rawIndexDigest);
            values.put("indexTreeId", indexTreeId);
            values.put("stagedEntryPaths", stagedEntryPaths);
            values.put("stagedBlobIds", stagedBlobIds);
            values.put("entryModes", entryModes);
            values.put("entryStages", entryStages);
            values.put("unmergedEntries", unmergedEntries);
            values.put("intentToAddFlags", intentToAddFlags);
            values.put("skipWorktreeFlags", skipWorktreeFlags);
            values.put("assumeUnchangedFlags", assumeUnchangedFlags);
            values.put("sparseIndexMode", sparseIndexMode);
            values.put("splitIndexMode", splitIndexMode);
            values.put("relevantExtensions", relevantExtensions);
            return Map.copyOf(values);
        }

        /**
         * Compares everything that is staged work, leaving out the raw digest and the index modes.
         *
         * @param other fingerprint to compare with
         * @return whether the staged semantics are equal
         */
        private boolean semanticEquals(Fingerprint other) {
            return indexTreeId.equals(other.indexTreeId) && stagedEntryPaths.equals(other.stagedEntryPaths) && stagedBlobIds.equals(other.stagedBlobIds) && entryModes.equals(other.entryModes)
                    && entryStages.equals(other.entryStages) && unmergedEntries.equals(other.unmergedEntries) && intentToAddFlags.equals(other.intentToAddFlags) && skipWorktreeFlags.equals(other.skipWorktreeFlags)
                    && assumeUnchangedFlags.equals(other.assumeUnchangedFlags);
        }
    }

    /**
     * Represents one normalized index entry in a semantic fingerprint.
     *
     * @param path        repository-relative path
     * @param mode        octal file mode
     * @param blob        staged object ID
     * @param stage       merge stage, 0 when merged
     * @param intentToAdd whether the entry is an intent-to-add placeholder
     * @param tag         {@code ls-files -v} status tag
     */
    private record Entry(String path, String mode, String blob, int stage, boolean intentToAdd, char tag) {

    }
}
