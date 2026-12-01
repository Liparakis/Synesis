package org.synesis.workspace.lifecycle.process;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.synesis.workspace.test.TestGit;

/**
 * ADR-0104 adversarial item 10: a lane's {@code .git} file is rewritten to point at a directory holding a hostile
 * {@code config}; Synesis's own Git on that lane must ignore the file and run no program from it.
 */
class GitWorktreeBindingTest {

    // region Constants

    /**
     * Directory name of the control checkout under the scratch base.
     */
    private static final String CONTROL_DIRECTORY = "control";

    /**
     * Directory name of the lane worktree under the scratch base.
     */
    private static final String LANE_DIRECTORY = "lane";

    /**
     * File committed in the control checkout and edited in the lane.
     */
    private static final String TRACKED_FILE = "a.txt";

    // endregion

    // region Tests

    /**
     * Proves that where plain Git runs a hostile clean filter named by a redirected .git file, Synesis's Git ignores the file and runs no program.
     */
    @Test
    void aRedirectedGitFileDoesNotMakeSynesisRunAProgramFromItsConfig() throws Exception {
        assumeFalse(System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"), "the hostile filter is a POSIX shell command");
        var base = Files.createTempDirectory("synesis-binding-").toRealPath();
        var control = base.resolve(CONTROL_DIRECTORY);
        Files.createDirectories(control);
        TestGit.run(control, "init", "-q", "-b", "main");
        Files.writeString(control.resolve(TRACKED_FILE), "one\n");
        TestGit.run(control, "add", TRACKED_FILE);
        TestGit.run(control, "commit", "-q", "-m", "first");
        var lane = base.resolve(LANE_DIRECTORY);
        TestGit.run(control, "worktree", "add", "-q", "--detach", lane.toString());
        String laneHead = TestGit.output(lane, "rev-parse", "HEAD");
        GitProcessRunner.trustControlRoot(control);

        // The attack: a repository in the lane whose config names a clean filter that runs a program, a .gitattributes
        // that applies it, and a .git file that points at it
        var marker = base.resolve("pwned");
        var hostile = base.resolve("hostile");
        Files.createDirectories(hostile);
        rawGit(hostile, "init", "-q");
        rawGit(hostile, "config", "filter.x.clean", "touch " + marker + "; cat");
        Files.writeString(lane.resolve(".gitattributes"), "* filter=x\n");
        Files.writeString(lane.resolve(TRACKED_FILE), "two\n");
        Files.writeString(lane.resolve(".git"), "gitdir: " + hostile.resolve(".git") + "\n");

        // Control experiment: plain Git believes the file and runs the program
        rawGit(lane, "add", TRACKED_FILE);
        assertTrue(Files.exists(marker), "plain Git must run the hostile filter, or this test proves nothing");
        Files.delete(marker);

        // Synesis's Git names the Git directory from the control side and ignores the file
        TestGit.run(lane, "add", TRACKED_FILE);
        assertFalse(Files.exists(marker), "Synesis ran a program from the redirected configuration");
        assertEquals(laneHead, TestGit.output(lane, "rev-parse", "HEAD"));
        assertTrue(TestGit.output(lane, "status", "--porcelain").contains(TRACKED_FILE));
    }

    /**
     * Proves the administrative directory of a lane is found from the control checkout, and a directory that is no lane of it has none.
     */
    @Test
    void administrativeDirectoryComesFromTheControlSide() throws Exception {
        var base = Files.createTempDirectory("synesis-binding-admin-").toRealPath();
        var control = base.resolve(CONTROL_DIRECTORY);
        Files.createDirectories(control);
        TestGit.run(control, "init", "-q", "-b", "main");
        Files.writeString(control.resolve(TRACKED_FILE), "one\n");
        TestGit.run(control, "add", TRACKED_FILE);
        TestGit.run(control, "commit", "-q", "-m", "first");
        var lane = base.resolve(LANE_DIRECTORY);
        TestGit.run(control, "worktree", "add", "-q", "--detach", lane.toString());
        var stranger = Files.createDirectories(base.resolve("stranger"));

        assertEquals(control.resolve(".git/worktrees/lane"), GitWorktreeBinding.administrativeDirectory(control.resolve(".git"), lane).orElseThrow());
        assertTrue(GitWorktreeBinding.administrativeDirectory(control.resolve(".git"), stranger).isEmpty());
    }

    /**
     * Proves a checkout that imitates lane storage cannot be trusted as a control root, so a directory it claims is not bound.
     */
    @Test
    void aControlCheckoutUnderLaneStorageIsNeverTrusted() throws Exception {
        var base = Files.createTempDirectory("synesis-binding-lanes-").toRealPath();
        var imitation = Files.createDirectories(base.resolve("Synesis").resolve("workspaces").resolve("p").resolve("worktrees").resolve(LANE_DIRECTORY));
        TestGit.run(imitation, "init", "-q", "-b", "main");
        var claimed = base.resolve("claimed");
        Files.createDirectories(claimed);
        Files.createDirectories(imitation.resolve(".git/worktrees/x"));
        Files.writeString(imitation.resolve(".git/worktrees/x/gitdir"), claimed.resolve(".git") + "\n");
        Files.writeString(claimed.resolve(".git"), "gitdir: " + imitation.resolve(".git/worktrees/x") + "\n");

        GitProcessRunner.trustControlRoot(imitation);

        assertTrue(GitWorktreeBinding.of(claimed) == null);
    }

    // endregion

    // region Helpers

    /**
     * Runs plain Git, unprotected by Synesis, in the directory and fails the test on a non-zero exit.
     */
    private static void rawGit(Path directory, String... arguments) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("git", "-C", directory.toString()));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(60, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), command + " -> " + output);
    }

    // endregion
}
