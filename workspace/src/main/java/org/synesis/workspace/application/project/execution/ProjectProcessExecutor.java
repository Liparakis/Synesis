package org.synesis.workspace.application.project.execution;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.synesis.workspace.application.project.execution.sandbox.Sandbox;
import org.synesis.workspace.application.project.execution.sandbox.SandboxAvailability;
import org.synesis.workspace.application.project.execution.sandbox.SandboxPolicy;
import org.synesis.workspace.application.project.execution.sandbox.SandboxSetupException;
import org.synesis.workspace.application.project.execution.sandbox.Sandboxes;
import org.synesis.workspace.application.project.execution.sandbox.WrappedCommand;

/**
 * Executes one bounded direct argv process inside an authoritative worktree.
 *
 * <p>This class is the only generic project-process primitive. It drains both
 * process streams concurrently, retains bounded head/tail evidence, counts all raw bytes read, and
 * kills the complete process tree on timeout, cancellation, or termination. It is thread-safe
 * because each invocation owns its process and collectors.</p>
 *
 * <p>It is also the one sandbox choke point (ADR-0104): a command runs through the {@link Sandbox} with a policy
 * derived from the request's worktree and control root. When the sandbox is unavailable the command is not
 * started, unless the project's signed decision ({@link UnsandboxedAllowance}) allows an unsandboxed run. A failure
 * to set the sandbox up is a refusal as well and is never retried unconfined.</p>
 *
 * @since 1.0
 */
public final class ProjectProcessExecutor {

    // region Constants

    /**
     * Maximum raw bytes retained per output stream.
     */
    static final int MAX_RETAINED_BYTES = 65_536;

    /**
     * Raw bytes retained at the beginning of an overflowing stream.
     */
    static final int HEAD_RETAINED_BYTES = MAX_RETAINED_BYTES / 2;

    /**
     * Raw bytes retained at the end of an overflowing stream.
     */
    static final int TAIL_RETAINED_BYTES = MAX_RETAINED_BYTES / 2;

    /**
     * Default process timeout in seconds.
     */
    public static final int DEFAULT_TIMEOUT_SECONDS = ProjectCommandSpec.DEFAULT_TIMEOUT_SECONDS;

    /**
     * Maximum process timeout in seconds.
     */
    static final int MAX_TIMEOUT_SECONDS = ProjectCommandSpec.MAX_TIMEOUT_SECONDS;

    /**
     * Stable marker inserted between retained head and tail text.
     */
    static final String TRUNCATION_MARKER = "\n...[output truncated; retained head and tail]...\n";

    /**
     * Stable marker of a run that a signed project decision allowed without a sandbox.
     */
    static final String SANDBOX_NONE_ALLOWED = "NONE_ALLOWED_BY_DECISION";

    /**
     * Name prefixes of variables that carry the agent's own Synesis identity or the person's session and cloud
     * credentials, which a command must not inherit. The name-contains filter below is a heuristic, not a boundary.
     */
    private static final List<String> SCRUBBED_PREFIXES = List.of("SYNESIS_", "DBUS_", "GPG_", "AWS_", "AZURE_", "GOOGLE_");

    /**
     * Exact variable names a command must not inherit: agent sockets, the session runtime folder, and Python paths that
     * would load code from outside the lane.
     */
    private static final List<String> SCRUBBED_NAMES = List.of("SSH_AUTH_SOCK", "XDG_RUNTIME_DIR", "PYTHONPATH", "PYTHONHOME", "PYTHONUSERBASE");

    // endregion

    // region Fields

    /**
     * The sandbox every command runs through.
     */
    private final Sandbox sandbox;

    /**
     * Whether the project signed that commands may run unsandboxed when no sandbox is available.
     */
    private final UnsandboxedAllowance allowance;

    // endregion

    // region Constructors

    /**
     * Creates an executor that confines commands with this computer's sandbox and never runs one unsandboxed.
     */
    public ProjectProcessExecutor() {
        this(Sandboxes.platform(), UnsandboxedAllowance.DENY);
    }

    /**
     * Creates an executor with an explicit sandbox and allowance.
     *
     * @param sandbox   the sandbox every command runs through
     * @param allowance whether the project signed that commands may run unsandboxed when no sandbox is available
     */
    public ProjectProcessExecutor(Sandbox sandbox, UnsandboxedAllowance allowance) {
        this.sandbox = Objects.requireNonNull(sandbox, "sandbox");
        this.allowance = Objects.requireNonNull(allowance, "allowance");
    }

    // endregion

    // region Public methods

    /**
     * Executes the request synchronously.
     *
     * @param request execution request
     * @return structured bounded evidence; never {@code null}
     */
    public ExecutionResult execute(ExecutionRequest request) {
        return execute(request, ignored -> {
        });
    }

    /**
     * Executes one request and notifies the caller before waiting for completion.
     *
     * @param request         command execution request
     * @param startedObserver callback invoked after process start and before waiting
     * @return bounded execution evidence
     */
    @SuppressWarnings("ResultOfMethodCallIgnored")
    public ExecutionResult execute(ExecutionRequest request, Consumer<StartedProcessIdentity> startedObserver) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(startedObserver, "startedObserver");
        var worktreeRoot = request.worktreeRoot().toAbsolutePath().normalize();
        Path workingDirectory;
        try {
            workingDirectory = resolveWorkingDirectory(worktreeRoot, request.workingDirectory());
        } catch (RuntimeException failure) {
            return empty(Outcome.COMMAND_WORKING_DIRECTORY_INVALID);
        }
        List<String> argv;
        try {
            argv = ProjectCommandSpec.validatedArgv(request.argv());
        } catch (RuntimeException failure) {
            return empty(Outcome.COMMAND_START_FAILED);
        }

        var availability = sandbox.probe();
        var sandboxLabel = sandbox.name();
        if (!availability.available()) {
            if (!allowance.allowedFor(request.controlRoot())) {
                return refused(Outcome.COMMAND_SANDBOX_UNAVAILABLE, "SANDBOX_UNAVAILABLE",
                        "Commands asked for by agents run in a sandbox on this computer, and none is available: " + availability.reason() + ".", availability.fix());
            }

            sandboxLabel = SANDBOX_NONE_ALLOWED;
        }

        Path privateTemp = null;
        WrappedCommand.Hosting hosting = null;
        Process process = null;
        var stdout = new StreamCollector();
        var stderr = new StreamCollector();
        var interrupted = false;
        Outcome terminalOutcome = null;
        try {
            var environment = new HashMap<>(System.getenv());
            filterEnvironment(environment);
            var startArgv = argv;
            if (availability.available()) {
                try {
                    privateTemp = Files.createTempDirectory("synesis-lane-").toRealPath();
                    Files.createDirectories(privateTemp.resolve("home"));
                    Files.createDirectories(privateTemp.resolve("objects"));
                    var policy = LaneSandboxPolicy.derive(worktreeRoot, request.controlRoot(), privateTemp);
                    var wrapped = sandbox.wrap(policy, argv, environment);
                    startArgv = wrapped.argv();
                    environment = new HashMap<>(wrapped.environment());
                    hosting = wrapped.hosting();
                } catch (SandboxSetupException | IOException setupFailure) {
                    // The sandbox probed as available, so a failure here is a refusal, never an unconfined retry.
                    return refused(Outcome.COMMAND_SANDBOX_SETUP_FAILED, "SANDBOX_SETUP_FAILED",
                            "The sandbox could not be set up for this command: " + setupFailure.getMessage() + ".", "run 'synesis doctor'");
                }
            }
            if (hosting != null) {
                process = hosting.start(startArgv, workingDirectory, environment);
            } else {
                var builder = new ProcessBuilder(startArgv);
                builder.directory(workingDirectory.toFile());
                builder.environment().clear();
                builder.environment().putAll(environment);
                process = builder.start();
            }
            // By pid, not Process.info(): a sandbox's own Process has no ProcessHandle, and a process that already ended has no info.
            var processInfo = ProcessHandle.of(process.pid()).map(ProcessHandle::info);
            var processStart = processInfo.flatMap(ProcessHandle.Info::startInstant).map(Instant::toEpochMilli).orElse(System.currentTimeMillis());
            try {
                startedObserver.accept(new StartedProcessIdentity(process.pid(), processInfo.flatMap(ProcessHandle.Info::command).orElse(argv.getFirst()),
                        processInfo.flatMap(ProcessHandle.Info::commandLine).orElse(String.join(" ", argv)), processStart));
            } catch (RuntimeException observerFailure) {
                killProcessTree(process);
                terminalOutcome = Outcome.COMMAND_START_FAILED;
            }
            if (terminalOutcome != null) {
                closeQuietly(process.getInputStream());
                closeQuietly(process.getErrorStream());
                stdout.markComplete();
                stderr.markComplete();
                return result(terminalOutcome, null, stdout, stderr, request, sandboxLabel);
            }

            var stdoutThread = startCollector(process.getInputStream(), stdout, "synesis-command-stdout");
            var stderrThread = startCollector(process.getErrorStream(), stderr, "synesis-command-stderr");
            boolean finished;
            try {
                finished = process.waitFor(request.timeoutSeconds(), TimeUnit.SECONDS);
            } catch (InterruptedException cancellation) {
                interrupted = true;
                finished = false;
                terminalOutcome = Outcome.COMMAND_CANCELLED;
                // Clear the interrupt while the killed process streams are
                // drained and joined; restore it in the outer finally block.
                Thread.interrupted();
            }
            if (!finished) {
                if (terminalOutcome == null) {
                    terminalOutcome = Outcome.COMMAND_TIMED_OUT;
                }
                killProcessTree(process);
                closeQuietly(process.getInputStream());
                closeQuietly(process.getErrorStream());
            }
            if (finished && process.exitValue() != 0) {
                terminalOutcome = Outcome.NON_ZERO_EXIT;
            } else if (finished) {
                terminalOutcome = Outcome.COMPLETED;
            }
            joinCollector(stdoutThread);
            joinCollector(stderrThread);
            var exitCode = finished ? process.exitValue() : null;
            return result(terminalOutcome, exitCode, stdout, stderr, request, sandboxLabel);
        } catch (IOException startFailure) {
            // I/O failures in this region occur before a process is available.
            // Report the empty streams as complete evidence alongside the
            // distinct no-start outcome instead of manufacturing truncation.
            stdout.markComplete();
            stderr.markComplete();
            var outcome = classifyStartFailure(startFailure);
            return result(outcome, null, stdout, stderr, request, sandboxLabel);
        } catch (RuntimeException failure) {
            if (process != null) {
                killProcessTree(process);
            }
            return result(Outcome.COMMAND_TERMINATED, null, stdout, stderr, request, sandboxLabel);
        } finally {
            if (hosting != null) {
                hosting.finish();
            }
            deleteTree(privateTemp);
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // endregion

    // region Package methods

    /**
     * Removes from an environment every variable that may carry a credential or the agent's own identity.
     *
     * @param environment the environment, changed in place
     */
    static void filterEnvironment(Map<String, String> environment) {
        environment.keySet().removeIf(key -> {
            var upper = key.toUpperCase(Locale.ROOT);
            return upper.contains("TOKEN") || upper.contains("SECRET") || upper.contains("KEY") || upper.contains("AUTH") || SCRUBBED_NAMES.contains(upper)
                    || SCRUBBED_PREFIXES.stream().anyMatch(upper::startsWith);
        });
    }

    // endregion

    // region Process setup

    /**
     * Resolves the command's working directory inside the worktree, refusing one that escapes it by spelling or by a
     * link.
     *
     * @param root       the worktree
     * @param configured the requested directory, or {@code null} for the root
     * @return the directory
     * @throws IllegalArgumentException when it is missing, invalid or outside the worktree
     */
    private static Path resolveWorkingDirectory(Path root, String configured) {
        if (!Files.isDirectory(root)) {
            throw new IllegalArgumentException("worktree root is not a directory");
        }

        Path relative;
        try {
            var requested = ProjectCommandSpec.workingDirectoryOrDefault(configured);
            if (ProjectCommandSpec.escapesRoot(requested)) {
                throw new IllegalArgumentException("working directory escapes worktree");
            }

            relative = Path.of(requested);
        } catch (InvalidPathException failure) {
            throw new IllegalArgumentException("working directory path is invalid", failure);
        }
        var candidate = root.resolve(relative).normalize();
        if (!candidate.startsWith(root) || !Files.isDirectory(candidate)) {
            throw new IllegalArgumentException("working directory is not inside worktree");
        }

        try {
            var canonicalRoot = root.toRealPath();
            var canonicalCandidate = candidate.toRealPath();
            if (!canonicalCandidate.startsWith(canonicalRoot)) {
                throw new IllegalArgumentException("working directory symlink escapes worktree");
            }
        } catch (IOException failure) {
            throw new IllegalArgumentException("working directory cannot be verified", failure);
        }
        return candidate;
    }

    // endregion

    // region Output collection

    /**
     * Starts a daemon thread that drains one stream into its collector.
     *
     * @param input     the stream
     * @param collector where it goes
     * @param name      the thread's name
     * @return the started thread
     */
    private static Thread startCollector(InputStream input, StreamCollector collector, String name) {
        var thread = new Thread(() -> collector.read(input), name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /**
     * Waits briefly for a collector to drain its stream.
     *
     * @param thread the collector thread
     */
    private static void joinCollector(Thread thread) {
        try {
            thread.join(2_000L);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Replaces the project, worktree and home paths in output with placeholders, so output does not disclose them.
     *
     * @param text         the output, or {@code null}
     * @param controlRoot  the control checkout, or {@code null}
     * @param worktreeRoot the worktree, or {@code null}
     * @return the redacted output
     */
    private static String sanitize(String text, Path controlRoot, Path worktreeRoot) {
        var sanitized = text == null ? "" : text;
        if (controlRoot != null) {
            sanitized = sanitized.replace(controlRoot.toAbsolutePath().normalize().toString(), "[PROJECT_ROOT]");
        }
        if (worktreeRoot != null) {
            sanitized = sanitized.replace(worktreeRoot.toAbsolutePath().normalize().toString(), "[WORKTREE_ROOT]");
        }
        var home = System.getProperty("user.home");
        if (home != null && !home.isBlank()) {
            sanitized = sanitized.replace(home, "~");
        }
        return sanitized;
    }

    // endregion

    // region Results

    /**
     * Tells a missing executable and a refused one from any other start failure, by the platform's message.
     *
     * @param failure the start failure
     * @return the outcome
     */
    private static Outcome classifyStartFailure(IOException failure) {
        var message = String.valueOf(failure.getMessage()).toLowerCase(Locale.ROOT);
        if (message.contains("denied") || message.contains("permission") || message.contains("access is denied")) {
            return Outcome.COMMAND_PERMISSION_DENIED;
        }

        if (failure instanceof NoSuchFileException || message.contains("cannot find") || message.contains("no such file") || message.contains("error=2") || message.contains("error=3")) {
            return Outcome.COMMAND_EXECUTABLE_NOT_FOUND;
        }

        return Outcome.COMMAND_START_FAILED;
    }

    /**
     * Builds the result of a started command, with its output bounded and its paths redacted.
     *
     * @param outcome      the outcome
     * @param exitCode     the exit code, or {@code null} when it did not exit
     * @param stdout       its standard output
     * @param stderr       its standard error
     * @param request      the request
     * @param sandboxLabel how it was confined
     * @return the result
     */
    private static ExecutionResult result(Outcome outcome, Integer exitCode, StreamCollector stdout, StreamCollector stderr, ExecutionRequest request, String sandboxLabel) {
        var out = stdout.evidence();
        var err = stderr.evidence();
        return new ExecutionResult(outcome,
                exitCode,
                sanitize(out.text(), request.controlRoot(), request.worktreeRoot()),
                sanitize(err.text(), request.controlRoot(), request.worktreeRoot()),
                out.bytesRead(),
                err.bytesRead(),
                out.bytesRetained(),
                err.bytesRetained(),
                out.truncated(),
                err.truncated(),
                sandboxLabel);
    }

    /**
     * The refusal of a command that was never started, in the ERROR, MESSAGE and FIX shape of the CLI.
     *
     * @param outcome the outcome
     * @param error   the error code
     * @param message what happened
     * @param fix     what a person can do
     * @return the result, its text on standard error
     */
    private static ExecutionResult refused(Outcome outcome, String error, String message, String fix) {
        var text = String.join(System.lineSeparator(), "ERROR=" + error, "MESSAGE=" + message, "FIX=" + fix, "");
        var bytes = text.getBytes(StandardCharsets.UTF_8);
        return new ExecutionResult(outcome, null, "", text, 0, bytes.length, 0, bytes.length, false, false, "NONE");
    }

    /**
     * Builds the result of a command refused before anything ran, with no output.
     *
     * @param outcome the outcome
     * @return the result
     */
    private static ExecutionResult empty(Outcome outcome) {
        return new ExecutionResult(outcome, null, "", "", 0, 0, 0, 0, false, false);
    }

    // endregion

    // region Cleanup

    /**
     * Kills the process and everything below it. The descendants come from the operating system by pid rather
     * than from {@link Process#descendants()}, which a sandbox's own {@code Process} (one that holds the whole job
     * and ends it in {@code destroyForcibly}) does not implement.
     *
     * @param process the process
     */
    private static void killProcessTree(Process process) {
        try {
            ProcessHandle.of(process.pid()).ifPresent(root -> root.descendants().forEach(handle -> {
                try {
                    handle.destroyForcibly();
                } catch (RuntimeException ignored) {
                    // A descendant that already ended cannot be destroyed, and the rest are still killed
                }
            }));
            process.destroyForcibly();
        } catch (RuntimeException ignored) {
            // The process ended on its own between the timeout and the kill
        }
    }

    /**
     * Deletes a command's private folder, leaving behind what cannot be deleted.
     *
     * @param root the folder, or {@code null} when none was made
     */
    private static void deleteTree(Path root) {
        if (root == null) {
            return;
        }

        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // A private folder under the system temporary directory; a leftover is harmless and is
                    // not a command result.
                }
            });
        } catch (IOException ignored) {
            // Same: nothing to report for a folder that cannot be listed.
        }
    }

    /**
     * Closes a process stream, ignoring the failure of a pipe the process already closed.
     *
     * @param input the stream
     */
    private static void closeQuietly(InputStream input) {
        try {
            input.close();
        } catch (IOException ignored) {
            // Closing only unblocks the collector; there is nothing left to read
        }
    }

    // endregion

    // region Types

    /**
     * Stable execution outcomes returned to agents and server gates.
     */
    public enum Outcome {
        /**
         * Process started and exited with code zero.
         */
        COMPLETED("completed"),
        /**
         * Process started and exited with a non-zero code.
         */
        NON_ZERO_EXIT("non_zero_exit"),
        /**
         * The executable could not be started because it was not found.
         */
        COMMAND_EXECUTABLE_NOT_FOUND("command_executable_not_found"),
        /**
         * The requested working directory failed policy or filesystem checks.
         */
        COMMAND_WORKING_DIRECTORY_INVALID("command_working_directory_invalid"),
        /**
         * The executable was found but could not be started due to permissions.
         */
        COMMAND_PERMISSION_DENIED("command_permission_denied"),
        /**
         * Process creation failed for another concrete reason.
         */
        COMMAND_START_FAILED("command_start_failed"),
        /**
         * The process exceeded its configured timeout.
         */
        COMMAND_TIMED_OUT("command_timed_out"),
        /**
         * The caller cancelled execution by interrupting the operation.
         */
        COMMAND_CANCELLED("command_cancelled"),
        /**
         * The process tree was terminated before normal completion.
         */
        COMMAND_TERMINATED("command_terminated"),
        /**
         * No sandbox is available on this computer and the project has not signed that commands may run without one.
         * The command was not started.
         */
        COMMAND_SANDBOX_UNAVAILABLE("command_sandbox_unavailable"),
        /**
         * The sandbox was available but could not be set up for this run. The command was not started and was not
         * retried unconfined.
         */
        COMMAND_SANDBOX_SETUP_FAILED("command_sandbox_setup_failed");

        // region Fields

        /**
         * The stable JSON value.
         */
        private final String value;

        // endregion

        // region Constructors

        /**
         * Creates an outcome.
         *
         * @param value its stable JSON value
         */
        Outcome(String value) {
            this.value = value;
        }

        // endregion

        // region Public methods

        /**
         * Returns the stable JSON value.
         *
         * @return lowercase outcome value
         */
        public String value() {
            return value;
        }

        // endregion
    }

    /**
     * Captures bounded process output and whether retention was truncated.
     *
     * @param text          the retained output, decoded
     * @param bytesRead     every byte the stream produced
     * @param bytesRetained the bytes kept
     * @param truncated     whether output was dropped or the stream did not reach its end
     */
    private record Evidence(String text, long bytesRead, long bytesRetained, boolean truncated) {
    }

    /**
     * Collects one process stream under the configured output bound: the first {@link #HEAD_RETAINED_BYTES} and the
     * last {@link #TAIL_RETAINED_BYTES}. The collector thread writes while the caller may read after a bounded join, so
     * every access is synchronized.
     */
    private static final class StreamCollector {

        // region Fields

        /**
         * The first bytes of the stream.
         */
        private final ByteArrayOutputStream head = new ByteArrayOutputStream(HEAD_RETAINED_BYTES);

        /**
         * A ring of the last bytes of the stream.
         */
        private final byte[] tail = new byte[TAIL_RETAINED_BYTES];

        /**
         * How many bytes of {@link #tail} are filled.
         */
        private int tailSize;

        /**
         * Where the next tail byte goes.
         */
        private int tailCursor;

        /**
         * Every byte the stream produced.
         */
        private long bytesRead;

        /**
         * Whether the stream reached its end, or the caller marked it complete.
         */
        private boolean eof;

        // endregion

        // region Helpers

        /**
         * Where the head can be cut without splitting a UTF-8 sequence at its end.
         *
         * @param value the head bytes
         * @return the cut index
         */
        private static int safeHeadEnd(byte[] value) {
            if (value.length == 0) {
                return 0;
            }

            var index = value.length - 1;
            var continuation = 0;
            while (index >= 0 && isContinuation(value[index])) {
                continuation++;
                index--;
            }
            if (index < 0) {
                return value.length;
            }

            var expected = sequenceLength(value[index]);
            if (expected > 1 && expected > continuation + 1) {
                return index;
            }

            return value.length;
        }

        /**
         * Where the tail can start without beginning inside a UTF-8 sequence.
         *
         * @param value the tail bytes
         * @return the start index
         */
        private static int safeTailStart(byte[] value) {
            var start = 0;
            while (start < value.length && isContinuation(value[start])) {
                start++;
            }
            if (start >= value.length) {
                return value.length;
            }

            var expected = sequenceLength(value[start]);
            if (expected > 1) {
                var cursor = start + 1;
                while (cursor < value.length && isContinuation(value[cursor])) {
                    cursor++;
                }
                if (expected > cursor - start) {
                    return cursor;
                }
            }
            return start;
        }

        /**
         * Whether a byte continues a UTF-8 sequence.
         *
         * @param value the byte
         * @return whether it is {@code 10xxxxxx}
         */
        private static boolean isContinuation(byte value) {
            return (value & 0xC0) == 0x80;
        }

        /**
         * The length of the UTF-8 sequence a lead byte starts.
         *
         * @param value the lead byte
         * @return one to four, or zero for an invalid lead
         */
        private static int sequenceLength(byte value) {
            var unsigned = value & 0xFF;
            if ((unsigned & 0x80) == 0) {
                return 1;
            }

            if ((unsigned & 0xE0) == 0xC0) {
                return 2;
            }

            if ((unsigned & 0xF0) == 0xE0) {
                return 3;
            }

            if ((unsigned & 0xF8) == 0xF0) {
                return 4;
            }

            return 0;
        }

        /**
         * Drains the stream until its end, or until a killed process closes the pipe.
         *
         * @param input the stream
         */
        private void read(InputStream input) {
            var buffer = new byte[8192];
            try {
                int count;
                while ((count = input.read(buffer)) != -1) {
                    append(buffer, count);
                }
                synchronized (this) {
                    eof = true;
                }
            } catch (IOException ignored) {
                // A killed process can close a pipe before EOF; the missing EOF is reflected by the explicit truncated flag
            }
        }

        /**
         * Marks a stream that never produced output as complete.
         */
        private synchronized void markComplete() {
            eof = true;
        }

        /**
         * Keeps what fits in the head and rolls the rest through the tail.
         *
         * @param buffer the bytes read
         * @param length how many are valid
         */
        private synchronized void append(byte[] buffer, int length) {
            bytesRead += length;
            var headRemaining = HEAD_RETAINED_BYTES - head.size();
            var headCount = Math.min(headRemaining, length);
            if (headCount > 0) {
                head.write(buffer, 0, headCount);
            }
            var tailLength = length - headCount;
            for (int i = 0; i < tailLength; i++) {
                tail[tailCursor] = buffer[headCount + i];
                tailCursor = (tailCursor + 1) % TAIL_RETAINED_BYTES;
                tailSize = Math.min(TAIL_RETAINED_BYTES, tailSize + 1);
            }
        }

        /**
         * Decodes what was kept, whole when nothing was dropped, otherwise cut on UTF-8 boundaries around the marker.
         *
         * @return the evidence
         */
        private synchronized Evidence evidence() {
            var headBytes = head.toByteArray();
            var tailBytes = tailBytes();
            var overflow = bytesRead > MAX_RETAINED_BYTES;
            if (!overflow && eof) {
                // At or below the bound the evidence is complete. Reassemble the two internal buffers before decoding so a
                // UTF-8 code point crossing their storage boundary is not mistaken for truncated output
                var complete = new byte[headBytes.length + tailBytes.length];
                System.arraycopy(headBytes, 0, complete, 0, headBytes.length);
                System.arraycopy(tailBytes, 0, complete, headBytes.length, tailBytes.length);
                return new Evidence(new String(complete, StandardCharsets.UTF_8), bytesRead, bytesRead, false);
            }

            var headEnd = safeHeadEnd(headBytes);
            var tailStart = safeTailStart(tailBytes);
            var safeHead = Arrays.copyOf(headBytes, headEnd);
            var safeTail = Arrays.copyOfRange(tailBytes, tailStart, tailBytes.length);
            var boundaryDiscarded = safeHead.length != headBytes.length || safeTail.length != tailBytes.length;
            var headText = new String(safeHead, StandardCharsets.UTF_8);
            var tailText = new String(safeTail, StandardCharsets.UTF_8);
            var text = overflow ? headText + TRUNCATION_MARKER + tailText : headText + tailText;
            var retained = safeHead.length + safeTail.length;
            return new Evidence(text, bytesRead, retained, overflow || boundaryDiscarded || !eof);
        }

        /**
         * The tail ring in stream order.
         *
         * @return a copy of the kept tail
         */
        private byte[] tailBytes() {
            if (tailSize == 0) {
                return new byte[0];
            }

            var result = new byte[tailSize];
            var start = tailSize == TAIL_RETAINED_BYTES ? tailCursor : 0;
            for (int i = 0; i < tailSize; i++) {
                result[i] = tail[(start + i) % TAIL_RETAINED_BYTES];
            }
            return result;
        }

        // endregion
    }

    // endregion
}
