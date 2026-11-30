package org.synesis.workspace.lifecycle;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.synesis.workspace.infrastructure.digest.Sha256;
import org.synesis.workspace.lifecycle.process.GitProcessRunner;

/**
 * Classifies control-checkout content for a managed-baseline transaction.
 *
 * <p>The classifier asks Git about tracked and ignored state instead of recursively walking ignored build output.
 * Ignored environmental output is therefore harmless, while managed paths remain protected unless the active
 * transaction has journaled ownership of their creation: a managed file counts as the transaction's own only while it
 * is a regular file, not a link, whose content still has the digest the journal expects.</p>
 */
public final class ManagedPathPolicy {

    // region Constants

    /**
     * The managed contract paths, relative to the repository root.
     */
    private static final List<String> DEFAULT_MANAGED_PATHS = List.of(".synesis/project.json");

    /**
     * Separator between paths in {@code -z} output.
     */
    private static final String NUL_SEPARATOR = "\\u0000";

    /**
     * Separator between paths in line output.
     */
    private static final String LINE_SEPARATOR = "\\R";

    // region Constructors

    /**
     * Creates a policy using the canonical managed contract paths.
     */
    ManagedPathPolicy() {
    }

    // region Public methods

    /**
     * Inspects one repository before or during a baseline transaction.
     *
     * @param repositoryRoot repository worktree
     * @return classification report
     * @throws IOException when Git state cannot be inspected
     */
    public Report inspect(Path repositoryRoot) throws IOException {
        return inspect(repositoryRoot, Optional.empty());
    }

    /**
     * Inspects one repository with optional transaction-owned managed files.
     *
     * @param repositoryRoot repository worktree
     * @param ownership      active transaction ownership, if any
     * @return classification report
     * @throws IOException when Git state cannot be inspected
     */
    @SuppressWarnings("OptionalUsedAsFieldOrParameterType")
    public Report inspect(Path repositoryRoot, Optional<TransactionOwnership> ownership) throws IOException {
        var root = normalize(repositoryRoot);
        var findings = new ArrayList<Finding>();
        for (var line : status(root).split(LINE_SEPARATOR)) {
            if (line.isBlank()) {
                continue;
            }

            var path = statusPath(line);
            if (ownership.isPresent() && ownership.get().owns(root, path)) {
                findings.add(new Finding(path, Classification.TRANSACTION_OWNED_IGNORED_MANAGED_PATH, false));
                continue;
            }

            if (line.startsWith("? ")) {
                findings.add(new Finding(path, Classification.UNTRACKED_NON_IGNORED, true));
            } else if (line.startsWith("u ") || line.startsWith("1 ") || line.startsWith("2 ") || line.startsWith("0 ")) {
                findings.add(new Finding(path, Classification.TRACKED_CHANGE, true));
            }
        }

        for (var managed : hiddenManagedPaths(root)) {
            var allowed = ownership.isPresent() && ownership.get().owns(root, managed);
            findings.add(new Finding(managed, allowed ? Classification.TRANSACTION_OWNED_IGNORED_MANAGED_PATH : Classification.IGNORED_MANAGED_PATH_COLLISION, !allowed));
        }

        return new Report(findings);
    }

    /**
     * Classifies one managed path at transaction start.
     *
     * @param repositoryRoot repository worktree
     * @param path           repository-relative managed path
     * @return start-state classification
     * @throws IOException when Git state cannot be inspected
     */
    public StartState classify(Path repositoryRoot, String path) throws IOException {
        var root = normalize(repositoryRoot);
        var target = root.resolve(path).normalize();
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return isTracked(root, path) ? StartState.TRACKED : StartState.ABSENT;
        }

        if (isTracked(root, path)) {
            return StartState.TRACKED;
        }

        return isIgnored(root, path) ? StartState.IGNORED : StartState.UNTRACKED;
    }

    // region Package methods

    /**
     * Returns the canonical paths this policy protects from hidden collisions.
     *
     * @return immutable managed paths
     */
    List<String> managedPaths() {
        return DEFAULT_MANAGED_PATHS;
    }

    // region Git inspection

    /**
     * Reads the full porcelain v2 status, untracked files included.
     *
     * @param root repository root
     * @return status output
     * @throws IOException if Git fails
     */
    private static String status(Path root) throws IOException {
        var result = GitProcessRunner.runResult(root, "status", "--porcelain=v2", "--untracked-files=all");
        if (result.exitCode() != 0) {
            throw new IOException("git inspection failed: " + result.output());
        }

        return result.output();
    }

    /**
     * Extracts the path from one porcelain v2 status line. An ordinary entry has 9 fields, a rename or copy 10 (its last
     * field is {@code path<TAB>origPath}), and an unmerged entry 11.
     *
     * @param line status line
     * @return the current path the line reports
     */
    private static String statusPath(String line) {
        if (line.startsWith("? ") || line.startsWith("! ")) {
            return line.substring(2).trim();
        }

        // A rename or copy line used to be split as an ordinary one, which left its score in front of the path
        var fields = line.startsWith("u ") ? 11 : line.startsWith("2 ") ? 10 : 9;
        var tokens = line.split(" ", fields);
        if (tokens.length == fields) {
            var path = tokens[fields - 1];
            var separator = path.indexOf('\t');
            return separator >= 0 ? path.substring(0, separator) : path;
        }

        var tab = line.indexOf('\t');
        return tab >= 0 && tab + 1 < line.length() ? line.substring(tab + 1) : line;
    }

    /**
     * Tells whether Git tracks a path.
     *
     * @param root repository root
     * @param path repository-relative path
     * @return whether the index holds it
     * @throws IOException if Git cannot be started
     */
    private static boolean isTracked(Path root, String path) throws IOException {
        return GitProcessRunner.runResult(root, "ls-files", "--error-unmatch", "--", path).exitCode() == 0;
    }

    /**
     * Tells whether an ignore rule matches a path, regardless of whether it is tracked.
     *
     * @param root repository root
     * @param path repository-relative path
     * @return whether it is ignored
     * @throws IOException if Git cannot be started
     */
    private static boolean isIgnored(Path root, String path) throws IOException {
        return GitProcessRunner.runResult(root, "check-ignore", "--no-index", "--quiet", "--", path).exitCode() == 0;
    }

    /**
     * Returns the managed paths that exist while being both untracked and ignored, which is the one state plain status
     * output cannot reveal.
     *
     * <p>Git is asked once per question for all candidates rather than once per path: every transaction phase repeats
     * this inspection, and each Git process is costly to start.</p>
     *
     * @param root repository root
     * @return hidden managed paths
     * @throws IOException if Git fails
     */
    private static List<String> hiddenManagedPaths(Path root) throws IOException {
        var candidates = new ArrayList<String>();
        for (var managed : DEFAULT_MANAGED_PATHS) {
            if (Files.exists(root.resolve(managed))) {
                candidates.add(managed);
            }
        }

        if (candidates.isEmpty()) {
            return List.of();
        }

        candidates.removeAll(reportedPaths(root, NUL_SEPARATOR, "ls-files", "-z", candidates));
        if (candidates.isEmpty()) {
            return List.of();
        }

        candidates.retainAll(reportedPaths(root, LINE_SEPARATOR, "check-ignore", "--no-index", candidates));
        return candidates;
    }

    /**
     * Runs one Git listing over the candidate paths and returns the paths it reports.
     *
     * @param root      repository root
     * @param separator regular expression between reported paths
     * @param command   Git command
     * @param option    the command's one option
     * @param paths     candidate paths
     * @return reported paths, empty when the command matched nothing
     * @throws IOException if Git fails
     */
    private static List<String> reportedPaths(Path root, String separator, String command, String option, List<String> paths) throws IOException {
        var arguments = new ArrayList<>(List.of(command, option, "--"));
        arguments.addAll(paths);
        var result = GitProcessRunner.runResult(root, arguments.toArray(String[]::new));
        // check-ignore exits 1 when nothing matches; both commands report real failure above that
        if (result.exitCode() > 1) {
            throw new IOException("git inspection failed: " + result.output());
        }

        return result.exitCode() == 0 ? List.of(result.output().split(separator)) : List.of();
    }

    /**
     * Normalizes the repository root.
     *
     * @param root repository root
     * @return absolute normalized root
     */
    private static Path normalize(Path root) {
        return Objects.requireNonNull(root, "repositoryRoot").toAbsolutePath().normalize();
    }

    /**
     * Records every path as absent at start, for ownership built from absent paths only.
     *
     * @param paths absent paths
     * @return start state by path
     */
    private static Map<String, String> absentStates(List<String> paths) {
        var states = new LinkedHashMap<String, String>();
        paths.forEach(path -> states.put(path, StartState.ABSENT.name()));
        return states;
    }

    // region Nested types

    /**
     * Classification result for one inspected path.
     */
    public enum Classification {

        /**
         * Tracked content has staged or unstaged changes.
         */
        TRACKED_CHANGE,

        /**
         * Untracked and not ignored content must block preparation.
         */
        UNTRACKED_NON_IGNORED,

        /**
         * Existing ignored content collides with managed state.
         */
        IGNORED_MANAGED_PATH_COLLISION,

        /**
         * The active journal owns this ignored managed path.
         */
        TRANSACTION_OWNED_IGNORED_MANAGED_PATH
    }

    /**
     * State recorded for one managed path before a transaction writes it.
     */
    public enum StartState {

        /**
         * The path was absent from the worktree and index.
         */
        ABSENT,

        /**
         * The path was already tracked and clean.
         */
        TRACKED,

        /**
         * The path existed but was not tracked or ignored.
         */
        UNTRACKED,

        /**
         * The path existed and was ignored by Git.
         */
        IGNORED
    }

    /**
     * One path classification.
     *
     * @param path              repository-relative path
     * @param classification    classification kind
     * @param blocksTransaction whether the finding blocks the transaction
     */
    public record Finding(String path, Classification classification, boolean blocksTransaction) {

        /**
         * Validates a finding.
         */
        public Finding {
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(classification, "classification");
        }
    }

    /**
     * Immutable inspection report.
     *
     * @param findings path findings
     */
    public record Report(List<Finding> findings) {

        /**
         * Copies findings and validates them.
         */
        public Report {
            findings = List.copyOf(Objects.requireNonNull(findings, "findings"));
        }

        /**
         * Returns whether any finding blocks the transaction.
         *
         * @return true when transaction progress is unsafe
         */
        public boolean blocked() {
            return findings.stream().anyMatch(Finding::blocksTransaction);
        }
    }

    /**
     * Journaled ownership proof for managed files created during one transaction.
     *
     * @param repositoryIdentity canonical Git-common-directory identity
     * @param transactionId      active baseline transaction identity
     * @param absentAtStart      paths absent from both HEAD and worktree at start
     * @param expectedDigests    expected SHA-256 content by repository-relative path
     * @param startStates        recorded start state by repository-relative path
     */
    public record TransactionOwnership(String repositoryIdentity, String transactionId, List<String> absentAtStart, Map<String, String> expectedDigests, Map<String, String> startStates) {

        /**
         * Copies ownership evidence into immutable collections.
         */
        public TransactionOwnership {
            Objects.requireNonNull(repositoryIdentity, "repositoryIdentity");
            Objects.requireNonNull(transactionId, "transactionId");
            absentAtStart = List.copyOf(Objects.requireNonNull(absentAtStart, "absentAtStart"));
            expectedDigests = Map.copyOf(Objects.requireNonNull(expectedDigests, "expectedDigests"));
            startStates = Map.copyOf(Objects.requireNonNull(startStates, "startStates"));
        }

        /**
         * Compatibility constructor for callers that only record absent paths.
         *
         * @param repositoryIdentity canonical repository identity
         * @param transactionId      transaction identity
         * @param absentAtStart      paths absent at transaction start
         * @param expectedDigests    expected content digests
         */
        public TransactionOwnership(String repositoryIdentity, String transactionId, List<String> absentAtStart, Map<String, String> expectedDigests) {
            this(repositoryIdentity, transactionId, absentAtStart, expectedDigests, absentStates(absentAtStart));
        }

        /**
         * Tells whether the transaction created this path and its content is still what it wrote. Only a path absent or
         * tracked at start can be owned; any read failure answers no.
         *
         * @param root repository root
         * @param path repository-relative path
         * @return whether the transaction owns the path
         */
        private boolean owns(Path root, String path) {
            var state = startStates.get(path);
            if (!StartState.ABSENT.name().equals(state) && !StartState.TRACKED.name().equals(state)) {
                return false;
            }

            var expected = expectedDigests.get(path);
            var file = root.resolve(path);
            if (expected == null || Files.isSymbolicLink(file) || !Files.isRegularFile(file)) {
                return false;
            }

            try {
                return expected.equals(Sha256.hex(Files.readAllBytes(file)));
            } catch (IOException failure) {
                return false;
            }
        }
    }
}
