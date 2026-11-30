package org.synesis.coordination.domain.speculation;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.synesis.coordination.exception.CoordinationArgumentException;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.exception.CoordinationNullException;
import org.synesis.coordination.exception.CoordinationStateException;

/**
 * Creates and gates one isolated Git worktree for an accepted prediction.
 *
 * <p>The worktree and its metadata live under {@code <local>/speculation/<prediction>/}, and the gate fails closed: a
 * whitespace error or any unmerged path rejects the change.</p>
 */
public final class SpeculationWorkspace implements AutoCloseable {

    // region Constants

    /**
     * Folder under the local state root that holds one folder per prediction.
     */
    private static final String SPECULATION_DIRECTORY = "speculation";

    /**
     * Folder of the detached worktree inside a prediction's folder.
     */
    private static final String WORKTREE_DIRECTORY = "worktree";

    /**
     * File of the metadata {@link #create()} records inside a prediction's folder.
     */
    private static final String METADATA_FILE = "speculation.meta";

    /**
     * Start of the metadata line that records the base commit.
     */
    private static final String BASE_COMMIT_KEY = "baseCommit=";

    /**
     * Longest base commit accepted, in characters.
     */
    private static final int MAX_BASE_COMMIT_LENGTH = 256;

    /**
     * Most bytes of a Git command's output that are kept; the rest is read and discarded.
     */
    private static final int MAX_OUTPUT_BYTES = 64 * 1024;

    /**
     * Status codes of {@code git status --porcelain=v1} that mark an unmerged path.
     */
    private static final List<String> UNMERGED_STATUSES = List.of("UU", "AA", "DD", "AU", "UA");

    // region Fields

    /**
     * Repository that owns the worktree, absolute and normalized.
     */
    private final Path repositoryRoot;

    /**
     * Folder of this prediction's worktree and metadata.
     */
    private final Path metadataDirectory;

    /**
     * The detached worktree, inside {@link #metadataDirectory}.
     */
    private final Path worktree;

    /**
     * The prediction this workspace speculates for.
     */
    private final UUID predictionId;

    /**
     * The commit the worktree is detached at.
     */
    private final String baseCommit;

    /**
     * Whether the worktree exists, guarded by this workspace's monitor.
     */
    private boolean created;

    // region Constructors

    /**
     * Defines a bounded speculation workspace below local Synesis state.
     *
     * @param repositoryRoot repository containing the source worktree
     * @param localRoot      local `.synesis` state root
     * @param predictionId   prediction identifier
     * @param baseCommit     immutable base commit
     * @throws CoordinationArgumentException when the base commit is blank or too long, or the worktree path escapes
     *                                       its folder
     */
    public SpeculationWorkspace(Path repositoryRoot, Path localRoot, UUID predictionId, String baseCommit) {
        this.repositoryRoot = CoordinationNullException.requireNonNull(repositoryRoot, "repository root").toAbsolutePath().normalize();
        this.predictionId = CoordinationNullException.requireNonNull(predictionId, "prediction ID");
        this.baseCommit = requireBaseCommit(baseCommit);
        this.metadataDirectory = predictionDirectory(CoordinationNullException.requireNonNull(localRoot, "local root"), predictionId).toAbsolutePath().normalize();
        this.worktree = metadataDirectory.resolve(WORKTREE_DIRECTORY);
        if (!worktree.startsWith(metadataDirectory)) {
            throw new CoordinationArgumentException("invalid worktree path");
        }

        this.created = Files.isDirectory(worktree);
    }

    // region Public methods

    /**
     * Reads the base commit that {@link #create()} recorded for a prediction.
     *
     * @param localRoot    local `.synesis` state root
     * @param predictionId prediction identifier
     * @return the recorded base commit, or empty when the metadata has no base commit line
     * @throws IOException when the metadata file is missing or unreadable
     */
    public static Optional<String> recordedBaseCommit(Path localRoot, UUID predictionId) throws IOException {
        var metadata = predictionDirectory(localRoot, predictionId).resolve(METADATA_FILE);
        return Files.readAllLines(metadata).stream()
                .filter(line -> line.startsWith(BASE_COMMIT_KEY))
                .findFirst()
                .map(line -> line.substring(BASE_COMMIT_KEY.length()));
    }

    /**
     * Creates the detached worktree and writes bounded metadata.
     *
     * @throws IOException when Git or metadata persistence fails
     */
    public synchronized void create() throws IOException {
        if (created) {
            return;
        }

        Files.createDirectories(metadataDirectory);
        runGit("worktree", "add", "--detach", worktree.toString(), baseCommit);
        Files.writeString(metadataDirectory.resolve(METADATA_FILE),
                "predictionId=" + predictionId + "\n" + BASE_COMMIT_KEY + baseCommit + "\nstatus=CREATED\n",
                StandardCharsets.UTF_8);
        created = true;
    }

    /**
     * Runs fail-closed conflict and whitespace checks on the isolated tree.
     *
     * @return gate result
     * @throws IOException                 when Git status cannot be obtained
     * @throws CoordinationStateException when the worktree was never created
     */
    public synchronized SpeculationGateResult gate() throws IOException {
        if (!created) {
            throw new CoordinationStateException("speculation workspace is not created");
        }

        // diff --check exits nonzero when it finds a problem, which is a result here, not a failure
        var whitespace = run(false, "git", "-C", worktree.toString(), "diff", "--check");
        var status = run(true, "git", "-C", worktree.toString(), "status", "--porcelain=v1");
        var unmerged = status.lines().anyMatch(line -> UNMERGED_STATUSES.stream().anyMatch(line::startsWith));
        var accepted = whitespace.isBlank() && !unmerged;
        return new SpeculationGateResult(accepted ? SpeculationGateStatus.PASSED : SpeculationGateStatus.REJECTED,
                accepted ? "SPECULATION_GATE=PASS" : "SPECULATION_GATE=REJECT",
                whitespace + status);
    }

    /**
     * Returns the isolated worktree path.
     *
     * @return worktree path
     */
    public Path worktree() {
        return worktree;
    }

    /**
     * Removes the isolated worktree and local metadata.
     *
     * @throws IOException when Git cannot remove the worktree
     */
    @Override
    public synchronized void close() throws IOException {
        if (!created) {
            return;
        }

        runGit("worktree", "remove", "--force", worktree.toString());
        Files.deleteIfExists(metadataDirectory.resolve(METADATA_FILE));
        Files.deleteIfExists(metadataDirectory);
        created = false;
    }

    // region Private helpers

    /**
     * Names the folder of one prediction's worktree and metadata.
     *
     * @param localRoot    local `.synesis` state root
     * @param predictionId prediction identifier
     * @return the folder, which may not exist
     */
    private static Path predictionDirectory(Path localRoot, UUID predictionId) {
        return localRoot.resolve(SPECULATION_DIRECTORY).resolve(predictionId.toString());
    }

    /**
     * Checks that a base commit is present and within {@link #MAX_BASE_COMMIT_LENGTH}.
     *
     * @param value the base commit
     * @return the base commit
     * @throws CoordinationArgumentException when it is missing, blank or too long
     */
    private static String requireBaseCommit(String value) {
        if (value == null || value.isBlank() || value.length() > MAX_BASE_COMMIT_LENGTH) {
            throw new CoordinationArgumentException("base commit invalid");
        }

        return value;
    }

    /**
     * Runs a Git command against this workspace's repository and requires it to succeed.
     *
     * @param arguments the Git arguments after {@code -C <repository>}
     * @throws IOException when Git cannot start, fails, or is interrupted
     */
    private void runGit(String... arguments) throws IOException {
        var command = new String[arguments.length + 3];
        command[0] = "git";
        command[1] = "-C";
        command[2] = repositoryRoot.toString();
        System.arraycopy(arguments, 0, command, 3, arguments.length);
        run(true, command);
    }

    /**
     * Runs a process to its end and returns the start of its combined output.
     *
     * <p>Output past {@link #MAX_OUTPUT_BYTES} is still read, so that a process with more to say cannot block on a
     * full pipe while this waits for it.</p>
     *
     * @param requireSuccess whether a nonzero exit is a failure rather than a result
     * @param command        the command and its arguments
     * @return at most {@link #MAX_OUTPUT_BYTES} of output, decoded as UTF-8
     * @throws IOException when the process cannot start, fails while success is required, or is interrupted
     */
    private static String run(boolean requireSuccess, String... command) throws IOException {
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output;
        try (var input = process.getInputStream()) {
            output = new String(input.readNBytes(MAX_OUTPUT_BYTES), StandardCharsets.UTF_8);
            input.transferTo(OutputStream.nullOutputStream());
        }

        try {
            if (process.waitFor() != 0 && requireSuccess) {
                throw new CoordinationException("git failed: " + output);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CoordinationException("git interrupted", interrupted);
        }

        return output;
    }
}
