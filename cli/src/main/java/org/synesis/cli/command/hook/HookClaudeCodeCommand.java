package org.synesis.cli.command.hook;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.ProjectOptions;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.hook.HookApplicationService;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Runs the Claude Code hook adapter with clean JSON stdout.
 */
@Command(name = "claude", description = "Process a Claude Code PreToolUse or Stop event.", mixinStandardHelpOptions = true)
public final class HookClaudeCodeCommand implements Callable<Integer> {

    // region Constants

    /**
     * Claude Code blocks the tool call on exit code 2 and shows stderr to the agent.
     */
    private static final int BLOCK_EXIT_CODE = 2;

    /**
     * Largest event read, in bytes. A Write event carries the whole file, so this is far above the Codex hook's 128 KiB;
     * it only keeps a runaway or hostile stream from exhausting memory.
     */
    static final int MAX_EVENT_BYTES = 16 * 1024 * 1024;

    /**
     * Refusal shown to the agent when an event exceeds {@link #MAX_EVENT_BYTES}.
     */
    private static final String TOO_LARGE = "Synesis refused this tool call: its hook event is larger than " + MAX_EVENT_BYTES + " bytes.";

    // endregion

    // region Fields

    /**
     * The composed CLI runtime.
     */
    private final CliRuntime runtime;

    /**
     * Initialized project directory (default: current directory).
     */
    @Option(names = "--project", description = "Initialized project directory (default: current directory).")
    private String project;

    /**
     * Advanced local profile override.
     */
    @Option(names = "--profile", description = "Advanced local profile override.")
    private String profile;

    // endregion

    // region Constructors

    /**
     * Creates the command.
     *
     * @param runtime composed runtime
     */
    public HookClaudeCodeCommand(CliRuntime runtime) {
        this.runtime = runtime;
    }

    // endregion

    // region Public methods

    /**
     * Processes one event. A failure to process anything but a Stop event blocks the tool call (exit code 2 with the
     * reason on stderr, the one failure Claude Code treats as a refusal: every other non-zero exit lets the call run).
     * An event over {@link #MAX_EVENT_BYTES} is refused the same way, unread.
     *
     * @return stable exit code
     */
    @Override
    public Integer call() {
        String event;
        try {
            var bytes = System.in.readNBytes(MAX_EVENT_BYTES + 1);
            if (bytes.length > MAX_EVENT_BYTES) {
                runtime.terminal().stderr(TOO_LARGE);
                return BLOCK_EXIT_CODE;
            }

            event = new String(bytes, StandardCharsets.UTF_8).trim();
        } catch (IOException unreadable) {
            event = "";
        }
        try {
            var location = ProjectOptions.locate(runtime, project);
            Path resolved = ProjectOptions.profile(location, profile);
            var result = runtime.hookService().claudeCode(resolved, new ByteArrayInputStream(event.getBytes(StandardCharsets.UTF_8)));
            runtime.terminal().stdout(result.responseJson());
            if (result.humanReason() != null && !result.humanReason().isBlank()) {
                runtime.terminal().stderr("HINT=" + result.humanReason());
            }
            return ExitCodes.OK;
        } catch (ProjectApplicationService.ProjectApplicationException | IOException | RuntimeException failure) {
            if (HookApplicationService.blocksWhenUndecided(event)) {
                runtime.terminal().stderr("Synesis could not process this tool call (project not initialized or hook failure), so it is refused.");
                return BLOCK_EXIT_CODE;
            }
            return ExitCodes.LOCAL_CONFIGURATION;
        }
    }

    // endregion
}
