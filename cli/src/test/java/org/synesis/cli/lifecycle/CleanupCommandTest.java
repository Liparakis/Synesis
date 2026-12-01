package org.synesis.cli.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.cli.SynesisCli;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.lifecycle.CleanupCommand;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.cli.terminal.ConsoleTerminal;
import org.synesis.cli.terminal.StatusRenderer;
import org.synesis.link.onboarding.Onboarding;
import org.synesis.workspace.application.ProjectApplicationService;

/**
 * Exercises cleanup command safety checks and reported outcomes.
 */
class CleanupCommandTest {

    // region Helpers

    /**
     * Builds a runtime that writes to isolated buffers, with its onboarding profile in the given directory.
     */
    private static Invocation createInvocation(Path profile) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var terminal = new ConsoleTerminal(stream(out), stream(err));
        var renderer = new StatusRenderer(terminal);
        var runtime = new CliRuntime(new Onboarding(profile, renderer), terminal);
        return new Invocation(runtime, out, err);
    }

    /**
     * Wraps a byte buffer in a UTF-8 print stream that flushes on every line.
     */
    private static PrintStream stream(ByteArrayOutputStream target) {
        return new PrintStream(target, true, StandardCharsets.UTF_8);
    }

    // endregion

    // region Tests

    /**
     * Proves that cleanup without the dry-run flag exits with a local-configuration error saying that execution is not
     * available.
     */
    @Test
    void failsSafelyWithoutDryRunFlag(@TempDir Path tempDir) {
        var invocation = createInvocation(tempDir);

        var command = new CleanupCommand(invocation.runtime());
        var exitCode = command.call();

        assertEquals(ExitCodes.LOCAL_CONFIGURATION, exitCode);
        assertTrue(invocation.errorOutput().contains("Cleanup execution is not available in this version"));
    }

    /**
     * Proves that a dry run on an initialized project reports the dry-run result, a ready project, no mutation and the
     * next action.
     */
    @Test
    void outputsConciseSummaryWithDryRunFlag(@TempDir Path tempDir) throws Exception {
        var projectRoot = tempDir.resolve("my-project");
        Files.createDirectories(projectRoot);
        new ProjectApplicationService().init(projectRoot);

        var invocation = createInvocation(tempDir);

        var exitCode = SynesisCli.execute(new String[]{"cleanup", "--dry-run", "--project", projectRoot.toString()}, invocation.runtime());

        assertEquals(ExitCodes.OK, exitCode);
        var stdout = invocation.output();
        assertTrue(stdout.contains("CLEANUP_RESULT=DRY_RUN"));
        assertTrue(stdout.contains("PROJECT=READY"));
        assertTrue(stdout.contains("MUTATIONS_PERFORMED=0"));
        assertTrue(stdout.contains("NEXT_ACTION=review_with_verbose_output"));
    }

    /**
     * Proves that a dry run with the JSON flag reports the dry-run result and zero mutations as JSON.
     */
    @Test
    void outputsValidJsonWithJsonFlag(@TempDir Path tempDir) throws Exception {
        var projectRoot = tempDir.resolve("my-project");
        Files.createDirectories(projectRoot);
        new ProjectApplicationService().init(projectRoot);

        var invocation = createInvocation(tempDir);

        var exitCode = SynesisCli.execute(new String[]{"cleanup", "--dry-run", "--json", "--project", projectRoot.toString()}, invocation.runtime());

        assertEquals(ExitCodes.OK, exitCode);
        var stdout = invocation.output();
        assertTrue(stdout.contains("\"cleanupResult\":\"DRY_RUN\""));
        assertTrue(stdout.contains("\"mutationsPerformed\":0"));
    }

    // endregion

    // region Types

    /**
     * Holds isolated streams and runtime for one cleanup command invocation.
     */
    private record Invocation(CliRuntime runtime, ByteArrayOutputStream out, ByteArrayOutputStream err) {

        /**
         * Returns what the command printed on standard output.
         */
        private String output() {
            return out.toString(StandardCharsets.UTF_8);
        }

        /**
         * Returns what the command printed on standard error.
         */
        private String errorOutput() {
            return err.toString(StandardCharsets.UTF_8);
        }
    }

    // endregion
}
