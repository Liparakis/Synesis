package org.synesis.workspace.lifecycle.process;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Executes Git commands with the repository's non-interactive test and administrative-state policy.
 *
 * <p>Every command runs hardened: hooks, signing, fsmonitor, background maintenance, prompts and editors are off, the
 * global configuration is ignored, and a linked worktree is bound from the control side ({@link GitWorktreeBinding}),
 * so nothing an agent wrote into a worktree can make Synesis's own Git run a program.
 */
public final class GitProcessRunner {

    // region Constants

    /**
     * Maximum lifetime of one local Git command.
     */
    static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10);

    /**
     * Maximum lifetime of one Git command that talks to a remote. A push or fetch moves objects over a
     * network, which the local bound of ten seconds would cut off on an ordinary connection. Thirty
     * seconds is still short enough that a lock held across one (a member's append lock, a
     * capability publication) is lost to a slow remote for a bounded time only.
     */
    static final Duration REMOTE_TIMEOUT = Duration.ofSeconds(30);

    /**
     * Maximum lifetime of one command that plans, writes, checks or reads a bundle of up to a code piece
     * (150 MB, ADR-0098 step 3) on an ordinary laptop. Such a command never runs under a lock.
     */
    static final Duration BUNDLE_TIMEOUT = Duration.ofMinutes(10);

    /**
     * Maximum merged output retained for one local Git command.
     */
    public static final int DEFAULT_MAX_OUTPUT_BYTES = 64 * 1024;

    /**
     * Name Synesis commits and authors as.
     */
    private static final String IDENTITY_NAME = "Synesis";

    /**
     * Email Synesis commits and authors as.
     */
    private static final String IDENTITY_EMAIL = "synesis@localhost";

    /**
     * Command that does nothing and succeeds on Windows, used where Git would prompt or open an editor.
     */
    private static final String WINDOWS_NO_OP_COMMAND = "cmd.exe /d /c exit 0";

    /**
     * Command that does nothing and succeeds on POSIX systems, used where Git would prompt or open an editor.
     */
    private static final String POSIX_NO_OP_COMMAND = ":";

    // region Constructors

    /**
     * Prevents instantiation of this static utility.
     */
    private GitProcessRunner() {
    }

    // region Public methods

    /**
     * Declares a project's control checkout trusted, so that a linked worktree it lists is run with an explicit Git
     * directory instead of the one the worktree's own {@code .git} file names (see {@link GitWorktreeBinding}).
     * Call it with a project root Synesis was handed, never with a path read from a worktree.
     *
     * @param controlRoot control checkout of a project
     */
    public static void trustControlRoot(Path controlRoot) {
        GitWorktreeBinding.trust(controlRoot);
    }

    /**
     * Runs a required Git command.
     *
     * @param workdir   Git working directory
     * @param arguments Git arguments after {@code git}
     * @return bounded UTF-8 output
     * @throws IOException if Git fails to start, times out, or exits nonzero
     */
    public static String run(Path workdir, String... arguments) throws IOException {
        return runInternal(workdir, null, DEFAULT_TIMEOUT, true, arguments).output();
    }

    /**
     * Runs a required Git command that talks to a remote ({@code push}, {@code fetch}), under the same
     * hook policy as every other command but with {@link #REMOTE_TIMEOUT}. It keeps the system Git
     * configuration, where Git for Windows registers the credential helper: without it a private HTTPS
     * remote cannot be reached (seen 2026-10-16). Hooks stay disabled by {@code core.hooksPath}.
     *
     * @param workdir   Git working directory
     * @param arguments Git arguments after {@code git}
     * @return bounded UTF-8 output
     * @throws IOException if Git fails to start, times out, or exits nonzero
     */
    public static String runRemote(Path workdir, String... arguments) throws IOException {
        return runInternal(workdir, null, REMOTE_TIMEOUT, true, DEFAULT_MAX_OUTPUT_BYTES, true, arguments).output();
    }

    /**
     * Runs a required local Git command that works on a whole code piece ({@code bundle create}, {@code bundle
     * verify}, a {@code fetch} from a bundle file, the {@code rev-list} walks that size a piece) with
     * {@link #BUNDLE_TIMEOUT}. Git reads and writes the bundle file itself, so only its short output passes through
     * here, under the usual bound.
     *
     * @param workdir   Git working directory
     * @param arguments Git arguments after {@code git}
     * @return bounded UTF-8 output
     * @throws IOException if Git fails to start, times out, or exits nonzero
     */
    public static String runBundle(Path workdir, String... arguments) throws IOException {
        return runInternal(workdir, null, BUNDLE_TIMEOUT, true, arguments).output();
    }

    /**
     * Runs a required Git command and preserves its bounded raw output bytes.
     *
     * @param workdir   Git working directory
     * @param arguments Git arguments after {@code git}
     * @return bounded raw Git output
     * @throws IOException if Git fails to start, times out, or exits nonzero
     */
    public static byte[] runBytes(Path workdir, String... arguments) throws IOException {
        return runInternal(workdir, null, DEFAULT_TIMEOUT, true, arguments).bytes();
    }

    /**
     * Runs a required Git command that lists a whole structure, such as {@code ls-tree -r}, and preserves up to
     * {@code maxOutputBytes} of its raw output. Output of exactly the bound length may have been cut, so a caller that
     * needs the complete listing treats that length as incomplete.
     *
     * @param workdir        Git working directory
     * @param maxOutputBytes maximum output retained
     * @param arguments      Git arguments after {@code git}
     * @return bounded raw Git output
     * @throws IOException if Git fails to start, times out, or exits nonzero
     */
    public static byte[] runBytes(Path workdir, int maxOutputBytes, String... arguments) throws IOException {
        return runInternal(workdir, null, DEFAULT_TIMEOUT, true, maxOutputBytes, false, arguments).bytes();
    }

    /**
     * Runs a required Git command against an explicit temporary index.
     *
     * @param workdir   Git working directory
     * @param index     Git index file
     * @param arguments Git arguments after {@code git}
     * @return bounded UTF-8 output
     * @throws IOException if Git fails to start, times out, or exits nonzero
     */
    public static String runWithIndex(Path workdir, Path index, String... arguments) throws IOException {
        return runInternal(workdir, index, DEFAULT_TIMEOUT, true, arguments).output();
    }

    /**
     * Runs a Git command where a nonzero exit is an expected negative result.
     *
     * @param workdir   Git working directory
     * @param arguments Git arguments after {@code git}
     * @return bounded output, or an empty string for a nonzero exit
     * @throws IOException if Git fails to start or times out
     */
    public static String runOptional(Path workdir, String... arguments) throws IOException {
        var result = runInternal(workdir, null, DEFAULT_TIMEOUT, false, arguments);
        return result.exitCode() == 0 ? result.output() : "";
    }

    /**
     * Runs a Git command and preserves its exit code for inspection operations.
     *
     * @param workdir   Git working directory
     * @param arguments Git arguments after {@code git}
     * @return bounded output and process exit code
     * @throws IOException if Git fails to start or times out
     */
    public static Result runResult(Path workdir, String... arguments) throws IOException {
        return runInternal(workdir, null, DEFAULT_TIMEOUT, false, arguments);
    }

    /**
     * Asks whether one commit is an ancestor of another ({@code merge-base --is-ancestor}). Every
     * nonzero exit, not only Git's "not an ancestor" exit 1, answers {@code false}, so a missing or
     * unreadable commit is "not an ancestor" rather than a failure.
     *
     * @param workdir    Git working directory
     * @param ancestor   commit expected to be the ancestor
     * @param descendant commit expected to descend from {@code ancestor}
     * @return {@code true} when Git exits zero
     * @throws IOException if Git fails to start or times out
     */
    public static boolean isAncestor(Path workdir, String ancestor, String descendant) throws IOException {
        return runResult(workdir, "merge-base", "--is-ancestor", ancestor, descendant).exitCode() == 0;
    }

    /**
     * Runs a Git inspection with a caller-selected bounded output limit.
     *
     * <p>Ordinary command evidence retains the default 65,536-byte bound. A
     * structured inspection may require a larger bounded result when its complete projection is
     * needed for correctness.</p>
     *
     * @param workdir        Git working directory
     * @param maxOutputBytes maximum output retained for this inspection
     * @param arguments      Git arguments after {@code git}
     * @return bounded output and process exit code
     * @throws IOException if Git fails to start or times out
     */
    static Result runResult(Path workdir, int maxOutputBytes, String... arguments) throws IOException {
        return runInternal(workdir, null, DEFAULT_TIMEOUT, false, maxOutputBytes, false, arguments);
    }

    // region Execution

    /**
     * Runs one hardened Git command under the default output bound and with the system configuration disabled.
     *
     * @param workdir   Git working directory
     * @param index     explicit index file, or {@code null} for the repository's own
     * @param timeout   maximum process lifetime
     * @param required  whether a nonzero exit is a failure
     * @param arguments Git arguments after {@code git}
     * @return the process result
     * @throws IOException if Git fails to start, times out, or exits nonzero when required
     */
    private static Result runInternal(Path workdir, Path index, Duration timeout, boolean required, String... arguments) throws IOException {
        return runInternal(workdir, index, timeout, required, DEFAULT_MAX_OUTPUT_BYTES, false, arguments);
    }

    /**
     * Runs one hardened Git command: no hooks (an empty temporary hooks directory), no signing, no fsmonitor, no
     * background maintenance, no prompts or editors, a fixed identity, and the global configuration ignored.
     *
     * @param workdir        Git working directory
     * @param index          explicit index file, or {@code null} for the repository's own
     * @param timeout        maximum process lifetime
     * @param required       whether a nonzero exit is a failure
     * @param maxOutputBytes maximum output retained
     * @param systemConfig   whether to keep the system configuration and the configured ssh program, as a remote
     *                       command needs
     * @param arguments      Git arguments after {@code git}
     * @return the process result
     * @throws IOException if Git fails to start, times out, or exits nonzero when required
     */
    private static Result runInternal(Path workdir, Path index, Duration timeout, boolean required, int maxOutputBytes, boolean systemConfig, String... arguments) throws IOException {
        var hooks = Files.createTempDirectory("synesis-empty-hooks-");
        try {
            var command = command(hooks, systemConfig, arguments);
            var environment = environment(workdir, index, systemConfig);
            var result = ProcessCommandRunner.execute(command, workdir, environment, timeout, maxOutputBytes);
            if (required && result.exitCode() != 0) {
                throw new IOException("Git command failed: command=" + command + ", directory=" + workdir + ", exit=" + result.exitCode() + ", output=" + result.output());
            }

            return new Result(result.exitCode(), result.output().trim(), result.bytes());
        } finally {
            Files.deleteIfExists(hooks);
        }
    }

    /**
     * Builds the command line: {@code git}, the hardening {@code -c} options, then the caller's arguments.
     *
     * @param hooks        empty directory used as the hooks path
     * @param systemConfig whether this is a remote command, which keeps the person's ssh setup
     * @param arguments    Git arguments after the options
     * @return the full command
     */
    private static List<String> command(Path hooks, boolean systemConfig, String... arguments) {
        var options = new ArrayList<>(List.of("core.hooksPath=" + hooks,
                "commit.gpgSign=false",
                "tag.gpgSign=false",
                "core.fsmonitor=false",
                "user.name=" + IDENTITY_NAME,
                "user.email=" + IDENTITY_EMAIL,
                "protocol.ext.allow=never",
                // Git 2.29+ starts a detached `git maintenance run --auto` after a commit or merge, which can still be writing in .git when Synesis
                // moves or deletes a checkout; the person's own git commands keep doing maintenance
                "maintenance.auto=false",
                "gc.auto=0"));
        if (!systemConfig) {
            // A local command has no use for a configured ssh program
            options.add("core.sshCommand=false");
        }

        var command = new ArrayList<>(List.of("git"));
        options.forEach(option -> command.addAll(List.of("-c", option)));
        command.addAll(List.of(arguments));
        return command;
    }

    /**
     * Builds the environment overrides that keep Git non-interactive and bound to the control side's view of a linked
     * worktree.
     *
     * @param workdir      Git working directory
     * @param index        explicit index file, or {@code null}
     * @param systemConfig whether to keep the system configuration
     * @return environment overrides
     */
    private static Map<String, String> environment(Path workdir, Path index, boolean systemConfig) {
        var disabled = isWindows() ? WINDOWS_NO_OP_COMMAND : POSIX_NO_OP_COMMAND;
        var environment = new HashMap<String, String>();
        if (!systemConfig) {
            environment.put("GIT_CONFIG_NOSYSTEM", "1");
        }

        environment.put("GIT_CONFIG_NOGLOBAL", "1");
        environment.put("GIT_TERMINAL_PROMPT", "0");
        environment.put("GIT_OPTIONAL_LOCKS", "0");
        environment.put("GIT_ASKPASS", disabled);
        environment.put("GIT_EDITOR", disabled);
        environment.put("GIT_SEQUENCE_EDITOR", disabled);
        environment.put("GIT_AUTHOR_NAME", IDENTITY_NAME);
        environment.put("GIT_AUTHOR_EMAIL", IDENTITY_EMAIL);
        environment.put("GIT_COMMITTER_NAME", IDENTITY_NAME);
        environment.put("GIT_COMMITTER_EMAIL", IDENTITY_EMAIL);
        if (index != null) {
            environment.put("GIT_INDEX_FILE", index.toString());
        }

        var binding = GitWorktreeBinding.of(workdir);
        if (binding != null) {
            binding.applyTo(environment);
        }

        return environment;
    }

    /**
     * Tells whether this JVM runs on Windows, where the no-op command must be a {@code cmd.exe} line.
     *
     * @return {@code true} on Windows
     */
    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    // region Nested types

    /**
     * Result of one Git process.
     */
    public static final class Result {

        /**
         * Process exit code.
         */
        private final int exitCode;

        /**
         * Bounded, trimmed UTF-8 output.
         */
        private final String output;

        /**
         * Bounded raw output, untrimmed.
         */
        private final byte[] bytes;

        /**
         * Creates a Git process result.
         *
         * @param exitCode process exit code
         * @param output   bounded UTF-8 process output
         * @param bytes    bounded raw process output
         */
        private Result(int exitCode, String output, byte[] bytes) {
            this.exitCode = exitCode;
            this.output = output;
            this.bytes = bytes.clone();
        }

        /**
         * Returns the process exit code.
         *
         * @return process exit code
         */
        public int exitCode() {
            return exitCode;
        }

        /**
         * Returns the bounded process output.
         *
         * @return bounded UTF-8 process output
         */
        public String output() {
            return output;
        }

        /**
         * Returns a copy of the bounded raw output.
         *
         * @return bounded raw process output
         */
        byte[] bytes() {
            return bytes.clone();
        }
    }
}
