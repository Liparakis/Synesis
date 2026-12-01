package org.synesis.cli.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.cli.SynesisCli;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.cli.terminal.ConsoleTerminal;
import org.synesis.cli.terminal.StatusRenderer;
import org.synesis.link.onboarding.Onboarding;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.lifecycle.cleanup.inventory.LifecyclePathVerifier;

/**
 * Verifies the bounded lifecycle mutation command contract.
 */
class Slice2MutationBoundaryTest {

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

    /**
     * Returns the plan identifier from the PLAN= line of a prepare output, or an empty string when there is none.
     */
    private static String extractPlanId(String output) {
        for (String line : output.lines().toList()) {
            if (line.startsWith("PLAN=")) {
                return line.substring("PLAN=".length()).trim();
            }
        }
        return "";
    }

    /**
     * Hashes every regular file under a root with SHA-256, keyed by its path relative to the root.
     */
    private static Map<Path, String> captureDirectoryState(Path root) throws Exception {
        var state = new HashMap<Path, String>();
        var md = MessageDigest.getInstance("SHA-256");
        try (var stream = Files.walk(root)) {
            for (Path path : stream.filter(Files::isRegularFile).toList()) {
                var bytes = Files.readAllBytes(path);
                var hash = HexFormat.of().formatHex(md.digest(bytes));
                state.put(root.relativize(path), hash);
            }
        }
        return state;
    }

    // endregion

    // region Tests

    /**
     * Proves that preparing and executing a cleanup plan succeeds and leaves the control checkout byte-identical, with
     * the event log unmodified.
     */
    @Test
    void provesControlCheckoutAndDurableStatePreservedDuringExecute(@TempDir Path tempDir) throws Exception {
        var projectRoot = tempDir.resolve("boundary-project");
        Files.createDirectories(projectRoot);
        new ProjectApplicationService().init(projectRoot);

        var sessionsDir = projectRoot.resolve(".synesis/local/sessions");
        Files.createDirectories(sessionsDir);
        var sessionFile = sessionsDir.resolve("codex-dummy.json");
        Files.writeString(sessionFile, "{\"sessionId\":\"s1\"}");

        var snapshotsDir = projectRoot.resolve(".synesis/local/snapshots");
        Files.createDirectories(snapshotsDir);
        var snapshotFile = snapshotsDir.resolve("task-1.json");
        Files.writeString(snapshotFile, "{\"taskId\":\"t1\"}");

        // Create an eligible disposable temp file under external workspace root
        var workspaceRoot = LifecyclePathVerifier.resolveWorkspaceRoot(projectRoot);
        var tempDirSub = workspaceRoot.resolve("tmp-sub");
        Files.createDirectories(tempDirSub);
        var disposableTempFile = tempDirSub.resolve("expired.tmp-1");
        Files.writeString(disposableTempFile, "disposable content");

        var beforeControlState = captureDirectoryState(projectRoot);

        var prepInv = createInvocation(tempDir);
        var prepCode = SynesisCli.execute(new String[]{"cleanup", "--prepare", "--project", projectRoot.toString()}, prepInv.runtime());
        assertEquals(ExitCodes.OK, prepCode);
        var prepOut = prepInv.output();
        assertTrue(prepOut.contains("CLEANUP_RESULT=PLAN_PREPARED"));

        var planId = extractPlanId(prepOut);

        var execInv = createInvocation(tempDir);
        var execCode = SynesisCli.execute(new String[]{"cleanup", "--execute", planId, "--project", projectRoot.toString()}, execInv.runtime());
        assertEquals(ExitCodes.OK, execCode);
        var execOut = execInv.output();
        assertTrue(execOut.contains("CLEANUP_RESULT=SUCCESS"));

        var afterControlState = captureDirectoryState(projectRoot);

        assertEquals(beforeControlState, afterControlState, "CONTROL_CHECKOUT_MODIFIED must be false");
        assertTrue(execOut.contains("CONTROL_CHECKOUT_MODIFIED=false"));
        assertTrue(execOut.contains("EVENT_LOG_MODIFIED=false"));
    }

    // endregion

    // region Types

    /**
     * Holds isolated streams and runtime for one mutation invocation.
     */
    private record Invocation(CliRuntime runtime, ByteArrayOutputStream out, ByteArrayOutputStream err) {

        /**
         * Returns what the command printed on standard output.
         */
        private String output() {
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    // endregion
}
