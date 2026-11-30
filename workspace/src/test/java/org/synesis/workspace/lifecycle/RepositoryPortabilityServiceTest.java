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

    private final RepositoryPortabilityService service = new RepositoryPortabilityService();

    private static RepositoryPortabilityService.TreeEntry entry(String path) {
        return new RepositoryPortabilityService.TreeEntry(path, 33188, "blob", "blob");
    }

    private static boolean has(RepositoryPortabilityService.Report report,
            RepositoryPortabilityService.FindingCode code) {
        return report.findings()
                .stream()
                .anyMatch(finding -> finding.code() == code);
    }

    private static void assertEqualsFindings(RepositoryPortabilityService.Report first,
            RepositoryPortabilityService.Report second) {
        assertEquals(first.findings(), second.findings());
        assertFalse(first.portable());
    }

    private static void git(Path root, String... args) throws Exception {
        org.synesis.workspace.test.TestGit.run(root, args);
    }

    @Test
    void changedPathCollidingWithUnchangedBaselineIsRejected() {
        RepositoryPortabilityService.Report report = service.validateEntries("tree", List.of(
                entry("src/Parser.java"), entry("src/parser.java")));

        assertTrue(has(report, RepositoryPortabilityService.FindingCode.CASE_COLLISION));
    }

    @Test
    void unicodeAndWindowsAliasesAreDetectedAcrossTheCompleteTree() {
        RepositoryPortabilityService.Report report = service.validateEntries("tree", List.of(
                entry("café.txt"), entry("cafe\u0301.txt"), entry("README"), entry("README."),
                entry("CON.txt")));

        assertTrue(
                has(report, RepositoryPortabilityService.FindingCode.UNICODE_NORMALIZATION_COLLISION));
        assertTrue(has(report, RepositoryPortabilityService.FindingCode.TRAILING_ALIAS_COLLISION));
        assertTrue(has(report, RepositoryPortabilityService.FindingCode.WINDOWS_RESERVED_NAME));
    }

    @Test
    void separatorsSymlinksAndSubmodulesFailClosed() {
        RepositoryPortabilityService.Report report = service.validateEntries("tree", List.of(
                new RepositoryPortabilityService.TreeEntry("link", 40960, "symlink", "l"),
                new RepositoryPortabilityService.TreeEntry("link/child.txt", 33188, "blob", "b"),
                new RepositoryPortabilityService.TreeEntry("vendor/module", 57344, "commit", "c"),
                entry("src\\generated.txt")));

        assertTrue(has(report, RepositoryPortabilityService.FindingCode.SYMLINK_TRAVERSAL));
        assertTrue(has(report, RepositoryPortabilityService.FindingCode.UNSUPPORTED_SUBMODULE));
        assertTrue(has(report, RepositoryPortabilityService.FindingCode.PATH_SEPARATOR_AMBIGUITY));
    }

    @Test
    void validationOrderIsIndependentOfHostAndInputOrder() {
        List<RepositoryPortabilityService.TreeEntry> entries = List.of(
                entry("src/Parser.java"), entry("src/parser.java"), entry("docs/readme"));
        RepositoryPortabilityService.Report first = service.validateEntries("tree", entries);
        RepositoryPortabilityService.Report second = service.validateEntries("tree", List.of(
                entries.get(2), entries.get(1), entries.get(0)));

        assertEqualsFindings(first, second);
    }

    @Test
    void gitPreflightValidatesTheCompleteHeadTree(@TempDir Path temp) throws Exception {
        Path root = temp.resolve("repo");
        Files.createDirectories(root);
        git(root, "init");
        git(root, "config", "user.name", "Test User");
        git(root, "config", "user.email", "test@example.com");
        Files.writeString(root.resolve("README.md"), "portable\n", StandardCharsets.UTF_8);
        git(root, "add", ".");
        git(root, "commit", "-m", "portable baseline");

        assertTrue(service.preflight(root)
                .portable());
    }

    @Test
    void gitTreeListingAbove64KibIsValidatedToItsLastPath(@TempDir Path temp) throws Exception {
        Path root = temp.resolve("repo");
        Files.createDirectories(root);
        git(root, "init");
        git(root, "config", "user.name", "Test User");
        git(root, "config", "user.email", "test@example.com");
        Path bulk = Files.createDirectories(root.resolve("bulk"));
        for (int i = 0; i < 1500; i++) {
            Files.writeString(bulk.resolve("a-rather-long-file-name-to-grow-the-tree-listing-%04d.txt".formatted(i)), "x\n");
        }
        git(root, "add", ".");
        Files.writeString(root.resolve("blob.txt"), "blob\n");
        String blob = org.synesis.workspace.test.TestGit.output(root, "hash-object", "-w", "blob.txt").trim();
        git(root, "config", "core.ignorecase", "false");
        git(root, "update-index", "--add", "--cacheinfo", "100644," + blob + ",zzzz/Alpha.txt");
        git(root, "update-index", "--add", "--cacheinfo", "100644," + blob + ",zzzz/alpha.txt");
        git(root, "commit", "-m", "large tree");

        RepositoryPortabilityService.Report report = service.validateTree(root, "HEAD");

        assertTrue(org.synesis.workspace.test.TestGit.output(root, "ls-tree", "-r", "-z", "--full-tree", "HEAD").length() > 64 * 1024);
        assertFalse(report.portable());
        assertTrue(report.findings().stream().anyMatch(f -> f.code() == RepositoryPortabilityService.FindingCode.CASE_COLLISION
                && f.paths().contains("zzzz/Alpha.txt") && f.paths().contains("zzzz/alpha.txt")), report.findings().toString());
    }
}
