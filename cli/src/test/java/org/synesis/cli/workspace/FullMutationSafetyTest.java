package org.synesis.cli.workspace;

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

/**
 * Verifies the CLI mutation boundary rejects unsafe workspace operations.
 */
class FullMutationSafetyTest {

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
     * Proves that a cleanup dry run on a project with a session and a snapshot leaves every file byte-identical and
     * reports zero mutations.
     */
    @Test
    void provesZeroRuntimeMutationDuringDryRun(@TempDir Path tempDir) throws Exception {
        var projectRoot = tempDir.resolve("fixture-project");
        Files.createDirectories(projectRoot);
        new ProjectApplicationService().init(projectRoot);

        var sessionsDir = projectRoot.resolve(".synesis/local/sessions");
        Files.createDirectories(sessionsDir);
        var sessionFile = sessionsDir.resolve("codex-dummy.json");
        Files.writeString(sessionFile,
                "{\"schemaVersion\":2,\"sessionId\":\"session-123\",\"projectId\":\"p1\",\"nodeId\":\"n1\",\"provider\":\"codex\",\"providerInstanceFingerprint\":\"fp1\",\"supervisorId\":\"s1\",\"workerId\":\"w1\",\"controlCheckoutPath\":\""
                        + projectRoot.toString().replace("\\", "\\\\")
                        + "\",\"baseCommit\":\"0123456789012345678901234567890123456789\",\"status\":\"COMPLETED\",\"createdAtEpochMillis\":1000,\"lastSeenEpochMillis\":2000,\"lastVerifiedProjectSequence\":1,\"bindingVersion\":1}");

        var snapshotsDir = projectRoot.resolve(".synesis/local/snapshots");
        Files.createDirectories(snapshotsDir);
        var snapshotFile = snapshotsDir.resolve("task-123.json");
        Files.writeString(snapshotFile, "{\"taskId\":\"task-123\"}");

        var beforeState = captureDirectoryState(projectRoot);
        var initialFileCount = beforeState.size();

        var invocation = createInvocation(tempDir);

        var exitCode = SynesisCli.execute(new String[]{"cleanup", "--dry-run", "--project", projectRoot.toString()}, invocation.runtime());

        assertEquals(ExitCodes.OK, exitCode);

        var afterState = captureDirectoryState(projectRoot);

        assertEquals(initialFileCount, afterState.size(), "FILES_DELETED must be 0");
        assertEquals(beforeState, afterState, "Filesystem state modified during dry-run");
        assertTrue(invocation.output().contains("MUTATIONS_PERFORMED=0"));
    }

    // endregion

    // region Types

    /**
     * Holds isolated streams and runtime for one safety-boundary invocation.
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
