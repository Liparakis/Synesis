package org.synesis.cli.project;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.synesis.cli.SynesisCli;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.cli.terminal.ConsoleTerminal;
import org.synesis.cli.terminal.StatusRenderer;
import org.synesis.link.onboarding.Onboarding;

/**
 * Verifies the user-facing Git precondition for project initialization.
 */
final class InitCommandTest {

    // region Fields

    /**
     * The temporary directory that serves as the project root and holds the profile.
     */
    private Path root;

    // endregion

    // region Helpers

    /**
     * Wraps a byte buffer in a UTF-8 print stream that flushes on every line.
     */
    private static PrintStream stream(ByteArrayOutputStream target) {
        return new PrintStream(target, true, StandardCharsets.UTF_8);
    }

    // endregion

    // region Setup

    /**
     * Creates the temporary project root before each test.
     */
    @BeforeEach
    void setUp() throws Exception {
        root = Files.createTempDirectory("synesis-cli-init-");
    }

    /**
     * Deletes the temporary project root, ignoring files that cannot be removed.
     */
    @AfterEach
    void tearDown() throws Exception {
        if (root != null) {
            try (var paths = Files.walk(root)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (java.io.IOException ignored) {
                        // Best-effort cleanup for the isolated fixture
                    }
                });
            }
        }
    }

    // endregion

    // region Tests

    /**
     * ADR-0103 stage 1: init names the steps that make Synesis useful (connect an agent, start it, look at
     * what happens), not the constraint command it named before, and writes no instruction file (decision 9).
     */
    @Test
    void initPrintsTheRightNextStepsAndWritesNoInstructionFile() throws Exception {
        org.synesis.workspace.lifecycle.process.GitProcessRunner.run(root, "init", "-q");
        var output = new ByteArrayOutputStream();
        var terminal = new ConsoleTerminal(stream(output), stream(new ByteArrayOutputStream()));
        var runtime = new CliRuntime(new Onboarding(root.resolve("profile"), new StatusRenderer(terminal)), terminal);

        var exitCode = SynesisCli.execute(new String[]{"init", "--no-agents", "--project", root.toString()}, runtime);

        var text = output.toString(StandardCharsets.UTF_8);
        assertEquals(ExitCodes.OK, exitCode, text);
        assertTrue(text.contains("INIT_RESULT=SUCCESS"), text);
        assertTrue(text.contains("NEXT_COMMAND=synesis provider install claude"), text);
        assertTrue(text.contains("NEXT_STEP=Connect an agent to this project: synesis provider install claude (or: synesis provider install codex)"), text);
        assertTrue(text.contains("NEXT_STEP=Start the agent in this folder (claude or codex) and tell it what to do"), text);
        assertTrue(text.contains("synesis status"), text);
        assertFalse(text.contains("constraint create"), text);
        assertFalse(text.contains("INSTRUCTIONS_REMOVED"), text);
        assertFalse(Files.exists(root.resolve("AGENTS.md")));
    }

    /**
     * Proves that init reports and removes the Synesis section that an earlier version wrote into AGENTS.md, and keeps
     * the rest of the file.
     */
    @Test
    void initReportsTheOldSectionItRemovedFromAgentsMd() throws Exception {
        org.synesis.workspace.lifecycle.process.GitProcessRunner.run(root, "init", "-q");
        new org.synesis.workspace.application.ProjectApplicationService().init(root, false);
        // A project initialized by an earlier version carries the section its init wrote
        Files.writeString(root.resolve("AGENTS.md"), "# Mine\n\n<!-- SYNESIS-BEGIN -->\nold\n<!-- SYNESIS-END -->\n");
        var output = new ByteArrayOutputStream();
        var terminal = new ConsoleTerminal(stream(output), stream(new ByteArrayOutputStream()));
        var runtime = new CliRuntime(new Onboarding(root.resolve("profile"), new StatusRenderer(terminal)), terminal);

        assertEquals(ExitCodes.OK, SynesisCli.execute(new String[]{"init", "--no-agents", "--project", root.toString()}, runtime));

        var text = output.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("INSTRUCTIONS_REMOVED=AGENTS.md"), text);
        assertTrue(text.contains("NEXT_STEP=Commit the change to AGENTS.md"), text);
        assertEquals("# Mine\n", Files.readString(root.resolve("AGENTS.md")));
    }

    /**
     * Proves that init in a folder that is not a Git repository fails with GIT_REQUIRED and creates no Synesis state.
     */
    @Test
    void initFailsLoudlyBeforeCreatingSynesisStateOutsideGit() throws Exception {
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();
        var terminal = new ConsoleTerminal(stream(output), stream(errors));
        var profile = root.resolve("profile");
        var runtime = new CliRuntime(new Onboarding(profile, new StatusRenderer(terminal)), terminal);

        var exitCode = SynesisCli.execute(new String[]{"init", "--project", root.toString()}, runtime);

        assertEquals(ExitCodes.LOCAL_CONFIGURATION, exitCode);
        assertTrue(errors.toString(StandardCharsets.UTF_8).contains("ERROR_CODE=GIT_REQUIRED"));
        assertTrue(errors.toString(StandardCharsets.UTF_8).contains("requires a Git repository"));
        assertFalse(Files.exists(root.resolve(".synesis")));
    }

    // endregion
}
