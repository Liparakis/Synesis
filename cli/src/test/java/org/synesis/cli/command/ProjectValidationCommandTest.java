package org.synesis.cli.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.cli.command.CliHarness.Result;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.workspace.application.ProjectApplicationService;

/**
 * What the operator sets, sees and clears of the command that gates integration (ADR-0104): the decision is signed with
 * the operator key, kept in the log, and the project file stops being where it is written.
 */
class ProjectValidationCommandTest {

    // region Constants

    /**
     * The CLI profile directory name, relative to the temporary directory.
     */
    private static final String PROFILE = "cli-profile";

    /**
     * The operator passphrase typed at each prompt.
     */
    static final String PASSPHRASE = "a long enough passphrase";

    // endregion

    // region Fields

    /**
     * The directory that holds the projects and the profile.
     */
    @TempDir
    Path tmp;

    /**
     * The project metadata file, which must stay untouched by a decision.
     */
    private Path projectFile;

    /**
     * The project root, as the path string the commands take.
     */
    private String project;

    // endregion

    // region Setup

    /**
     * Initializes a project in a fresh directory before each test.
     */
    @BeforeEach
    void initProject() throws Exception {
        var root = Files.createDirectories(tmp.resolve("project"));
        projectFile = new ProjectApplicationService().init(root).location().metadataFile();
        project = root.toString();
    }

    // endregion

    // region Tests

    /**
     * Proves that setting a validation command signs a policy decision and that show prints the command, its directory,
     * its timeout and whether it also runs in the lane.
     */
    @Test
    void setThenShowPrintsTheCommandItsDirectoryItsTimeoutAndWhetherItRunsInTheLane() throws Exception {
        var set = run("project", "validation", "set", "--project", project, "--", "git", "status");

        assertEquals(0, set.exit(), set.toString());
        assertTrue(set.stdout().contains("VALIDATION=DECLARED"), set.toString());
        assertTrue(set.stdout().contains("POLICY_BASELINE=SIGNED"), set.toString());
        assertTrue(set.stdout().stream().anyMatch(line -> line.matches("POLICY_REVISION=\\d+")), set.toString());
        assertTrue(set.stdout().stream().anyMatch(line -> line.matches("DECISION_ENTRY=\\d+")), set.toString());

        var shown = run("project", "validation", "show", "--project", project);

        assertEquals(0, shown.exit(), shown.toString());
        shown.assertIs(0, List.of("VALIDATION=DECLARED", "~VALIDATION_ARGV=\\[\\s*\"git\",\\s*\"status\"\\s*\\]", "VALIDATION_DIRECTORY=.",
                "VALIDATION_TIMEOUT_SECONDS=120", "VALIDATION_ALSO_IN_LANE=false"), List.of());
    }

    /**
     * Proves that setting a validation command prints no project-file line and leaves the project file unchanged.
     */
    @Test
    void settingNoLongerPrintsOrCausesAProjectFileChange() throws Exception {
        var before = Files.readString(projectFile);

        var set = run("project", "validation", "set", "--project", project, "--", "git", "status");

        assertEquals(0, set.exit(), set.toString());
        assertTrue(set.stdout().stream().noneMatch(line -> line.startsWith("PROJECT_FILE_")), "the removed lines (ADR-0104, owner's decision 4): " + set);
        assertEquals(before, Files.readString(projectFile), "the project file is no longer written");
    }

    /**
     * Proves that a custom timeout, directory and also-in-lane flag are stored and shown.
     */
    @Test
    void timeoutDirectoryAndAlsoInLaneAreReflected() throws Exception {
        var set = run("project", "validation", "set", "--project", project, "--timeout", "5", "--directory", "sub", "--also-in-lane", "--", "git", "log");

        assertEquals(0, set.exit(), set.toString());

        var shown = run("project", "validation", "show", "--project", project);

        assertTrue(shown.stdout().contains("VALIDATION_DIRECTORY=sub"), shown.toString());
        assertTrue(shown.stdout().contains("VALIDATION_TIMEOUT_SECONDS=5"), shown.toString());
        assertTrue(shown.stdout().contains("VALIDATION_ALSO_IN_LANE=true"), shown.toString());
    }

    /**
     * Proves that clearing removes the validation command, so show reports none.
     */
    @Test
    void clearRemovesTheCommand() throws Exception {
        run("project", "validation", "set", "--project", project, "--", "git", "status");

        var cleared = run("project", "validation", "clear", "--project", project);

        assertEquals(0, cleared.exit(), cleared.toString());
        assertEquals("VALIDATION=NONE", cleared.stdout().getFirst());
        var shown = run("project", "validation", "show", "--project", project);
        shown.assertIs(0, List.of("VALIDATION=NONE"), List.of());
    }

    /**
     * Proves that out-of-range timeouts and directories outside the project are refused, leave the project file
     * unchanged and create no operator key.
     */
    @Test
    void aTimeoutOutOfRangeAndADirectoryOutsideTheProjectAreRefusedAndNothingIsSigned() throws Exception {
        var before = Files.readString(projectFile);

        for (String[] invalid : new String[][] {
                {"--timeout", "0"}, {"--timeout", "3601"}, {"--timeout", "-1"}, {"--directory", ".."}, {"--directory", "../elsewhere"}, {"--directory", "/abs"}}) {
            String[] arguments = new String[5 + invalid.length + 3];
            arguments[0] = "project";
            arguments[1] = "validation";
            arguments[2] = "set";
            arguments[3] = "--project";
            arguments[4] = project;
            System.arraycopy(invalid, 0, arguments, 5, invalid.length);
            arguments[5 + invalid.length] = "--";
            arguments[6 + invalid.length] = "git";
            arguments[7 + invalid.length] = "status";

            var refused = run(arguments);

            assertTrue(refused.exit() != 0, String.join(" ", invalid) + " " + refused);
            assertEquals(before, Files.readString(projectFile), String.join(" ", invalid));
        }
        assertFalse(Files.exists(Path.of(project, ".synesis", "local", "profile", "operator", "operator.key")), "a refused command creates no key");
    }

    /**
     * Proves that setting with no command is a usage error and leaves the project file unchanged.
     */
    @Test
    void setWithoutACommandIsAUsageError() throws Exception {
        var before = Files.readString(projectFile);

        var refused = run("project", "validation", "set", "--project", project);

        assertEquals(ExitCodes.USAGE, refused.exit(), refused.toString());
        assertEquals(before, Files.readString(projectFile));
    }

    /**
     * Proves that a set in a Git project makes no commit and leaves the tracked project file clean, and that repeating
     * an unchanged decision writes no entry.
     */
    @Test
    void aSetInAGitProjectMakesNoCommitAndRepeatingItWritesNothing() throws Exception {
        var root = Files.createDirectories(tmp.resolve("git-project"));
        git(root, "init");
        Files.writeString(root.resolve("README.md"), "base\n");
        git(root, "add", "README.md");
        git(root, "commit", "-m", "base");
        new ProjectApplicationService().init(root);
        var head = git(root, "rev-parse", "HEAD");
        var git = root.toString();

        var set = run("project", "validation", "set", "--project", git, "--", "git", "status");

        assertEquals(0, set.exit(), set.toString());
        assertEquals(head, git(root, "rev-parse", "HEAD"), "Synesis no longer commits the project file for a decision");
        assertTrue(set.stdout().stream().noneMatch(line -> line.startsWith("PROJECT_FILE_")), set.toString());
        assertEquals("", git(root, "status", "--porcelain", "--", ".synesis/project.json"), "the tracked project file is left untouched");

        var again = run("project", "validation", "set", "--project", git, "--", "git", "status");

        assertEquals(0, again.exit(), again.toString());
        assertTrue(again.stdout().stream().noneMatch(line -> line.startsWith("DECISION_ENTRY=")), "an unchanged decision writes no entry: " + again);
        assertTrue(again.stdout().contains("VALIDATION=DECLARED"), again.toString());
    }

    // endregion

    // region Helpers

    /**
     * Runs a CLI command at a terminal where the operator types the passphrase twice.
     */
    private Result run(String... arguments) {
        return CliHarness.runTyping(tmp.resolve(PROFILE), List.of(PASSPHRASE, PASSPHRASE), arguments);
    }

    /**
     * Runs Git in a project root with a fixed identity, asserts success and returns its trimmed output.
     */
    private static String git(Path root, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-C", root.toString(), "-c", "user.name=Test", "-c", "user.email=test@example.invalid"));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertEquals(0, process.waitFor(), String.join(" ", command) + "\n" + output);
        return output;
    }

    // endregion
}
