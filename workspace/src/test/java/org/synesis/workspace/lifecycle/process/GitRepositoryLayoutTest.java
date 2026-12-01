package org.synesis.workspace.lifecycle.process;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.synesis.workspace.test.TestGit.run;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Holds the on-disk reading of a checkout's Git common directory to what Git itself answers, and
 * to answering nothing where the layout is not a plain one.
 */
class GitRepositoryLayoutTest {

    // region Constants

    /**
     * Directory name of the main checkout under the temporary directory.
     */
    private static final String REPO_DIRECTORY = "repo";

    /**
     * Directory name of the linked worktree under the temporary directory.
     */
    private static final String LINKED_DIRECTORY = "linked";

    /**
     * Branch the linked worktree is created on.
     */
    private static final String FEATURE_BRANCH = "feature";

    // endregion

    // region Tests

    /**
     * Proves a main checkout and a linked worktree each read the same common directory as Git reports, and share it.
     */
    @Test
    void aMainCheckoutAndItsLinkedWorktreeAnswerWhatGitAnswers(@TempDir Path temp) throws Exception {
        Path main = repository(temp.resolve(REPO_DIRECTORY));
        var linked = temp.resolve(LINKED_DIRECTORY);
        run(main, "worktree", "add", "-b", FEATURE_BRANCH, linked.toString());

        assertEquals(askedOfGit(main), readFromDisk(main));
        assertEquals(askedOfGit(linked), readFromDisk(linked));
        assertEquals(readFromDisk(main), readFromDisk(linked), "a linked worktree shares the main checkout's common directory");
    }

    /**
     * Proves a checkout whose .git file points at a separate Git directory reads the same common directory as Git reports.
     */
    @Test
    void aGitDirectoryKeptOutsideTheCheckoutAnswersWhatGitAnswers(@TempDir Path temp) throws Exception {
        var root = temp.resolve(REPO_DIRECTORY);
        Files.createDirectories(root);
        run(root, "init", "--separate-git-dir=" + temp.resolve("elsewhere.git"));
        assertTrue(Files.isRegularFile(root.resolve(".git")), "the checkout names its Git directory in a file");

        assertEquals(askedOfGit(root), readFromDisk(root));
    }

    /**
     * Proves a subdirectory of a checkout is not answered by the on-disk reading while Git still finds the repository above it.
     */
    @Test
    void aDirectoryInsideACheckoutIsLeftToGit(@TempDir Path temp) throws Exception {
        Path main = repository(temp.resolve(REPO_DIRECTORY));
        var inside = Files.createDirectories(main.resolve("src").resolve("deep"));

        // Git finds the repository above; this reading answers for the top of a checkout only
        assertEquals(Optional.empty(), GitRepositoryLayout.commonDirectory(inside));
        assertEquals(askedOfGit(main), askedOfGit(inside));
    }

    /**
     * Proves no common directory is answered for a missing .git, a garbage or dangling or oversized .git file, or an empty .git directory.
     */
    @Test
    void whatIsNotAPlainLayoutIsLeftToGit(@TempDir Path temp) throws Exception {
        var empty = Files.createDirectories(temp.resolve("empty"));
        assertEquals(Optional.empty(), GitRepositoryLayout.commonDirectory(empty), "no .git at all");

        var garbage = Files.createDirectories(temp.resolve("garbage"));
        Files.writeString(garbage.resolve(".git"), "not a pointer\n");
        assertEquals(Optional.empty(), GitRepositoryLayout.commonDirectory(garbage), "a .git file that names nothing");

        var dangling = Files.createDirectories(temp.resolve("dangling"));
        Files.writeString(dangling.resolve(".git"), "gitdir: " + temp.resolve("missing") + "\n");
        assertEquals(Optional.empty(), GitRepositoryLayout.commonDirectory(dangling), "a .git file that names a directory that is not there");

        var oversized = Files.createDirectories(temp.resolve("oversized"));
        Files.writeString(oversized.resolve(".git"), "gitdir: " + "x".repeat(5000));
        assertEquals(Optional.empty(), GitRepositoryLayout.commonDirectory(oversized), "a .git file too large to be a pointer");

        var hollow = Files.createDirectories(temp.resolve("hollow"));
        Files.createDirectories(hollow.resolve(".git"));
        assertEquals(Optional.empty(), GitRepositoryLayout.commonDirectory(hollow), "a .git directory that holds no repository");
    }

    /**
     * Proves a checkout and the directories below it may be inside a repository.
     */
    @Test
    void aCheckoutAndTheDirectoriesBelowItMayBeInsideARepository(@TempDir Path temp) throws Exception {
        Path main = repository(temp.resolve(REPO_DIRECTORY));
        var inside = Files.createDirectories(main.resolve("src").resolve("deep"));

        assertTrue(GitRepositoryLayout.mayBeInsideARepository(main));
        assertTrue(GitRepositoryLayout.mayBeInsideARepository(inside), "Git finds the repository above");
    }

    /**
     * Proves a directory with no Git marker in or above it is known to lie in no repository.
     */
    @Test
    void aDirectoryWithNoGitInItOrAboveItIsKnownToBeInNoRepository(@TempDir Path temp) throws Exception {
        assumeTrue(System.getenv("GIT_DIR") == null && System.getenv("GIT_COMMON_DIR") == null, "the environment redirects Git");
        // Only where the temporary directory lies outside every repository can "no" be known here
        for (Path above = temp.toAbsolutePath().normalize(); above != null; above = above.getParent()) {
            assumeTrue(!Files.exists(above.resolve(".git")) && !Files.exists(above.resolve("HEAD")), "a repository lies above the temporary directory: " + above);
        }
        var outside = Files.createDirectories(temp.resolve("plain").resolve("deep"));

        assertFalse(GitRepositoryLayout.mayBeInsideARepository(outside));
    }

    /**
     * Proves a bare repository and its inner directories may be inside a repository although none has a checkout .git to read.
     */
    @Test
    void aBareRepositoryAndTheDirectoriesInsideItMayBeInsideARepositoryButHaveNoCheckoutCommonDirectory(@TempDir Path temp) throws Exception {
        var bare = Files.createDirectories(temp.resolve("bare.git"));
        run(bare, "init", "--bare");

        assertTrue(GitRepositoryLayout.mayBeInsideARepository(bare), "it is a Git directory itself");
        assertTrue(GitRepositoryLayout.mayBeInsideARepository(bare.resolve("refs").resolve("heads")), "and below it Git finds it");
        assertEquals(Optional.empty(), GitRepositoryLayout.commonDirectory(bare), "it has no .git to read");
    }

    /**
     * Proves a linked worktree whose .git file uses a relative path still resolves to the main repository's real common directory.
     */
    @Test
    void aLinkedWorktreeWhoseGitFileNamesItsGitDirectoryRelativelyAnswersTheMainRepositoryAsARealPath(@TempDir Path temp) throws Exception {
        Path main = repository(temp.resolve(REPO_DIRECTORY));
        var linked = temp.resolve(LINKED_DIRECTORY);
        run(main, "worktree", "add", "-b", FEATURE_BRANCH, linked.toString());
        Files.writeString(linked.resolve(".git"), "gitdir: ../repo/.git/worktrees/linked\n");

        assertEquals(main.resolve(".git").toRealPath(), GitRepositoryLayout.commonDirectory(linked).orElseThrow());
        assertEquals(askedOfGit(linked), readFromDisk(linked));
    }

    /**
     * Proves a checkout reached through a symbolic link reads the same real common directory as Git reports.
     */
    @Test
    void aCheckoutReachedThroughASymbolicLinkAnswersWhatGitAnswersThere(@TempDir Path temp) throws Exception {
        Path main = repository(temp.resolve(REPO_DIRECTORY));
        Path link = symbolicLink(temp.resolve("link"), main);

        assertEquals(askedOfGit(link), readFromDisk(link));
        assertEquals(readFromDisk(main), GitRepositoryLayout.commonDirectory(link).orElseThrow(), "a real path, whichever way the checkout was reached");
    }

    /**
     * Proves a relative .git pointer behind a symbolic link is resolved from the real directory as Git does, never against the link's parent where a decoy repository lies.
     */
    @Test
    void aRelativePointerBehindASymbolicLinkIsResolvedFromTheRealDirectoryAsGitDoesNotFromTheLinksParent(@TempDir Path temp) throws Exception {
        // real/sub/wt names its Git directory as ../x/.git: real/sub/x/.git. Resolved against the
        // link's own parent it would name decoy/x/.git, another repository
        var real = Files.createDirectories(temp.resolve("real").resolve("sub"));
        repository(real.resolve("x"));
        var wt = Files.createDirectories(real.resolve("wt"));
        Files.writeString(wt.resolve(".git"), "gitdir: ../x/.git\n");
        Path decoy = repository(temp.resolve("x"));
        Path w = symbolicLink(temp.resolve("w"), wt);

        Path gitsAnswer = askedOfGit(w);
        assertEquals(real.resolve("x").resolve(".git").toRealPath(), gitsAnswer);
        assertNotEquals(decoy.resolve(".git").toRealPath(), gitsAnswer);
        assertEquals(gitsAnswer, readFromDisk(w));
    }

    /**
     * Proves a linked worktree whose commondir points at a directory without objects and refs is not answered.
     */
    @Test
    void aWorktreeWhoseSharedDirectoryIsGoneIsLeftToGit(@TempDir Path temp) throws Exception {
        Path main = repository(temp.resolve(REPO_DIRECTORY));
        var linked = temp.resolve(LINKED_DIRECTORY);
        run(main, "worktree", "add", "-b", FEATURE_BRANCH, linked.toString());
        var worktreeGitDirectory = main.resolve(".git").resolve("worktrees").resolve(LINKED_DIRECTORY);
        Files.writeString(worktreeGitDirectory.resolve("commondir"), "../../nowhere\n");

        assertEquals(Optional.empty(), GitRepositoryLayout.commonDirectory(linked), "a pointer to a directory without objects and refs is not answered");
    }

    // endregion

    // region Helpers

    /**
     * Initialises a Git repository at the root with one commit and returns the root.
     */
    private static Path repository(Path root) throws Exception {
        Files.createDirectories(root);
        run(root, "init");
        run(root, "config", "user.name", "Test User");
        run(root, "config", "user.email", "test@example.com");
        Files.writeString(root.resolve("README.md"), "baseline\n");
        run(root, "add", "README.md");
        run(root, "commit", "-m", "baseline");
        return root;
    }

    /**
     * Asks Git itself for the absolute common directory of the checkout, as a real path.
     */
    private static Path askedOfGit(Path root) throws Exception {
        return Path.of(GitProcessRunner.run(root, "rev-parse", "--path-format=absolute", "--git-common-dir").trim()).toRealPath();
    }

    /**
     * Reads the common directory of the checkout from the on-disk layout, as a real path.
     */
    private static Path readFromDisk(Path root) throws Exception {
        return GitRepositoryLayout.commonDirectory(root).orElseThrow().toRealPath();
    }

    /**
     * Creates a symbolic link to the target, skipping the test on a machine that cannot create one.
     */
    private static Path symbolicLink(Path link, Path target) {
        try {
            return Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException | SecurityException cannotLink) {
            assumeTrue(false, "this machine cannot create symbolic links: " + cannotLink);
            return link;
        }
    }

    // endregion
}
