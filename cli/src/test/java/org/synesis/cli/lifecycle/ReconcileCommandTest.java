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
import org.synesis.cli.command.lifecycle.ReconcileCommand;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.cli.terminal.ConsoleTerminal;
import org.synesis.cli.terminal.StatusRenderer;
import org.synesis.link.onboarding.Onboarding;
import org.synesis.workspace.application.ProjectApplicationService;

/**
 * Exercises reconciliation command inputs and bounded outcomes.
 */
class ReconcileCommandTest {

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
     * Proves that reconcile without a mode flag exits with a local-configuration error saying that execution is not
     * available.
     */
    @Test
    void failsSafelyWithoutModeFlag(@TempDir Path tempDir) {
        var invocation = createInvocation(tempDir);
        var command = new ReconcileCommand(invocation.runtime());
        var exitCode = command.call();

        assertEquals(ExitCodes.LOCAL_CONFIGURATION, exitCode);
        assertTrue(invocation.errorOutput().contains("Reconciliation execution is not available in this version"));
    }

    /**
     * Proves that a dry run on an initialized project succeeds, reports the dry-run result and performs no mutation.
     */
    @Test
    void outputsDryRunSummaryWithDryRunFlag(@TempDir Path tempDir) throws Exception {
        var projectRoot = tempDir.resolve("my-project");
        Files.createDirectories(projectRoot);
        new ProjectApplicationService().init(projectRoot);

        var invocation = createInvocation(tempDir);
        var exitCode = SynesisCli.execute(new String[]{"reconcile", "--dry-run", "--project", projectRoot.toString()}, invocation.runtime());

        assertEquals(ExitCodes.OK, exitCode);
        var stdout = invocation.output();
        assertTrue(stdout.contains("RECONCILIATION_RESULT=DRY_RUN"));
        assertTrue(stdout.contains("MUTATIONS_PERFORMED=0"));
    }

    // endregion

    // region Types

    /**
     * Holds isolated streams and runtime for one reconciliation invocation.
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
