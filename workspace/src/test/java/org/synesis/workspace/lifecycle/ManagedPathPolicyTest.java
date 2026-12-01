package org.synesis.workspace.lifecycle;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies fail-closed managed-path and ignored-output classification.
 */
class ManagedPathPolicyTest {

    // region Constants

    /**
     * Ignore rule that hides the managed Synesis state directory.
     */
    private static final String IGNORE_SYNESIS = ".synesis/\n";

    /**
     * Commit message used when the Synesis state directory is added to the ignore file.
     */
    private static final String IGNORE_SYNESIS_COMMIT = "ignore synesis state";

    /**
     * Managed path owned by the transaction in the ownership tests.
     */
    private static final String PROJECT_FILE = ".synesis/project.json";

    // endregion

    // region Tests

    /**
     * Proves ignored build output such as node_modules and build directories does not block the managed-path policy.
     */
    @Test
    void ordinaryIgnoredBuildOutputDoesNotBlock(@TempDir Path temp) throws Exception {
        var root = init(temp.resolve("repo"));
        Files.writeString(root.resolve(".gitignore"),
                "node_modules/\nbuild/\n.gradle/\ntarget/\n.venv/\n");
        git(root, "add", ".gitignore");
        git(root, "commit", "-m", "ignore generated output");
        for (var directory : List.of("node_modules", "build", ".gradle", "target", ".venv")) {
            Files.createDirectories(root.resolve(directory));
            Files.writeString(root.resolve(directory)
                    .resolve("generated.txt"), "ignored\n");
        }
        assertFalse(new ManagedPathPolicy().inspect(root)
                .blocked());
    }

    /**
     * Proves an untracked file that no ignore rule covers blocks and is classified as untracked non-ignored.
     */
    @Test
    void untrackedNonIgnoredContentBlocks(@TempDir Path temp) throws Exception {
        var root = init(temp.resolve("repo"));
        Files.writeString(root.resolve("notes.txt"), "user content\n");
        var report = new ManagedPathPolicy().inspect(root);
        assertTrue(report.blocked());
        assertTrue(report.findings()
                .stream()
                .anyMatch(f -> f.classification()
                        == ManagedPathPolicy.Classification.UNTRACKED_NON_IGNORED));
    }

    /**
     * Proves a managed path that already exists under an ignore rule blocks as an ignored managed-path collision.
     */
    @Test
    void preExistingIgnoredManagedPathBlocks(@TempDir Path temp) throws Exception {
        var root = init(temp.resolve("repo"));
        Files.writeString(root.resolve(".gitignore"), IGNORE_SYNESIS);
        git(root, "add", ".gitignore");
        git(root, "commit", "-m", IGNORE_SYNESIS_COMMIT);
        Files.createDirectories(root.resolve(".synesis"));
        Files.writeString(root.resolve(PROJECT_FILE), "canonical-looking\n");
        var report = new ManagedPathPolicy().inspect(root);
        assertTrue(report.blocked());
        assertTrue(report.findings()
                .stream()
                .anyMatch(f -> f.classification()
                        == ManagedPathPolicy.Classification.IGNORED_MANAGED_PATH_COLLISION));
    }

    /**
     * Proves an ignored managed path whose digest matches the journaled transaction ownership is allowed and classified as transaction-owned.
     */
    @Test
    void MatchingJournaledTransactionOwnedManagedPathIsAllowed(@TempDir Path temp) throws Exception {
        var root = init(temp.resolve("repo"));
        Files.writeString(root.resolve(".gitignore"), IGNORE_SYNESIS);
        git(root, "add", ".gitignore");
        git(root, "commit", "-m", IGNORE_SYNESIS_COMMIT);
        Files.createDirectories(root.resolve(".synesis"));
        var content = "owned\n".getBytes(StandardCharsets.UTF_8);
        Files.write(root.resolve(PROJECT_FILE), content);
        var digest = HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(content));
        var ownership = new ManagedPathPolicy.TransactionOwnership(
                "repo-identity", "txn-1", List.of(PROJECT_FILE),
                Map.of(PROJECT_FILE, digest), Map.of(PROJECT_FILE, ManagedPathPolicy.StartState.ABSENT.name()));
        var report = new ManagedPathPolicy().inspect(root, Optional.of(ownership));
        assertFalse(report.blocked());
        assertTrue(report.findings()
                .stream()
                .anyMatch(f -> f.classification()
                        == ManagedPathPolicy.Classification.TRANSACTION_OWNED_IGNORED_MANAGED_PATH));
    }

    /**
     * Proves an ignored managed path whose content no longer matches the journaled digest blocks.
     */
    @Test
    void ReplacedTransactionOwnedPathIsBlocked(@TempDir Path temp) throws Exception {
        var root = init(temp.resolve("repo"));
        Files.writeString(root.resolve(".gitignore"), IGNORE_SYNESIS);
        git(root, "add", ".gitignore");
        git(root, "commit", "-m", IGNORE_SYNESIS_COMMIT);
        Files.createDirectories(root.resolve(".synesis"));
        Files.writeString(root.resolve(PROJECT_FILE), "expected\n");
        var ownership = new ManagedPathPolicy.TransactionOwnership(
                "repo-identity", "txn-1", List.of(PROJECT_FILE),
                Map.of(PROJECT_FILE, "not-the-current-digest"), Map.of(PROJECT_FILE, ManagedPathPolicy.StartState.ABSENT.name()));
        assertTrue(new ManagedPathPolicy().inspect(root, Optional.of(ownership))
                .blocked());
    }

    /**
     * Proves a modified tracked file still blocks even when an ignore rule for it is added afterwards.
     */
    @Test
    void TrackedFileStillBlocksEvenWhenIgnoreRuleIsAdded(@TempDir Path temp) throws Exception {
        var root = init(temp.resolve("repo"));
        Files.writeString(root.resolve("tracked.txt"), "changed\n");
        Files.writeString(root.resolve(".gitignore"), "tracked.txt\n");
        var report = new ManagedPathPolicy().inspect(root);
        assertTrue(report.blocked());
    }

    /**
     * Proves a tracked file renamed with git mv is reported as a tracked change at its new path.
     */
    @Test
    void renamedTrackedFileIsReportedAtItsNewPath(@TempDir Path temp) throws Exception {
        var root = init(temp.resolve("repo"));
        git(root, "mv", "tracked.txt", "renamed.txt");

        var report = new ManagedPathPolicy().inspect(root);

        assertTrue(report.findings().stream().anyMatch(f -> f.classification()
                == ManagedPathPolicy.Classification.TRACKED_CHANGE && f.path().equals("renamed.txt")),
                report.findings().toString());
    }

    // endregion

    // region Helpers

    /**
     * Initialises a Git repository at the root with one committed tracked file and returns the root.
     */
    private static Path init(Path root) throws Exception {
        Files.createDirectories(root);
        git(root, "init");
        git(root, "config", "user.name", "Test User");
        git(root, "config", "user.email", "test@example.com");
        Files.writeString(root.resolve("tracked.txt"), "baseline\n");
        git(root, "add", "tracked.txt");
        git(root, "commit", "-m", "baseline");
        return root;
    }

    /**
     * Runs a Git command in the root and fails the test on a non-zero exit.
     */
    private static void git(Path root, String... args) throws Exception {
        org.synesis.workspace.test.TestGit.run(root, args);
    }

    // endregion
}
