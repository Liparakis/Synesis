package org.synesis.workspace.lifecycle.process;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies semantic staged-state comparisons.
 */
class SemanticIndexFingerprintTest {

    // region Constants

    /**
     * Directory name of the repository under the temporary directory.
     */
    private static final String REPO_DIRECTORY = "repo";

    /**
     * File committed in the baseline and edited by the tests.
     */
    private static final String TRACKED_FILE = "tracked.txt";

    // endregion

    // region Tests

    /**
     * Proves two captures of an untouched index compare as exact.
     */
    @Test
    void unchangedIndexIsExact(@TempDir Path temp) throws Exception {
        Path root = init(temp.resolve(REPO_DIRECTORY));
        SemanticIndexFingerprint.Fingerprint first = SemanticIndexFingerprint.capture(root);
        SemanticIndexFingerprint.Fingerprint second = SemanticIndexFingerprint.capture(root);
        assertEquals(SemanticIndexFingerprint.Comparison.EXACT,
                SemanticIndexFingerprint.compare(first, second));
    }

    /**
     * Proves staging a changed blob makes the comparison report a semantic state change.
     */
    @Test
    void stagedBlobChangeIsSemantic(@TempDir Path temp) throws Exception {
        Path root = init(temp.resolve(REPO_DIRECTORY));
        SemanticIndexFingerprint.Fingerprint before = SemanticIndexFingerprint.capture(root);
        Files.writeString(root.resolve(TRACKED_FILE), "changed\n");
        git(root, "add", TRACKED_FILE);
        SemanticIndexFingerprint.Fingerprint after = SemanticIndexFingerprint.capture(root);
        assertEquals(SemanticIndexFingerprint.Comparison.SEMANTIC_STATE_CHANGED,
                SemanticIndexFingerprint.compare(before, after));
    }

    /**
     * Proves a file added with intent-to-add appears in the fingerprint's intent-to-add flags.
     */
    @Test
    void intentToAddIsRecorded(@TempDir Path temp) throws Exception {
        Path root = init(temp.resolve(REPO_DIRECTORY));
        Files.writeString(root.resolve("new.txt"), "new\n");
        git(root, "add", "-N", "new.txt");
        SemanticIndexFingerprint.Fingerprint fingerprint = SemanticIndexFingerprint.capture(root);
        assertTrue(fingerprint.intentToAddFlags()
                .contains("new.txt"));
    }

    /**
     * Proves enabling the split index makes the comparison report an unsupported index extension.
     */
    @Test
    void unsupportedSplitIndexIsExplicit(@TempDir Path temp) throws Exception {
        Path root = init(temp.resolve(REPO_DIRECTORY));
        SemanticIndexFingerprint.Fingerprint before = SemanticIndexFingerprint.capture(root);
        git(root, "config", "core.splitIndex", "true");
        SemanticIndexFingerprint.Fingerprint after = SemanticIndexFingerprint.capture(root);
        assertEquals(SemanticIndexFingerprint.Comparison.INDEX_EXTENSION_UNSUPPORTED,
                SemanticIndexFingerprint.compare(before, after));
    }

    /**
     * Proves refreshing the cache after a timestamp change compares as exact or a non-semantic refresh, never as a user mutation.
     */
    @Test
    void cacheRefreshWithUnchangedStagedSemanticsIsNotAUserMutation(@TempDir Path temp)
            throws Exception {
        Path root = init(temp.resolve(REPO_DIRECTORY));
        SemanticIndexFingerprint.Fingerprint before = SemanticIndexFingerprint.capture(root);
        Files.setLastModifiedTime(root.resolve(TRACKED_FILE),
                FileTime.fromMillis(System.currentTimeMillis() + 10_000));
        git(root, "update-index", "--refresh");
        SemanticIndexFingerprint.Fingerprint after = SemanticIndexFingerprint.capture(root);

        assertTrue(SemanticIndexFingerprint.compare(before, after)
                == SemanticIndexFingerprint.Comparison.EXACT
                || SemanticIndexFingerprint.compare(before, after)
                == SemanticIndexFingerprint.Comparison.NONSEMANTIC_REFRESH);
    }

    /**
     * Proves an index with thousands of entries is captured whole, including its last path.
     */
    @Test
    void largeIndexInspectionIsNotTruncated(@TempDir Path temp) throws Exception {
        Path root = init(temp.resolve(REPO_DIRECTORY));
        int fileCount = 3_000;
        var source = root.resolve("src");
        Files.createDirectories(source);
        for (int index = 0; index < fileCount; index++) {
            Files.writeString(source.resolve("fixture-" + String.format("%04d", index) + ".txt"),
                    "fixture\n");
        }
        git(root, "add", "--", "src");

        SemanticIndexFingerprint.Fingerprint fingerprint = SemanticIndexFingerprint.capture(root);

        assertEquals(fileCount + 1,
                fingerprint.stagedEntryPaths()
                        .size());
        assertTrue(fingerprint.stagedEntryPaths()
                .contains("src/fixture-2999.txt"));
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
        Files.writeString(root.resolve(TRACKED_FILE), "baseline\n");
        git(root, "add", TRACKED_FILE);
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
