package org.synesis.workspace.application.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.synesis.workspace.test.TestGit.run;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.workspace.lifecycle.process.GitProcessRunner;

/**
 * Holds the one-process reading of a checkout's branch and commit to what the two separate Git
 * questions answer, and the ancestor check to Git's own.
 */
class ProviderWorktreeGitFactsTest {

    // region Tests

    /**
     * One Git question gives the same branch and commit as the two questions it replaces, for the main checkout and a
     * linked worktree.
     */
    @Test
    void oneQuestionAnswersWhatTheBranchAndTheCommitQuestionsAnswer(@TempDir Path temp) throws Exception {
        Path main = repository(temp.resolve("repo"));
        Path linked = temp.resolve("linked");
        run(main, "worktree", "add", "-b", "synesis/session-1", linked.toString());

        assertSameAsTheTwoQuestions(main);
        assertSameAsTheTwoQuestions(linked);
        assertEquals("synesis/session-1", ProviderWorktreeGitFacts.head(linked).branch(), "a branch name keeps its slashes");

        String advanced = commit(linked, "work.txt", "work\n");
        assertSameAsTheTwoQuestions(linked);
        assertEquals(advanced, ProviderWorktreeGitFacts.head(linked).commit());
    }

    /**
     * A checkout on no branch or with no commit is not answered.
     */
    @Test
    void aCheckoutOnNoBranchOrWithNoCommitIsNotAnswered(@TempDir Path temp) throws Exception {
        Path detached = repository(temp.resolve("detached"));
        run(detached, "checkout", "--detach");
        assertThrows(Exception.class, () -> ProviderWorktreeGitFacts.head(detached), "a detached HEAD is on no branch");

        Path unborn = Files.createDirectories(temp.resolve("unborn"));
        run(unborn, "init");
        assertThrows(Exception.class, () -> ProviderWorktreeGitFacts.head(unborn), "a branch without a commit has no commit to report");
    }

    /**
     * A branch that shares its name with a tag still yields the branch name.
     */
    @Test
    void aBranchThatSharesItsNameWithATagStillYieldsTheBranchName(@TempDir Path temp) throws Exception {
        Path main = repository(temp.resolve("repo"));
        run(main, "tag", "release");
        run(main, "checkout", "-b", "release");

        assertEquals("release", ProviderWorktreeGitFacts.head(main).branch());
    }

    /**
     * A detached head is refused with the workspace head unavailable code.
     */
    @Test
    void aDetachedHeadIsRefusedAsWorkspaceHeadUnavailable(@TempDir Path temp) throws Exception {
        Path detached = repository(temp.resolve("detached"));
        run(detached, "checkout", "--detach");

        java.io.IOException refused = assertThrows(java.io.IOException.class, () -> ProviderWorktreeGitFacts.head(detached));
        assertEquals("WORKSPACE_HEAD_UNAVAILABLE", refused.getMessage());
    }

    /**
     * The ancestor check agrees with Git, and an unknown or unreachable commit is not an ancestor.
     */
    @Test
    void theAncestorCheckAgreesWithGitWhetherOrNotGitIsAsked(@TempDir Path temp) throws Exception {
        Path main = repository(temp.resolve("repo"));
        String base = GitProcessRunner.run(main, "rev-parse", "HEAD").trim();
        Path linked = temp.resolve("linked");
        run(main, "worktree", "add", "-b", "feature", linked.toString());

        assertTrue(ProviderWorktreeGitFacts.isBaseAncestor(linked, base, base), "a commit is its own ancestor");
        assertEquals(GitProcessRunner.isAncestor(linked, base, "HEAD"), ProviderWorktreeGitFacts.isBaseAncestor(linked, base, base));

        String advanced = commit(linked, "work.txt", "work\n");
        assertTrue(ProviderWorktreeGitFacts.isBaseAncestor(linked, base, advanced), "the base stays an ancestor after the lane commits");
        assertFalse(ProviderWorktreeGitFacts.isBaseAncestor(main, advanced, base), "a commit the checkout has not reached is not its ancestor");
        assertFalse(ProviderWorktreeGitFacts.isBaseAncestor(linked, "not-a-commit", advanced));
        assertFalse(ProviderWorktreeGitFacts.isBaseAncestor(linked, "0".repeat(40), advanced));
    }

    /**
     * Only a whole path that Synesis writes counts as its own change, not a user file whose name only looks like it.
     */
    @Test
    void onlyAWholePathSynesisWritesCountsAsItsOwnChange() {
        assertTrue(ProviderWorktreeGitFacts.isManagedStatusLine("?? .synesis/local/workspace-binding.json"));
        assertTrue(ProviderWorktreeGitFacts.isManagedStatusLine(" M .claude/settings.json"));
        assertTrue(ProviderWorktreeGitFacts.isManagedStatusLine("?? .codex/hooks.json"));
        assertTrue(ProviderWorktreeGitFacts.isManagedStatusLine("?? src/__pycache__/app.cpython-312.pyc"));
        assertFalse(ProviderWorktreeGitFacts.isManagedStatusLine(" M notes.synesis"), "a user file named like the folder is the user's");
        assertFalse(ProviderWorktreeGitFacts.isManagedStatusLine("?? docs/.claude/settings.json"), "a hook file name below the root is the user's");
        assertFalse(ProviderWorktreeGitFacts.isManagedStatusLine(" M src/my.synesis/x.txt"));
        assertFalse(ProviderWorktreeGitFacts.isManagedStatusLine(" M README.md"));
    }

    /**
     * A one-letter status is read at its fixed columns in a real worktree, so a modified tracked file counts as the
     * user's work.
     */
    @Test
    void aSingleLetterStatusIsReadAtItsFixedColumnsInARealWorktree(@TempDir Path temp) throws Exception {
        Path main = repository(temp.resolve("repo"));
        Files.writeString(main.resolve("README.md"), "changed\n");
        var binding = new ProviderSessionBindingService.Binding(2, "session-s", "p", "n", "codex", "f", "sup", "w", "wt", main.toString(), main.toString(), "main", "0".repeat(40), null,
                "ALLOCATED", "VERIFIED", "WORKTREE_VERIFIED", "BOUND", 0L, 0L, 0L, "VERIFIED", 1, null);
        assertTrue(ProviderWorktreeGitFacts.hasConfirmedUncommittedWork(binding), "a modified tracked file is user work");
        assertFalse(ProviderWorktreeGitFacts.isWorktreeClean(binding));
    }

    // endregion

    // region Helpers

    /**
     * Creates a Git repository with one commit.
     */
    private static Path repository(Path root) throws Exception {
        Files.createDirectories(root);
        run(root, "init");
        run(root, "config", "user.name", "Test User");
        run(root, "config", "user.email", "test@example.com");
        commit(root, "README.md", "baseline\n");
        return root;
    }

    /**
     * Commits a file with the content and returns the new commit.
     */
    private static String commit(Path root, String file, String content) throws Exception {
        Files.writeString(root.resolve(file), content);
        run(root, "add", file);
        run(root, "commit", "-m", "change " + file);
        return GitProcessRunner.run(root, "rev-parse", "HEAD").trim();
    }

    /**
     * Asserts that the single head question gives the same branch and commit as asking Git for each.
     */
    private static void assertSameAsTheTwoQuestions(Path checkout) throws Exception {
        ProviderWorktreeGitFacts.Head head = ProviderWorktreeGitFacts.head(checkout);
        assertEquals(GitProcessRunner.run(checkout, "symbolic-ref", "--short", "HEAD").trim(), head.branch());
        assertEquals(GitProcessRunner.run(checkout, "rev-parse", "HEAD").trim(), head.commit());
    }

    // endregion
}
