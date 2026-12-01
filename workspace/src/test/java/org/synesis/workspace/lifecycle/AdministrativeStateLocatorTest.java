package org.synesis.workspace.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.synesis.workspace.test.TestGit.run;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies canonical Git-common-directory administrative identity resolution.
 */
class AdministrativeStateLocatorTest {

    // region Tests

    /**
     * Proves resolving the same repository through two spellings of its path yields one common directory, identity and administrative root.
     */
    @Test
    void sameRepositoryHasStableIdentity(@TempDir Path temp) throws Exception {
        var root = temp.resolve("repo");
        init(root);
        var locator = new AdministrativeStateLocator();

        var first = locator.resolve(root);
        var second = locator.resolve(root.resolve("."));

        assertEquals(first.commonDirectory(), second.commonDirectory());
        assertEquals(first.repositoryIdentity(), second.repositoryIdentity());
        assertEquals(first.administrativeRoot(), second.administrativeRoot());
        assertTrue(first.administrativeRoot()
                .endsWith(Path.of(first.repositoryIdentity(), "admin")));
    }

    /**
     * Proves two separately initialised repositories never share an administrative identity.
     */
    @Test
    void unrelatedRepositoriesDoNotShareAdministrativeIdentity(@TempDir Path temp) throws Exception {
        var first = temp.resolve("first");
        var second = temp.resolve("second");
        init(first);
        init(second);

        var locator = new AdministrativeStateLocator();
        assertNotEquals(locator.resolve(first)
                        .repositoryIdentity(),
                locator.resolve(second)
                        .repositoryIdentity());
    }

    /**
     * Proves a directory holding an empty .git directory is not treated as a repository and resolution fails with the unavailable code.
     */
    @Test
    void aDirectoryWithAnEmptyGitDirectoryIsNoRepositoryAndIsRefused(@TempDir Path temp) throws Exception {
        // Git would otherwise find a repository above the temporary directory
        for (var above = temp.toAbsolutePath().normalize(); above != null; above = above.getParent()) {
            assumeTrue(!Files.exists(above.resolve(".git")), "a repository lies above the temporary directory: " + above);
        }
        var hollow = Files.createDirectories(temp.resolve("hollow"));
        Files.createDirectories(hollow.resolve(".git"));

        var locator = new AdministrativeStateLocator();
        var refused = assertThrows(IOException.class, () -> locator.resolveGitCommonDirectory(hollow));
        assertEquals("GIT_COMMON_DIRECTORY_UNAVAILABLE", refused.getMessage());
        assertThrows(IOException.class, () -> locator.resolve(hollow));
    }

    /**
     * Proves the identity of a path is the same whether it is spelled with backslashes or forward slashes.
     */
    @Test
    void identityIsIndependentOfPathSeparator(@TempDir Path temp) {
        var path = temp.resolve(".git");
        var forward = AdministrativeStateLocator.identity(path);
        var normalized = AdministrativeStateLocator.identity(Path.of(path.toString()
                .replace('\\', '/')));
        assertEquals(forward, normalized);
    }

    // endregion

    // region Helpers

    /**
     * Initialises a Git repository at the root with one committed README.
     */
    private static void init(Path root) throws Exception {
        Files.createDirectories(root);
        run(root, "init");
        run(root, "config", "user.name", "Test User");
        run(root, "config", "user.email", "test@example.com");
        Files.writeString(root.resolve("README.md"), "baseline\n");
        run(root, "add", "README.md");
        run(root, "commit", "-m", "baseline");
    }

    // endregion
}
