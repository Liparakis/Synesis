package org.synesis.cli.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.cli.terminal.ConsoleTerminal;
import org.synesis.cli.terminal.StatusRenderer;
import org.synesis.link.onboarding.Onboarding;
import picocli.CommandLine;

/**
 * Tests the short-lived URI activation command as an argv boundary.
 */
final class OpenCommandTest {

    // region Helpers

    /**
     * Wraps a byte buffer in a UTF-8 print stream that flushes on every line.
     */
    private static PrintStream stream(ByteArrayOutputStream target) {
        return new PrintStream(target, true, StandardCharsets.UTF_8);
    }

    // endregion

    // region Tests

    /**
     * Proves that the single URI argument reaches the dispatcher unchanged and the project-selection result is printed.
     */
    @Test
    void forwardsOneArgumentByteForByteWithoutChoosingAProject() throws Exception {
        var profile = Files.createTempDirectory("synesis-open-test").resolve("profile");
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var terminal = new ConsoleTerminal(stream(out), stream(err));
        var runtime = new CliRuntime(new Onboarding(profile, new StatusRenderer(terminal)), terminal);
        var received = new AtomicReference<String>();
        var uri = "synesis://join/a%2Fb?x=a%26b+%25#frag with & | ;";
        var command = new OpenCommand(runtime, (ignored, supplied) -> {
            received.set(supplied);
            return Map.of("ok", true, "state", "PROJECT_SELECTION_REQUIRED");
        });

        assertEquals(ExitCodes.OK, new CommandLine(command).execute(uri));
        assertEquals(uri, received.get());
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("SYNESIS_OPEN_RESULT=PROJECT_SELECTION_REQUIRED"));
        assertTrue(err.toString(StandardCharsets.UTF_8).isEmpty());
    }

    /**
     * Proves that no argument and two arguments are both usage errors.
     */
    @Test
    void requiresExactlyOneUriArgument() throws Exception {
        var profile = Files.createTempDirectory("synesis-open-arity").resolve("profile");
        var terminal = new ConsoleTerminal();
        var runtime = new CliRuntime(new Onboarding(profile, new StatusRenderer(terminal)), terminal);
        var command = new OpenCommand(runtime, (ignored, supplied) -> Map.of("ok", true, "state", "DISPATCHED"));

        assertEquals(ExitCodes.USAGE, new CommandLine(command).execute());
        assertEquals(ExitCodes.USAGE, new CommandLine(command).execute("synesis://a", "synesis://b"));
    }

    /**
     * Proves that an unresolved URI maps to the local-configuration exit code.
     */
    @Test
    void mapsUnresolvedRoutingToBoundedFailure() throws Exception {
        var profile = Files.createTempDirectory("synesis-open-unresolved").resolve("profile");
        var terminal = new ConsoleTerminal();
        var runtime = new CliRuntime(new Onboarding(profile, new StatusRenderer(terminal)), terminal);
        var command = new OpenCommand(runtime, (ignored, supplied) -> Map.of("ok", true, "state", "URI_UNRESOLVED"));

        assertEquals(ExitCodes.LOCAL_CONFIGURATION, new CommandLine(command).execute("synesis://join/invalid"));
    }

    // endregion
}
