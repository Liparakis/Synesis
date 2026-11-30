package org.synesis.workspace.lifecycle.process;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs a bounded local process with deterministic stdin, output, timeout, and descendant cleanup behavior.
 *
 * <p>Standard input is closed at once, standard error is merged into standard output, and the merged stream is drained
 * on its own thread for the whole run, so a child that writes more than the pipe buffer never blocks. Only the first
 * {@code maxOutputBytes} are kept. A process that outlives its timeout is killed together with its descendants, which
 * are processes this runner started.
 */
final class ProcessCommandRunner {

    // region Constants

    /**
     * How long the output reader may keep draining after a normal exit, for output still buffered in the pipe.
     */
    private static final Duration OUTPUT_DRAIN_GRACE = Duration.ofSeconds(1);

    /**
     * How long to wait for the output reader at each step once the process has been killed.
     */
    private static final long READER_JOIN_MILLIS = 250L;

    /**
     * How long descendants get to exit after a polite destroy before they are destroyed forcibly.
     */
    private static final long TERMINATION_GRACE_MILLIS = 100L;

    /**
     * Size of the buffer the output reader copies through.
     */
    private static final int READ_BUFFER_BYTES = 8192;

    /**
     * Marker appended to text output that was cut at the byte bound.
     */
    private static final String TRUNCATION_MARKER = "\n[output truncated]";

    // region Constructors

    /**
     * Prevents instantiation of this static utility.
     */
    private ProcessCommandRunner() {
    }

    // region Execution

    /**
     * Executes one process while merging and bounding its standard streams.
     *
     * @param command        complete process command
     * @param directory      process working directory
     * @param environment    environment overrides
     * @param timeout        maximum process lifetime
     * @param maxOutputBytes maximum captured merged output
     * @return completed process result
     * @throws IOException              if the process cannot start, is interrupted, or exceeds the timeout
     * @throws IllegalArgumentException if the command is empty or holds a null argument, the timeout is not positive,
     *                                  or the output bound is negative
     */
    static Result execute(List<String> command, Path directory, Map<String, String> environment, Duration timeout, int maxOutputBytes) throws IOException {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(directory, "directory");
        Objects.requireNonNull(environment, "environment");
        Objects.requireNonNull(timeout, "timeout");
        if (command.isEmpty() || command.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("command must contain non-null arguments");
        }

        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive");
        }

        if (maxOutputBytes < 0) {
            throw new IllegalArgumentException("maxOutputBytes must not be negative");
        }

        var builder = new ProcessBuilder(new ArrayList<>(command)).directory(directory.toFile()).redirectErrorStream(true);
        builder.environment().putAll(environment);
        var process = startProcess(builder, command, directory, timeout);
        process.getOutputStream().close();
        var collector = new OutputCollector(process.getInputStream(), maxOutputBytes);
        var reader = Thread.ofPlatform().daemon(true).name("synesis-process-output").start(collector);
        try {
            // Process.waitFor with a timeout blocks on the exit notification rather than polling, which matters because
            // a Git inspection finishes in a few milliseconds
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                terminateProcessTree(process);
                joinReaderAfterTermination(reader, process);
                throw timeout(command, directory, timeout, collector.text());
            }

            joinReader(reader, process);
            return new Result(process.exitValue(), collector.text(), collector.bytes());
        } catch (InterruptedException interrupted) {
            terminateProcessTree(process);
            try {
                joinReaderAfterTermination(reader, process);
            } catch (IOException ignored) {
                // The interruption below is the failure being reported
            }
            Thread.currentThread().interrupt();
            throw new IOException("Process interrupted: command=" + command + ", directory=" + directory, interrupted);
        }
    }

    // region Launch

    /**
     * Starts the process on a helper thread, because {@link ProcessBuilder#start()} itself can hang (for example behind
     * a scanner holding the executable) and has no timeout of its own.
     *
     * @param builder   configured process builder
     * @param command   command, for diagnostics
     * @param directory working directory, for diagnostics
     * @param timeout   maximum time to wait for the launch
     * @return the started process
     * @throws IOException if the launch fails, times out, or is interrupted
     */
    private static Process startProcess(ProcessBuilder builder, List<String> command, Path directory, Duration timeout) throws IOException {
        var abandoned = new AtomicBoolean();
        var started = new AtomicReference<Process>();
        var launch = new FutureTask<>(() -> {
            var process = builder.start();
            // Publish before checking the flag, so either this task or abandon() sees the other and kills the process
            started.set(process);
            if (abandoned.get()) {
                terminateProcessTree(process);
            }

            return process;
        });
        Thread.ofPlatform().daemon(true).name("synesis-process-launch").start(launch);
        try {
            return launch.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException expired) {
            abandon(launch, abandoned, started);
            throw timeout(command, directory, timeout, "process launch timed out");
        } catch (InterruptedException interrupted) {
            abandon(launch, abandoned, started);
            Thread.currentThread().interrupt();
            throw new IOException("Process launch interrupted: command=" + command + ", directory=" + directory, interrupted);
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof IOException ioFailure) {
                throw ioFailure;
            }

            throw new IOException("Process launch failed: command=" + command + ", directory=" + directory, failure.getCause());
        }
    }

    /**
     * Gives up on a launch: marks it abandoned so a late start kills its own process, and kills one that already started.
     *
     * @param launch    the launch task
     * @param abandoned flag the launch task checks after starting
     * @param started   the process, once the launch task has started it
     */
    private static void abandon(FutureTask<Process> launch, AtomicBoolean abandoned, AtomicReference<Process> started) {
        abandoned.set(true);
        launch.cancel(true);
        var process = started.get();
        if (process != null) {
            terminateProcessTree(process);
        }
    }

    // region Output and termination

    /**
     * Waits for the output reader after a normal exit, killing the tree if a descendant still holds the pipe open.
     *
     * @param reader  output reader thread
     * @param process the exited process
     * @throws IOException if the reader cannot be stopped or the wait is interrupted
     */
    private static void joinReader(Thread reader, Process process) throws IOException {
        try {
            reader.join(OUTPUT_DRAIN_GRACE);
            if (reader.isAlive()) {
                terminateProcessTree(process);
                process.getInputStream().close();
                reader.join(READER_JOIN_MILLIS);
            }

            if (reader.isAlive()) {
                throw new IOException("Process output reader did not terminate: " + process.info().command().orElse("unknown process"));
            }
        } catch (InterruptedException interrupted) {
            terminateProcessTree(process);
            process.getInputStream().close();
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while collecting process output", interrupted);
        }
    }

    /**
     * Gives the output reader a short time after a kill, then closes the stream under it.
     *
     * @param reader  output reader thread
     * @param process the killed process
     * @throws IOException if closing the stream fails or the wait is interrupted
     */
    private static void joinReaderAfterTermination(Thread reader, Process process) throws IOException {
        try {
            reader.join(READER_JOIN_MILLIS);
            if (reader.isAlive()) {
                process.getInputStream().close();
                reader.join(READER_JOIN_MILLIS);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while collecting timed-out process output", interrupted);
        }
    }

    /**
     * Builds the timeout failure.
     *
     * @param command   command that timed out
     * @param directory its working directory
     * @param timeout   the exceeded bound
     * @param output    bounded output captured so far
     * @return the failure to throw
     */
    private static CommandTimeoutException timeout(List<String> command, Path directory, Duration timeout, String output) {
        return new CommandTimeoutException("Process timed out after " + timeout + ": command=" + command + ", directory=" + directory + ", output=" + output, output);
    }

    /**
     * Kills a process and every descendant it started, deepest first, politely and then forcibly.
     *
     * @param process the root process this runner started
     */
    private static void terminateProcessTree(Process process) {
        var descendants = process.toHandle().descendants().toList().reversed();
        descendants.forEach(ProcessHandle::destroy);
        process.destroy();
        try {
            Thread.sleep(TERMINATION_GRACE_MILLIS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }

        descendants.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
        if (process.isAlive()) {
            process.destroyForcibly();
        }
    }

    // region Nested types

    /**
     * Result of a completed process.
     */
    @SuppressWarnings("ClassCanBeRecord")
    static final class Result {

        /**
         * Process exit code.
         */
        private final int exitCode;

        /**
         * Bounded merged output as UTF-8 text, with the truncation marker when cut.
         */
        private final String output;

        /**
         * Bounded merged output as raw bytes, never with the marker.
         */
        private final byte[] bytes;

        /**
         * Creates a result, copying the bytes so the caller cannot change it.
         *
         * @param exitCode process exit code
         * @param output   bounded text output
         * @param bytes    bounded raw output
         */
        Result(int exitCode, String output, byte[] bytes) {
            this.exitCode = exitCode;
            this.output = output;
            this.bytes = bytes.clone();
        }

        /**
         * Returns the process exit code.
         *
         * @return process exit code
         */
        int exitCode() {
            return exitCode;
        }

        /**
         * Returns the bounded text output.
         *
         * @return bounded UTF-8 output
         */
        String output() {
            return output;
        }

        /**
         * Returns a copy of the bounded raw output.
         *
         * @return bounded raw output
         */
        byte[] bytes() {
            return bytes.clone();
        }
    }

    /**
     * Describes a process that exceeded its bounded lifetime.
     */
    static final class CommandTimeoutException extends IOException {

        /**
         * Serialization version.
         */
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        /**
         * Bounded merged output captured before the kill.
         */
        private final transient String output;

        /**
         * Creates the failure.
         *
         * @param message full diagnostic message
         * @param output  bounded merged output
         */
        private CommandTimeoutException(String message, String output) {
            super(message);
            this.output = output;
        }

        /**
         * Returns the bounded merged output captured before the kill.
         *
         * @return bounded merged process output
         */
        String output() {
            return output;
        }
    }

    /**
     * Drains the merged output stream to its end, keeping only the first {@code limit} bytes.
     */
    private static final class OutputCollector implements Runnable {

        /**
         * The process output stream, owned and closed by this collector.
         */
        private final InputStream input;

        /**
         * Maximum number of bytes kept.
         */
        private final int limit;

        /**
         * The kept bytes; its own methods are synchronized, so it may be read while the reader still runs.
         */
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();

        /**
         * Whether any byte was dropped; volatile because a timed-out run reads it while the reader may still run.
         */
        private volatile boolean truncated;

        /**
         * Creates a collector.
         *
         * @param input stream to drain
         * @param limit maximum bytes kept
         */
        private OutputCollector(InputStream input, int limit) {
            this.input = input;
            this.limit = limit;
        }

        /**
         * Reads until end of stream, dropping bytes past the limit so the child is never blocked on a full pipe.
         */
        @Override
        public void run() {
            var buffer = new byte[READ_BUFFER_BYTES];
            try (input) {
                int count;
                while ((count = input.read(buffer)) != -1) {
                    var remaining = limit - output.size();
                    if (remaining > 0) {
                        output.write(buffer, 0, Math.min(count, remaining));
                    }

                    if (count > Math.max(0, remaining)) {
                        truncated = true;
                    }
                }
            } catch (IOException ignored) {
                // Timeout cleanup closes the stream under the reader
            }
        }

        /**
         * Returns the kept output as text, marked when cut.
         *
         * @return bounded UTF-8 output
         */
        private String text() {
            var value = output.toString(StandardCharsets.UTF_8);
            return truncated ? value + TRUNCATION_MARKER : value;
        }

        /**
         * Returns the kept output as raw bytes.
         *
         * @return bounded raw output
         */
        private byte[] bytes() {
            return output.toByteArray();
        }
    }
}
