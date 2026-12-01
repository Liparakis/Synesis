package org.synesis.cli.command.hook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.cli.SynesisCli;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.cli.terminal.ConsoleTerminal;
import org.synesis.cli.terminal.StatusRenderer;
import org.synesis.link.onboarding.Onboarding;

/**
 * Proves the Claude Code hook reads a bounded event and refuses, rather than buffers, one over the bound.
 */
final class HookClaudeCodeCommandProposalFixTest {

    /**
     * Exit code with which Claude Code blocks a tool call.
     */
    private static final int BLOCK_EXIT_CODE = 2;

    /**
     * Folder for the CLI profile and the uninitialized project.
     */
    @TempDir
    Path tmp;

    /**
     * An event one byte over the bound is refused with the size reason, not handed to the hook service.
     */
    @Test
    void anEventOverTheBoundIsRefused() {
        var result = run(new Filler(HookClaudeCodeCommand.MAX_EVENT_BYTES + 1L));

        assertEquals(BLOCK_EXIT_CODE, result.exit());
        assertTrue(result.stderr().contains("larger than " + HookClaudeCodeCommand.MAX_EVENT_BYTES + " bytes"), result.stderr());
    }

    /**
     * An event within the bound is read and judged as before: a Stop event outside a project lets the agent stop.
     */
    @Test
    void anEventWithinTheBoundIsStillProcessed() {
        var result = run(new ByteArrayInputStream("{\"hook_event_name\":\"Stop\"}".getBytes(StandardCharsets.UTF_8)));

        assertEquals(ExitCodes.LOCAL_CONFIGURATION, result.exit(), result.stderr());
    }

    /**
     * Runs {@code hook claude} with the given standard input, outside any initialized project.
     *
     * @param stdin the event stream
     * @return the exit code and standard error
     */
    private Result run(InputStream stdin) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var terminal = new ConsoleTerminal(new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        var runtime = new CliRuntime(new Onboarding(tmp.resolve("cli-profile"), new StatusRenderer(terminal)), terminal);
        var original = System.in;
        System.setIn(stdin);
        try {
            var exit = SynesisCli.execute(new String[] {"hook", "claude", "--project", tmp.resolve("project").toString()}, runtime);
            return new Result(exit, err.toString(StandardCharsets.UTF_8));
        } finally {
            System.setIn(original);
        }
    }

    /**
     * What a hook invocation exposes to the test.
     *
     * @param exit   the exit code
     * @param stderr everything written to standard error
     */
    private record Result(int exit, String stderr) {
    }

    /**
     * A stream of a given number of spaces, so the oversized event needs no buffer of its own.
     */
    private static final class Filler extends InputStream {

        /**
         * Bytes still to produce.
         */
        private long remaining;

        /**
         * Creates a stream of {@code length} spaces.
         *
         * @param length how many bytes it produces
         */
        Filler(long length) {
            this.remaining = length;
        }

        /**
         * Produces the next space, or the end of the stream.
         *
         * @return a space, or {@code -1} at the end
         */
        @Override
        public int read() {
            if (remaining == 0) {
                return -1;
            }

            remaining--;
            return ' ';
        }
    }
}
