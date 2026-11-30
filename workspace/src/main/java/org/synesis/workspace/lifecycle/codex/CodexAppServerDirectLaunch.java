package org.synesis.workspace.lifecycle.codex;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.synesis.workspace.lifecycle.codex.CodexAppServerLifecycleService.AppServerProcess;
import org.synesis.workspace.lifecycle.codex.protocol.LifecycleControlRequestEnvelope;

/**
 * Builds and starts the real direct {@code codex app-server} process for one binding.
 *
 * <p>This is the only place that knows the launch command, the environment variables and the
 * {@code -c} overrides that carry the exact binding into the App Server. It is stateless and kept
 * apart from {@link CodexAppServerLifecycleService} so the lifecycle state machine does not mix
 * process-launch configuration with attachment state.
 */
final class CodexAppServerDirectLaunch {

    // region Constructors

    /**
     * Prevents instantiation of this static utility.
     */
    private CodexAppServerDirectLaunch() {
    }

    // region Launch

    /**
     * Starts one App Server in the exact assigned worktree and captures its process identity.
     *
     * @param authority verified authority context
     * @return launched process attachment
     * @throws IOException when launch fails
     */
    static AppServerProcess launch(LifecycleControlRequestEnvelope.AuthorityContext authority) throws IOException {
        List<String> command = configuredCommand(authority);
        ProcessBuilder builder = new ProcessBuilder(command).directory(Path.of(authority.realWorktree()).toFile()).redirectError(ProcessBuilder.Redirect.PIPE);
        builder.environment().put("SYNESIS_MCP_PROJECT", authority.controlProjectRoot());
        builder.environment().put("SYNESIS_MCP_CONNECTION_INSTANCE_ID", authority.connectionInstanceId());
        builder.environment().put("SYNESIS_MCP_PROVIDER", authority.provider());
        Process process = builder.start();
        var info = ProcessHandle.of(process.pid()).map(ProcessHandle::info).orElse(null);
        String executable = info == null ? command.getFirst() : info.command().orElse(command.getFirst());
        // Windows commonly exposes the executable and start instant but omits ProcessHandle.Info.commandLine(), so the
        // identity the repeated-discovery inspector can observe is kept; a synthetic argv would make a verified
        // attachment look unowned during shutdown
        String commandIdentity = info == null ? executable : info.commandLine().orElse(executable);
        long started = info == null ? System.currentTimeMillis() : info.startInstant().map(Instant::toEpochMilli).orElse(System.currentTimeMillis());
        return new AppServerProcess(process, executable, commandIdentity, started);
    }

    /**
     * Builds the launch command with the binding passed as per-server environment overrides.
     *
     * @param authority verified authority context
     * @return command
     */
    private static List<String> configuredCommand(LifecycleControlRequestEnvelope.AuthorityContext authority) {
        List<String> command = new ArrayList<>(configuredCommand());
        // Codex 0.145.0 does not reliably pass parent environment variables to configured MCP subprocesses, so the
        // binding also goes through Codex's per-server env overrides; the inherited variables stay as a fallback
        command.add("-c");
        command.add("mcp_servers.synesis.env.SYNESIS_MCP_PROJECT=" + codexConfigString(authority.controlProjectRoot()));
        command.add("-c");
        command.add("mcp_servers.synesis.env.SYNESIS_MCP_CONNECTION_INSTANCE_ID=" + codexConfigString(authority.connectionInstanceId()));
        command.add("-c");
        command.add("mcp_servers.synesis.env.SYNESIS_MCP_PROVIDER=" + codexConfigString(authority.provider()));
        return List.copyOf(command);
    }

    /**
     * Reads the App Server command, {@code codex app-server} unless {@code SYNESIS_CODEX_APP_SERVER_COMMAND} names another.
     *
     * @return command tokens
     */
    private static List<String> configuredCommand() {
        String configured = System.getenv("SYNESIS_CODEX_APP_SERVER_COMMAND");
        if (configured == null || configured.isBlank()) {
            return List.of("codex", "app-server");
        }
        String[] tokens = configured.trim().split("\\s+");
        return List.of(tokens);
    }

    /**
     * Quotes a value as a Codex configuration string, with forward slashes so no backslash needs escaping.
     *
     * @param value value
     * @return quoted value
     */
    private static String codexConfigString(String value) {
        String normalized = value.replace('\\', '/');
        return "\"" + normalized.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
