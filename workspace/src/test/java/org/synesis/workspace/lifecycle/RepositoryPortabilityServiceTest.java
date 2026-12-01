package org.synesis.workspace.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies complete-tree, host-independent portability checks.
 */
class RepositoryPortabilityServiceTest {

    // region Constants

    /**
     * Committer name configured in every temporary repository.
     */
    private static final String GIT_USER_NAME = "Test User";

    /**
     * Committer email configured in every temporary repository.
     */
    private static final String GIT_USER_EMAIL = "test@example.com";

    // endregion

    // region Fields

    /**
     * Service under test; it holds no state.
     */
    private final RepositoryPortabilityService service = new RepositoryPortabilityService();

    // endregion

    // region Tests

    /**
     * Proves two paths that differ only by letter case are reported as a case collision.
     */
    @Test
    void changedPathCollidingWithUnchangedBaselineIsRejected() {
        var report = service.validateEntries("tree", List.of(
                entry("src/Parser.java"), entry("src/parser.java")));

        assertTrue(has(report, RepositoryPortabilityService.FindingCode.CASE_COLLISION));
    }

    /**
     * Proves Unicode normalization twins, trailing-dot aliases and reserved Windows names are each reported over a whole tree.
     */
    @Test
    void unicodeAndWindowsAliasesAreDetectedAcrossTheCompleteTree() {
        var report = service.validateEntries("tree", List.of(
                entry("café.txt"), entry("café.txt"), entry("README"), entry("README."),
                entry("CON.txt")));

        assertTrue(
                has(report, RepositoryPortabilityService.FindingCode.UNICODE_NORMALIZATION_COLLISION));
        assertTrue(has(report, RepositoryPortabilityService.FindingCode.TRAILING_ALIAS_COLLISION));
        assertTrue(has(report, RepositoryPortabilityService.FindingCode.WINDOWS_RESERVED_NAME));
    }

    /**
     * Proves a path through a symlink, a submodule entry and a backslash separator are each reported rather than accepted.
     */
    @Test
    void separatorsSymlinksAndSubmodulesFailClosed() {
        var report = service.validateEntries("tree", List.of(
                new RepositoryPortabilityService.TreeEntry("link", 40960, "symlink", "l"),
                new RepositoryPortabilityService.TreeEntry("link/child.txt", 33188, "blob", "b"),
                new RepositoryPortabilityService.TreeEntry("vendor/module", 57344, "commit", "c"),
                entry("src\\generated.txt")));

        assertTrue(has(report, RepositoryPortabilityService.FindingCode.SYMLINK_TRAVERSAL));
        assertTrue(has(report, RepositoryPortabilityService.FindingCode.UNSUPPORTED_SUBMODULE));
        assertTrue(has(report, RepositoryPortabilityService.FindingCode.PATH_SEPARATOR_AMBIGUITY));
    }

    /**
     * Proves reversing the input order of the entries yields exactly the same findings.
     */
    @Test
    void validationOrderIsIndependentOfHostAndInputOrder() {
        var entries = List.of(
                entry("src/Parser.java"), entry("src/parser.java"), entry("docs/readme"));
        var first = service.validateEntries("tree", entries);
        var second = service.validateEntries("tree", List.of(
                entries.get(2), entries.get(1), entries.get(0)));

        assertEqualsFindings(first, second);
    }

    /**
     * Proves a real repository whose HEAD holds one plain file passes the Git preflight as portable.
     */
    @Test
    void gitPreflightValidatesTheCompleteHeadTree(@TempDir Path temp) throws Exception {
        var root = temp.resolve("repo");
        Files.createDirectories(root);
        git(root, "init");
        git(root, "config", "user.name", GIT_USER_NAME);
        git(root, "config", "user.email", GIT_USER_EMAIL);
        Files.writeString(root.resolve("README.md"), "portable\n", StandardCharsets.UTF_8);
        git(root, "add", ".");
        git(root, "commit", "-m", "portable baseline");

        assertTrue(service.preflight(root)
                .portable());
    }

    /**
     * Proves a tree listing larger than 64 KiB is read to its last path, so a case collision at the very end is still found.
     */
    @Test
    void gitTreeListingAbove64KibIsValidatedToItsLastPath(@TempDir Path temp) throws Exception {
        var root = temp.resolve("repo");
        Files.createDirectories(root);
        git(root, "init");
        git(root, "config", "user.name", GIT_USER_NAME);
        git(root, "config", "user.email", GIT_USER_EMAIL);
        var bulk = Files.createDirectories(root.resolve("bulk"));
        for (int i = 0; i < 1500; i++) {
            Files.writeString(bulk.resolve("a-rather-long-file-name-to-grow-the-tree-listing-%04d.txt".formatted(i)), "x\n");
        }
        git(root, "add", ".");
        Files.writeString(root.resolve("blob.txt"), "blob\n");
        var blob = org.synesis.workspace.test.TestGit.output(root, "hash-object", "-w", "blob.txt").trim();
        git(root, "config", "core.ignorecase", "false");
        git(root, "update-index", "--add", "--cacheinfo", "100644," + blob + ",zzzz/Alpha.txt");
        git(root, "update-index", "--add", "--cacheinfo", "100644," + blob + ",zzzz/alpha.txt");
        git(root, "commit", "-m", "large tree");

        var report = service.validateTree(root, "HEAD");

        assertTrue(org.synesis.workspace.test.TestGit.output(root, "ls-tree", "-r", "-z", "--full-tree", "HEAD").length() > 64 * 1024);
        assertFalse(report.portable());
        assertTrue(report.findings().stream().anyMatch(f -> f.code() == RepositoryPortabilityService.FindingCode.CASE_COLLISION
                && f.paths().contains("zzzz/Alpha.txt") && f.paths().contains("zzzz/alpha.txt")), report.findings().toString());
    }

    // endregion

    // region Helpers

    /**
     * Builds a regular-file tree entry for the path.
     */
    private static RepositoryPortabilityService.TreeEntry entry(String path) {
        return new RepositoryPortabilityService.TreeEntry(path, 33188, "blob", "blob");
    }

    /**
     * Tells whether the report carries a finding with the code.
     */
    private static boolean has(RepositoryPortabilityService.Report report,
            RepositoryPortabilityService.FindingCode code) {
        return report.findings()
                .stream()
                .anyMatch(finding -> finding.code() == code);
    }

    /**
     * Asserts both reports carry the same findings and that the first is not portable.
     */
    private static void assertEqualsFindings(RepositoryPortabilityService.Report first,
            RepositoryPortabilityService.Report second) {
        assertEquals(first.findings(), second.findings());
        assertFalse(first.portable());
    }

    /**
     * Runs a Git command in the root and fails the test on a non-zero exit.
     */
    private static void git(Path root, String... args) throws Exception {
        org.synesis.workspace.test.TestGit.run(root, args);
    }

    // endregion
}
