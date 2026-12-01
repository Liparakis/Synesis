package org.synesis.cli.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import org.synesis.cli.SynesisCli;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.terminal.ConsoleTerminal;
import org.synesis.cli.terminal.StatusRenderer;
import org.synesis.link.onboarding.Onboarding;

/**
 * Runs one CLI invocation against in-memory streams and compares the whole observable result.
 */
final class CliHarness {

    // region Constants

    /**
     * A regular expression for the text form of a UUID, for use in a {@code ~} expectation line of {@link
     * Result#assertIs}.
     */
    static final String UUID_SHAPE = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";

    /**
     * Prevents instantiation of this static harness.
     */
    private CliHarness() {
    }

    // endregion

    // region Types

    /**
     * Everything a caller can observe from one invocation.
     *
     * @param exit   process exit code
     * @param stdout standard output lines
     * @param stderr standard error lines
     */
    record Result(int exit, List<String> stdout, List<String> stderr) {

        /**
         * Asserts the exit code and both streams. A line starting with {@code ~} is a regular expression that must match the whole line; any other line is compared exactly.
         */
        void assertIs(int expectedExit, List<String> expectedStdout, List<String> expectedStderr) {
            assertEquals(expectedExit, exit, () -> "exit; stdout=" + stdout + " stderr=" + stderr);
            assertLines("stdout", expectedStdout, stdout);
            assertLines("stderr", expectedStderr, stderr);
        }
    }

    // endregion

    // region Expectations

    /**
     * The lines of the error shape for {@link Result#assertIs}: the code, a message and a fix that say something, then
     * the legacy lines a command keeps printing.
     */
    static List<String> shaped(String code, String... legacy) {
        List<String> lines = new java.util.ArrayList<>(List.of("ERROR=" + code, "~MESSAGE=.{6,}", "~FIX=.{6,}"));
        lines.addAll(List.of(legacy));
        return lines;
    }

    // endregion

    // region Running

    /**
     * Runs one invocation against in-memory streams, with no one at the terminal to answer a prompt.
     */
    static Result run(Path profile, String... arguments) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var terminal = new ConsoleTerminal(new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        var runtime = new CliRuntime(new Onboarding(profile, new StatusRenderer(terminal)), terminal);
        var exit = SynesisCli.execute(arguments, runtime);
        return new Result(exit, lines(out), lines(err));
    }

    /**
     * Runs one invocation at a terminal where a person types the given secrets, one per prompt, in order; once they are
     * spent no one is there, as for a script. A real terminal is the only thing that answers a passphrase prompt.
     */
    static Result runTyping(Path profile, List<String> typed, String... arguments) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var console = new ConsoleTerminal(new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>(typed);
        org.synesis.cli.terminal.Terminal terminal = new org.synesis.cli.terminal.Terminal() {
            /**
             * Writes to the captured standard output.
             */
            @Override
            public java.io.PrintWriter out() {
                return console.out();
            }

            /**
             * Writes to the captured standard error.
             */
            @Override
            public java.io.PrintWriter err() {
                return console.err();
            }

            /**
             * Reads a line from the underlying console terminal.
             */
            @Override
            public String readLine() throws java.io.IOException {
                return console.readLine();
            }

            /**
             * Answers a secret prompt with the next typed secret, or null once they are spent.
             */
            @Override
            public char[] readSecret(String prompt) {
                String next = queue.poll();
                return next == null ? null : next.toCharArray();
            }
        };
        var runtime = new CliRuntime(new Onboarding(profile, new StatusRenderer(terminal)), terminal);
        var exit = SynesisCli.execute(arguments, runtime);
        return new Result(exit, lines(out), lines(err));
    }

    // endregion

    // region Helpers

    /**
     * Splits what a stream captured into its lines.
     */
    private static List<String> lines(ByteArrayOutputStream stream) {
        return stream.toString(StandardCharsets.UTF_8).lines().toList();
    }

    /**
     * Compares expected and actual lines one by one, treating a line that starts with {@code ~} as a regular
     * expression.
     */
    private static void assertLines(String stream, List<String> expected, List<String> actual) {
        assertEquals(expected.size(), actual.size(), () -> stream + " line count; actual=" + actual);
        for (int i = 0; i < expected.size(); i++) {
            var want = expected.get(i);
            var got = actual.get(i);
            if (want.startsWith("~")) {
                assertTrue(Pattern.matches(want.substring(1), got), () -> stream + " line does not match " + want + ": " + got);
            } else {
                assertEquals(want, got, stream + " line " + i);
            }
        }
    }

    // endregion
}
