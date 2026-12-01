package org.synesis.workspace.application.project.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.synesis.workspace.test.PortableTestCommand;

/**
 * Tests deterministic direct-process outcomes and bounded stream evidence.
 */
class ProjectProcessExecutorTest {

    // region Tests

    /**
     * A command that prints nothing and succeeds completes with no bytes read or retained.
     */
    @Test
    void noOutputSuccessIsComplete() throws Exception {
        Path root = Files.createTempDirectory("synesis-exec-empty-");
        var result = run(root, PortableTestCommand.fixture("exit"), 10);
        assertEquals(ProjectProcessExecutor.Outcome.COMPLETED, result.outcome());
        assertEquals(0, result.stdoutBytesRead());
        assertEquals(0, result.stdoutBytesRetained());
        assertFalse(result.stdoutTruncated());
        assertFalse(result.stderrTruncated());
    }

    /**
     * Commands do not inherit Python import roots from the environment.
     */
    @Test
    void workspaceCommandsDoNotInheritPythonImportRoots() {
        Map<String, String> environment = new HashMap<>();
        environment.put("PYTHONPATH", "C:/control-checkout/src");
        environment.put("PYTHONHOME", "C:/control-checkout/.venv");
        environment.put("PYTHONUSERBASE", "C:/control-checkout/user-site");
        environment.put("PATH", "C:/python;C:/windows");

        ProjectProcessExecutor.filterEnvironment(environment);

        assertFalse(environment.containsKey("PYTHONPATH"));
        assertFalse(environment.containsKey("PYTHONHOME"));
        assertFalse(environment.containsKey("PYTHONUSERBASE"));
        assertEquals("C:/python;C:/windows", environment.get("PATH"));
    }

    /**
     * A missing executable is reported as not found and does not pretend to have started.
     */
    @Test
    void missingExecutableDoesNotPretendToStart() throws Exception {
        Path root = Files.createTempDirectory("synesis-exec-missing-");
        var result = run(root, List.of("synesis-missing-executable-037"), 10);
        assertEquals(ProjectProcessExecutor.Outcome.COMMAND_EXECUTABLE_NOT_FOUND, result.outcome());
        assertEquals(0, result.stdoutBytesRead());
        assertEquals(0, result.stderrBytesRead());
        assertEquals(0, result.stdoutBytesRetained());
        assertEquals(0, result.stderrBytesRetained());
        assertFalse(result.stdoutTruncated());
        assertFalse(result.stderrTruncated());
    }

    /**
     * Standard output beyond the limit keeps its head and tail, is marked truncated, and counts every byte read.
     */
    @Test
    void stdoutOverflowRetainsHeadAndTailAndCountsAllReadBytes() throws Exception {
        Path root = Files.createTempDirectory("synesis-exec-stdout-");
        var result = run(root, PortableTestCommand.fixture("stdout", "A", "100000"), 20);
        assertEquals(ProjectProcessExecutor.Outcome.COMPLETED, result.outcome());
        assertTrue(result.stdoutBytesRead() >= 100000, result.toString());
        assertEquals(ProjectProcessExecutor.MAX_RETAINED_BYTES, result.stdoutBytesRetained());
        assertTrue(result.stdoutTruncated());
        assertTrue(result.stdout().contains(ProjectProcessExecutor.TRUNCATION_MARKER));
        assertFalse(result.stderrTruncated());
    }

    /**
     * Standard error beyond the limit keeps its head and tail, is marked truncated, and leaves standard output
     * untruncated.
     */
    @Test
    void stderrOnlyOverflowRetainsHeadAndTailAndCountsAllReadBytes() throws Exception {
        Path root = Files.createTempDirectory("synesis-exec-stderr-");
        var result = run(root, PortableTestCommand.fixture("stderr", "E", "100000"), 20);
        assertEquals(ProjectProcessExecutor.Outcome.COMPLETED, result.outcome());
        assertTrue(result.stderrBytesRead() >= 100000, result.toString());
        assertEquals(ProjectProcessExecutor.MAX_RETAINED_BYTES, result.stderrBytesRetained());
        assertTrue(result.stderrTruncated());
        assertTrue(result.stderr().contains(ProjectProcessExecutor.TRUNCATION_MARKER));
        assertFalse(result.stdoutTruncated());
    }

    /**
     * Output of exactly the limit is complete and not truncated.
     */
    @Test
    void exactLimitOutputIsCompleteWhenEofIsObserved() throws Exception {
        Path root = Files.createTempDirectory("synesis-exec-limit-");
        var result = run(root, PortableTestCommand.fixture("stdout", "L", "65536"), 20);
        assertEquals(ProjectProcessExecutor.Outcome.COMPLETED, result.outcome());
        assertEquals(65536, result.stdoutBytesRead());
        assertEquals(65536, result.stdoutBytesRetained());
        assertFalse(result.stdoutTruncated(), result.toString());
        assertFalse(result.stdout().contains(ProjectProcessExecutor.TRUNCATION_MARKER));
    }

    /**
     * Multibyte output of exactly the limit stays complete across the internal buffer boundary.
     */
    @Test
    void exactLimitMultibyteOutputRemainsCompleteAcrossInternalBufferBoundary() throws Exception {
        Path root = Files.createTempDirectory("synesis-exec-limit-utf8-");
        var result = run(root, PortableTestCommand.fixture("utf8", "16384"), 20);
        assertEquals(ProjectProcessExecutor.Outcome.COMPLETED, result.outcome());
        assertEquals(65536, result.stdoutBytesRead());
        assertEquals(65536, result.stdoutBytesRetained());
        assertFalse(result.stdoutTruncated(), result.toString());
        assertFalse(result.stdout().contains(ProjectProcessExecutor.TRUNCATION_MARKER));
        assertFalse(result.stdout().contains("\uFFFD"), result.stdout());
    }

    /**
     * Standard output and standard error written at the same time are both drained without deadlock.
     */
    @Test
    void simultaneousStreamsAreDrainedWithoutDeadlock() throws Exception {
        Path root = Files.createTempDirectory("synesis-exec-both-");
        var result = run(root, PortableTestCommand.fixture("both"), 20);
        assertEquals(ProjectProcessExecutor.Outcome.COMPLETED, result.outcome());
        assertTrue(result.stdoutBytesRead() >= 100000, result.toString());
        assertTrue(result.stderrBytesRead() >= 100000, result.toString());
        assertTrue(result.stdoutTruncated());
        assertTrue(result.stderrTruncated());
    }

    /**
     * A multibyte character cut at a retained edge does not leak a replacement character.
     */
    @Test
    void multibyteUtf8BoundaryDoesNotLeakReplacementAtRetainedEdges() throws Exception {
        Path root = Files.createTempDirectory("synesis-exec-utf8-");
        var result = run(root, PortableTestCommand.fixture("utf8-prefix", "x", "20000"), 20);
        assertEquals(ProjectProcessExecutor.Outcome.COMPLETED, result.outcome());
        assertTrue(result.stdoutTruncated());
        assertTrue(result.stdoutBytesRead() > result.stdoutBytesRetained());
        assertTrue(result.stdout().contains(ProjectProcessExecutor.TRUNCATION_MARKER));
        String aroundMarker = result.stdout().replace(ProjectProcessExecutor.TRUNCATION_MARKER, "");
        assertFalse(aroundMarker.contains("\uFFFD"), result.stdout());
    }

    /**
     * A non-zero exit keeps its exit code and error output.
     */
    @Test
    void nonZeroExitPreservesEvidence() throws Exception {
        Path root = Files.createTempDirectory("synesis-exec-nonzero-");
        var result = run(root, PortableTestCommand.fixture("fail", "failed", "7"), 10);
        assertEquals(ProjectProcessExecutor.Outcome.NON_ZERO_EXIT, result.outcome());
        assertEquals(7, result.exitCode());
        assertTrue(result.stderr().contains("failed"));
        assertTrue(result.stderrBytesRead() >= 5);
        assertFalse(result.stderrTruncated());
    }

    /**
     * A timeout keeps the partial output and ends the process tree.
     */
    @Test
    void timeoutPreservesPartialOutputAndTerminatesTree() throws Exception {
        Path root = Files.createTempDirectory("synesis-exec-timeout-");
        var result = run(root, PortableTestCommand.fixture("partial", "partial", "1", "5"), 1);
        assertEquals(ProjectProcessExecutor.Outcome.COMMAND_TIMED_OUT, result.outcome());
        assertTrue(result.stdout().contains("partial"));
        assertTrue(result.stdoutBytesRead() >= 7);
    }

    /**
     * A timeout also keeps partial output that was already truncated.
     */
    @Test
    void timeoutPreservesPartialTruncatedOutput() throws Exception {
        Path root = Files.createTempDirectory("synesis-exec-timeout-overflow-");
        var result = run(root, PortableTestCommand.fixture("partial", "T", "100000", "5"), 1);
        assertEquals(ProjectProcessExecutor.Outcome.COMMAND_TIMED_OUT, result.outcome());
        assertTrue(result.stdoutBytesRead() >= 100000, result.toString());
        assertTrue(result.stdoutTruncated(), result.toString());
        assertTrue(result.stdout().contains(ProjectProcessExecutor.TRUNCATION_MARKER));
    }

    /**
     * Cancelling a running command keeps the partial output.
     */
    @Test
    void cancellationPreservesPartialOutput() throws Exception {
        Path root = Files.createTempDirectory("synesis-exec-cancel-");
        AtomicReference<ExecutionResult> reference = new AtomicReference<>();
        var caller = new Thread(() -> reference.set(run(root, PortableTestCommand.fixture("partial", "partial", "1", "5"), 30)));
        caller.start();
        // The child is a JVM that prints and then stays alive for five seconds. The interrupt must
        // land after it has printed, and a loaded machine needs more than 250 ms to start a JVM.
        Thread.sleep(2_000);
        caller.interrupt();
        caller.join(10_000);
        assertNotNull(reference.get(), "cancelled execution did not return");
        assertEquals(ProjectProcessExecutor.Outcome.COMMAND_CANCELLED, reference.get().outcome());
        assertTrue(reference.get().stdout().contains("partial"));
    }

    /**
     * An absolute or escaping working directory is rejected.
     */
    @Test
    void rejectsAbsoluteAndEscapingWorkingDirectories() throws Exception {
        Path root = Files.createTempDirectory("synesis-exec-path-");
        var absolute = new ProjectProcessExecutor().execute(new ExecutionRequest(PortableTestCommand.fixture("exit"), root, root.toString(), 10, root));
        var escape = new ProjectProcessExecutor().execute(new ExecutionRequest(PortableTestCommand.fixture("exit"), root, "..", 10, root));
        assertEquals(ProjectProcessExecutor.Outcome.COMMAND_WORKING_DIRECTORY_INVALID, absolute.outcome());
        assertEquals(ProjectProcessExecutor.Outcome.COMMAND_WORKING_DIRECTORY_INVALID, escape.outcome());
    }

    /**
     * A missing working directory, or a link that leads outside the project, is rejected.
     */
    @Test
    void rejectsMissingAndSymlinkEscapingWorkingDirectories() throws Exception {
        Path root = Files.createTempDirectory("synesis-exec-symlink-");
        var missing = new ProjectProcessExecutor().execute(new ExecutionRequest(List.of("powershell.exe", "-NoProfile", "-Command", "exit 0"), root, "missing", 10, root));
        assertEquals(ProjectProcessExecutor.Outcome.COMMAND_WORKING_DIRECTORY_INVALID, missing.outcome());
        Path outside = Files.createTempDirectory("synesis-exec-outside-");
        Path link = root.resolve("link");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException failure) {
            return;
        }
        var escaped = new ProjectProcessExecutor().execute(new ExecutionRequest(List.of("powershell.exe", "-NoProfile", "-Command", "exit 0"), root, "link", 10, root));
        assertEquals(ProjectProcessExecutor.Outcome.COMMAND_WORKING_DIRECTORY_INVALID, escaped.outcome());
    }

    // endregion

    // region Helpers

    /**
     * Runs the command in the root with the timeout through a default executor.
     */
    private static ExecutionResult run(Path root, List<String> argv, int timeout) {
        return new ProjectProcessExecutor().execute(new ExecutionRequest(argv, root, ".", timeout, root));
    }

    // endregion
}
