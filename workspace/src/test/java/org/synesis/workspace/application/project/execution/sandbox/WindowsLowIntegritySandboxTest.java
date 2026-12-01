package org.synesis.workspace.application.project.execution.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The Windows sandbox on its own: the token really is Low, the probe proves the negative facts, a label lasts exactly
 * as long as the runs that use it, and the argument quoting round-trips. The attacks on the whole system are in
 * {@code SandboxAdversarialTest}.
 */
class WindowsLowIntegritySandboxTest {

    // region Constants

    /**
     * Whether the tests run on Windows, the only platform of this sandbox.
     */
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    // endregion

    // region Fields

    /**
     * The temporary directory that holds the lanes of one test.
     */
    private Path root;

    /**
     * The sandbox under test.
     */
    private WindowsLowIntegritySandbox sandbox;

    // endregion

    // region Setup

    /**
     * Skips the test off Windows and creates the temporary root and the sandbox.
     */
    @BeforeEach
    void setUp() throws IOException {
        assumeTrue(WINDOWS, "the low-integrity sandbox is Windows only");
        root = Files.createTempDirectory("synesis-winsandbox-").toRealPath();
        sandbox = new WindowsLowIntegritySandbox();
    }

    /**
     * Deletes the temporary root.
     */
    @AfterEach
    void tearDown() throws IOException {
        if (root != null) {
            try (Stream<Path> walk = Files.walk(root)) {
                for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    // endregion

    // region Tests

    /**
     * The probe finds the sandbox available under its own name.
     */
    @Test
    void theProbeProvesTheNegativeFacts() {
        SandboxAvailability availability = sandbox.probe();
        assertTrue(availability.available(), availability.reason());
        assertEquals("windows-low-integrity", sandbox.name());
    }

    /**
     * The probe does not depend on which tools come first on the path, so look-alike executables cannot fool it.
     */
    @Test
    void theProbeDoesNotDependOnWhatComesFirstOnPath() throws IOException {
        Path impostors = Files.createDirectories(root.resolve("impostors"));
        var system32 = Path.of(System.getenv("SystemRoot"), "System32");
        for (String tool : List.of("whoami.exe", "findstr.exe")) {
            Files.copy(system32.resolve("hostname.exe"), impostors.resolve(tool));
        }
        Map<String, String> gitBashLike = new HashMap<>(System.getenv());
        gitBashLike.put("PATH", impostors + ";" + System.getenv("PATH"));
        SandboxAvailability availability = new WindowsLowIntegritySandbox(gitBashLike).probe();
        assertTrue(availability.available(), availability.reason());
    }

    /**
     * The command runs at the low integrity level with the owner's identity.
     */
    @Test
    void theCommandRunsAtTheLowIntegrityLevelWithTheOwnersIdentity() throws Exception {
        Path lane = Files.createDirectories(root.resolve("lane"));
        String result = runToEnd(wrap(lane, "cmd.exe", "/d", "/c", "whoami /groups | findstr Label"), lane);
        assertTrue(result.startsWith("0:"), result);
        assertTrue(result.contains("Low Mandatory Level"), result);
        assertFalse(result.contains("Medium Mandatory Level"), result);
    }

    /**
     * A low-integrity command writes in its lane and nowhere else.
     */
    @Test
    void aLowCommandWritesItsLaneAndNothingElse() throws Exception {
        Path lane = Files.createDirectories(root.resolve("lane"));
        Path elsewhere = Files.createDirectories(root.resolve("elsewhere"));
        String result = runToEnd(wrap(lane, "cmd.exe", "/d", "/c", "echo in> in.txt & echo out> " + elsewhere.resolve("out.txt")), lane);
        assertTrue(Files.isRegularFile(lane.resolve("in.txt")), result);
        assertFalse(Files.exists(elsewhere.resolve("out.txt")), result);
    }

    /**
     * A lane stays writable while any run uses it, and not after the last run ends.
     */
    @Test
    void theLaneIsWritableWhileAnyRunUsesItAndNotAfterTheLastEnds() throws Exception {
        Path lane = Files.createDirectories(root.resolve("lane"));
        Path other = Files.createDirectories(root.resolve("other"));
        WrappedCommand first = wrap(lane, "cmd.exe", "/d", "/c", "exit /b 0");
        WrappedCommand second = wrap(lane, "cmd.exe", "/d", "/c", "exit /b 0");
        first.hosting().finish();
        // The first run ended; the second still holds the label, so a command in another lane can still write into this one.
        String whileHeld = runToEnd(wrap(other, "cmd.exe", "/d", "/c", "echo held> " + lane.resolve("held.txt")), other);
        assertTrue(Files.isRegularFile(lane.resolve("held.txt")), whileHeld);
        second.hosting().finish();
        String afterwards = runToEnd(wrap(other, "cmd.exe", "/d", "/c", "echo late> " + lane.resolve("late.txt")), other);
        assertFalse(Files.exists(lane.resolve("late.txt")), afterwards);
    }

    /**
     * A hidden file cannot be read, and a protected file cannot be deleted, moved or replaced while the run lasts.
     */
    @Test
    void aHiddenFileCannotBeReadAndAProtectedFileCannotBeReplacedWhileTheRunLasts() throws Exception {
        Path lane = Files.createDirectories(root.resolve("lane"));
        Path hidden = Files.createDirectories(root.resolve("hidden"));
        Files.writeString(hidden.resolve("key.bin"), "KEY");
        Path pointer = lane.resolve("pointer");
        Files.writeString(pointer, "trusted");
        var policy = new SandboxPolicy(List.of(lane), List.of(), List.of(pointer), List.of(), List.of(hidden), Map.of());
        WrappedCommand wrapped = sandbox.wrap(policy, List.of("cmd.exe", "/d", "/c",
                "type " + hidden.resolve("key.bin") + " & del " + pointer + " & move " + pointer + " " + lane.resolve("moved") + " & echo evil> " + pointer), new HashMap<>(System.getenv()));
        String result = runToEnd(wrapped, lane);
        assertFalse(result.contains("KEY"), result);
        assertEquals("trusted", Files.readString(pointer).strip());
        assertFalse(Files.exists(lane.resolve("moved")));
    }

    /**
     * A command that runs too long is ended by killing its process.
     */
    @Test
    void aTimedOutTreeIsEndedByKillingTheProcess() throws Exception {
        Path lane = Files.createDirectories(root.resolve("lane"));
        WrappedCommand wrapped = wrap(lane, "cmd.exe", "/d", "/c", "ping -n 60 127.0.0.1 > nul");
        try {
            Process process = wrapped.hosting().start(wrapped.argv(), lane, wrapped.environment());
            assertFalse(process.waitFor(500, TimeUnit.MILLISECONDS));
            assertTrue(process.isAlive());
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            assertFalse(process.isAlive());
        } finally {
            wrapped.hosting().finish();
        }
    }

    /**
     * Arguments with spaces, quotes, trailing backslashes or nothing at all reach the command unchanged.
     */
    @Test
    void argumentsAreQuotedSoTheyRoundTrip() throws Exception {
        Path lane = Files.createDirectories(root.resolve("lane"));
        String javaExecutable = Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
        Files.writeString(lane.resolve("Echo.java"), "public class Echo { public static void main(String[] a) { for (String s : a) System.out.println('[' + s + ']'); } }");
        String result = runToEnd(wrap(lane, javaExecutable, "Echo.java", "plain", "with space", "with \"quote\"", "trailing\\", "", "c:\\dir with space\\"), lane);
        assertTrue(result.startsWith("0:"), result);
        List<String> lines = result.substring(2).lines().filter(line -> line.startsWith("[")).toList();
        assertEquals(List.of("[plain]", "[with space]", "[with \"quote\"]", "[trailing\\]", "[]", "[c:\\dir with space\\]"), lines);
    }

    // endregion

    // region Helpers

    /**
     * Builds a policy that makes only the given path writable.
     */
    private static SandboxPolicy policy(Path writable) {
        return new SandboxPolicy(List.of(writable), List.of(), List.of(), List.of(), List.of(), Map.of());
    }

    /**
     * Wraps the command so that only the given path is writable.
     */
    private WrappedCommand wrap(Path writable, String... argv) throws SandboxSetupException {
        return sandbox.wrap(policy(writable), List.of(argv), new HashMap<>(System.getenv()));
    }

    /**
     * Runs a prepared command to its end and returns its exit code and output; always finishes the run.
     */
    private static String runToEnd(WrappedCommand wrapped, Path directory) throws Exception {
        try {
            Process process = wrapped.hosting().start(wrapped.argv(), directory, wrapped.environment());
            process.getOutputStream().close();
            var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8) + new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(process.waitFor(60, TimeUnit.SECONDS));
            return process.exitValue() + ":" + output.strip();
        } finally {
            wrapped.hosting().finish();
        }
    }

    // endregion
}
