package org.synesis.workspace.application.provider;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import org.synesis.workspace.provider.ProviderIntegration;
import org.synesis.workspace.provider.ProviderIntegration.SignIn;

/**
 * Finds which registered agents are installed on this computer, which version each is, and whether
 * each says someone is signed in (ADR-0103 stage 2).
 *
 * <p>An agent is found when its executable is on the search path. Its version and its sign-in state come
 * only from commands the agent itself offers ({@link ProviderIntegration#versionArguments()},
 * {@link ProviderIntegration#signInStatusArguments()}). Discovery never opens a configuration or credential
 * file of an agent, and it keeps nothing of a command's output but the version line and the sign-in state,
 * because a status command may print an account name. A command that fails, is missing or times out
 * leaves the answer unknown; it never makes the agent not found.</p>
 */
public final class ProviderDiscovery {

    // region Constants

    /**
     * How long an agent's command may run before it is killed and its answer is unknown.
     */
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(15);

    /**
     * How long the output drain may take to finish once the command has exited.
     */
    private static final long DRAIN_JOIN_MILLIS = 1000;

    /**
     * The most output kept of one command, so a chatty agent cannot fill memory.
     */
    private static final int OUTPUT_LIMIT = 16 * 1024;

    /**
     * The size of one read from a command's output.
     */
    private static final int READ_BUFFER = 4096;

    /**
     * The longest version line kept.
     */
    private static final int VERSION_LIMIT = 80;

    /**
     * Whether a line holds a version number. A warning an agent prints before its version must not be taken for the
     * version (D1, real run 2026-10-26).
     */
    private static final Predicate<String> VERSION_LINE = Pattern.compile("\\d+\\.\\d+").asPredicate();

    /**
     * Control characters, removed from a version line so it cannot move a terminal's cursor.
     */
    private static final Pattern CONTROL = Pattern.compile("\\p{Cntrl}");

    // endregion

    // region Fields

    /**
     * The search path the executables are looked up on; may be {@code null}.
     */
    private final String pathVariable;

    /**
     * Whether executables are resolved as Windows does.
     */
    private final boolean windows;

    /**
     * Runs a resolved command to completion.
     */
    private final Runner runner;

    // endregion

    // region Constructors

    /**
     * Creates discovery over this process's own search path.
     */
    public ProviderDiscovery() {
        this(System.getenv("PATH"), System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), ProviderDiscovery::runProcess);
    }

    /**
     * Creates discovery that runs the agents' own commands over a given search path.
     *
     * @param pathVariable the search path to look the executables up on; may be {@code null}
     * @param windows      whether to resolve executables as Windows does
     */
    public ProviderDiscovery(String pathVariable, boolean windows) {
        this(pathVariable, windows, ProviderDiscovery::runProcess);
    }

    /**
     * Creates discovery over a given search path and command runner.
     *
     * @param pathVariable the search path to look the executables up on; may be {@code null}
     * @param windows      whether to resolve executables as Windows does
     * @param runner       runs a resolved command to completion
     */
    public ProviderDiscovery(String pathVariable, boolean windows, Runner runner) {
        this.pathVariable = pathVariable;
        this.windows = windows;
        this.runner = runner;
    }

    // endregion

    // region Public methods

    /**
     * Inspects every registered provider, in registry order.
     *
     * @return one finding per registered provider
     */
    public List<Finding> discover() {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var pending = ProviderRegistry.providers().stream().map(provider -> executor.submit(() -> inspect(provider))).toList();
            var findings = new ArrayList<Finding>();
            for (var future : pending) {
                try {
                    findings.add(future.get());
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("agent discovery was interrupted", interrupted);
                } catch (ExecutionException failure) {
                    throw new IllegalStateException("agent discovery failed", failure.getCause());
                }
            }
            return List.copyOf(findings);
        }
    }

    // endregion

    // region Helpers

    /**
     * Finds one agent and asks it for its version and sign-in state.
     *
     * @param provider the provider
     * @return what was learned
     */
    private Finding inspect(ProviderIntegration provider) {
        var executable = ProviderExecutables.find(provider.executableName(), pathVariable, windows);
        if (executable.isEmpty()) {
            return new Finding(provider.id(), false, Optional.empty(), SignIn.UNKNOWN);
        }

        var version = ask(provider, executable.get(), provider.versionArguments()).filter(answer -> answer.exitCode() == 0).flatMap(ProviderDiscovery::versionLine);
        var signIn = provider.signInStatusArguments().flatMap(arguments -> ask(provider, executable.get(), arguments)).map(answer -> provider.signInState(answer.exitCode(), answer.output()))
                .orElse(SignIn.UNKNOWN);
        return new Finding(provider.id(), true, version, signIn);
    }

    /**
     * Runs the executable that was found, not whichever one the process builder would find on this process's own search
     * path, so the search path given to discovery decides what runs. On Windows the name is resolved again, which also
     * wraps a shim.
     *
     * @param provider   the provider
     * @param executable the executable found
     * @param arguments  the agent's own arguments
     * @return the answer, or empty when the command could not be run
     */
    private Optional<Answer> ask(ProviderIntegration provider, Path executable, List<String> arguments) {
        var command = new ArrayList<String>();
        command.add(windows ? provider.executableName() : executable.toAbsolutePath().toString());
        command.addAll(arguments);
        try {
            return Optional.of(runner.run(ProviderExecutables.command(command, pathVariable, windows)));
        } catch (IOException | RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    /**
     * Picks the first line of an answer that holds a version number, without control characters and cut short.
     *
     * @param answer the version command's answer
     * @return the version line, or empty when none holds a version
     */
    private static Optional<String> versionLine(Answer answer) {
        return answer.output().lines().map(String::strip).map(line -> CONTROL.matcher(line).replaceAll("")).filter(VERSION_LINE).findFirst()
                .map(line -> line.length() > VERSION_LIMIT ? line.substring(0, VERSION_LIMIT) : line);
    }

    /**
     * Runs a command with no input, keeping at most {@link #OUTPUT_LIMIT} bytes of its output and killing it and its
     * children after {@link #COMMAND_TIMEOUT}.
     *
     * @param command the resolved argv
     * @return its exit code and output
     * @throws IOException when it cannot start, times out, or the wait is interrupted
     */
    private static Answer runProcess(List<String> command) throws IOException {
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getOutputStream().close();
        var captured = new ByteArrayOutputStream();
        var drain = Thread.ofVirtual().start(() -> copyLimited(process.getInputStream(), captured));
        try {
            if (!process.waitFor(COMMAND_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                throw new IOException("the command did not finish in " + COMMAND_TIMEOUT.toSeconds() + " seconds");
            }

            drain.join(DRAIN_JOIN_MILLIS);
        } catch (InterruptedException interrupted) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", interrupted);
        }

        synchronized (captured) {
            return new Answer(process.exitValue(), captured.toString(StandardCharsets.UTF_8));
        }
    }

    /**
     * Copies a command's output until it ends, dropping whatever exceeds {@link #OUTPUT_LIMIT}.
     *
     * @param input    the output
     * @param captured where it is kept, locked for each write
     */
    private static void copyLimited(InputStream input, ByteArrayOutputStream captured) {
        var buffer = new byte[READ_BUFFER];
        try (input) {
            for (var read = input.read(buffer); read >= 0; read = input.read(buffer)) {
                synchronized (captured) {
                    captured.write(buffer, 0, Math.min(read, Math.max(0, OUTPUT_LIMIT - captured.size())));
                }
            }
        } catch (IOException ended) {
            // The stream ends with the process; what was read so far is the answer
        }
    }

    // endregion

    // region Types

    /**
     * Runs a command to completion and returns what it printed.
     */
    @FunctionalInterface
    public interface Runner {

        /**
         * Runs a command.
         *
         * @param command argv, already resolved to something a process builder starts
         * @return exit code and combined output
         * @throws IOException when the command cannot be run or does not finish in time
         */
        Answer run(List<String> command) throws IOException;
    }

    /**
     * What a command printed.
     *
     * @param exitCode process exit code
     * @param output   standard output and error together, cut at a fixed size
     */
    public record Answer(int exitCode, String output) {
    }

    /**
     * What discovery learned about one registered agent.
     *
     * @param provider provider identifier
     * @param found    whether the executable is on the search path
     * @param version  the version line the agent printed, when it printed one
     * @param signIn   what the agent's own status command says, {@link SignIn#UNKNOWN} when it cannot tell
     */
    public record Finding(String provider, boolean found, Optional<String> version, SignIn signIn) {
    }

    // endregion
}
