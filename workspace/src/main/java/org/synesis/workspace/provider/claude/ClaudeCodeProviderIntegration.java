package org.synesis.workspace.provider.claude;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.provider.AgentLogEntry;
import org.synesis.workspace.provider.AgentTokenUsage;
import org.synesis.workspace.provider.ProviderIntegration;
import org.synesis.workspace.provider.ProviderMcpEvidenceTier;
import org.synesis.workspace.provider.ProviderSupportLevel;
import org.synesis.workspace.provider.StreamEvents;

/**
 * Claude Code provider configuration and synthetic hook contract.
 *
 * <p>A headless Claude Code session runs with project settings only, the Synesis MCP tools and the read-only file
 * tools: every change goes through Synesis.
 */
public final class ClaudeCodeProviderIntegration implements ProviderIntegration {

    /**
     * The one field of {@code claude auth status --json} that is read.
     */
    private static final Pattern LOGGED_IN = Pattern.compile("\"loggedIn\"\\s*:\\s*(true|false)");

    /**
     * The identifier of the managed Stop hook.
     */
    private static final String STOP_HOOK_ID = "synesis-claude-code-stop";

    /**
     * The Stop hook's timeout: the ten-minute hold plus a minute to answer. A long, as ProviderJson reads a written
     * number back, so a written entry compares equal to this one.
     */
    private static final long STOP_HOOK_TIMEOUT_SECONDS = 660L;

    /**
     * The identifier of the managed PreToolUse hook.
     */
    private static final String HOOK_ID = "synesis-claude-code";

    /**
     * The tools the PreToolUse hook sees.
     */
    private static final String HOOK_MATCHER = "Edit|Write|Bash|PowerShell|Read|Glob|Grep";

    /**
     * Creates the Claude Code integration.
     */
    public ClaudeCodeProviderIntegration() {
    }

    /**
     * Returns {@code claude}.
     *
     * @return provider identifier
     */
    @Override
    public String id() {
        return "claude";
    }

    /**
     * {@code claude auth status} answers with JSON that holds {@code "loggedIn": true|false} (checked against Claude
     * Code 2.1, 2026-10-20); only that field is read, never the account it names.
     *
     * @return the sign-in status arguments
     */
    @Override
    public Optional<List<String>> signInStatusArguments() {
        return Optional.of(List.of("auth", "status", "--json"));
    }

    /**
     * Reads the {@code loggedIn} field of the sign-in status.
     *
     * @param exitCode the status command's exit code, which is not needed
     * @param output   what it printed
     * @return the sign-in state, unknown when the field is absent
     */
    @Override
    public SignIn signInState(int exitCode, String output) {
        var answer = LOGGED_IN.matcher(output == null ? "" : output);
        if (!answer.find()) {
            return SignIn.UNKNOWN;
        }

        return Boolean.parseBoolean(answer.group(1)) ? SignIn.SIGNED_IN : SignIn.SIGNED_OUT;
    }

    /**
     * Returns the provider's maturity.
     *
     * @return {@link ProviderSupportLevel#EXPERIMENTAL}
     */
    @Override
    public ProviderSupportLevel supportLevel() {
        return ProviderSupportLevel.EXPERIMENTAL;
    }

    /**
     * Returns the MCP evidence tier.
     *
     * @return {@link ProviderMcpEvidenceTier#MCP_CONFIRMED_WORKING}
     */
    @Override
    public ProviderMcpEvidenceTier mcpEvidenceTier() {
        return ProviderMcpEvidenceTier.MCP_CONFIRMED_WORKING;
    }

    /**
     * Resolves the project's Claude Code settings, which hold the hooks.
     *
     * @param projectRoot project root
     * @return {@code .claude/settings.json}
     */
    @Override
    public Path configurationPath(Path projectRoot) {
        return projectRoot.resolve(".claude/settings.json");
    }

    /**
     * Resolves the Claude Code project-scoped MCP configuration.
     *
     * @param projectRoot project root
     * @return Claude Code project MCP configuration
     */
    @Override
    public Path mcpConfigurationPath(Path projectRoot) {
        return projectRoot.resolve(".mcp.json");
    }

    /**
     * Builds a project-scoped MCP entry. The trusted environment root preserves Claude's local project context
     * without passing a project argument to the shared MCP CLI.
     *
     * @param launcher    generated Synesis MCP launcher
     * @param projectRoot initialized project root
     * @return JSON-compatible MCP server entry
     */
    @Override
    public Map<String, Object> managedMcpServer(Path launcher, Path projectRoot) {
        var server = new LinkedHashMap<>(ProviderIntegration.super.managedMcpServer(launcher, projectRoot));
        server.put("args", List.of("mcp", "--provider", id()));
        server.put("env", Map.of("SYNESIS_MCP_PROJECT", projectRoot.toAbsolutePath().normalize().toString()));
        return server;
    }

    /**
     * Runs Claude Code in print mode against the project's own MCP configuration.
     *
     * <p>Print mode does not load a project-scoped {@code .mcp.json} without an interactive approval, so the file is
     * named explicitly and nothing else is loaded. Only the Synesis tools and Claude Code's read-only tools are
     * allowed: every change and command goes through Synesis, which is the rule the project instructions state.</p>
     *
     * @return the headless session
     */
    @Override
    public Optional<HeadlessSession> headlessSession() {
        return Optional.of(new HeadlessSession() {

            /**
             * Builds the command that starts a session.
             *
             * @param projectRoot the project
             * @param options     the session's options
             * @return the command
             */
            @Override
            public List<String> startCommand(Path projectRoot, HeadlessOptions options) {
                var command = new ArrayList<>(List.of("claude", "-p", "--output-format", "stream-json", "--verbose",
                        "--mcp-config", mcpConfigurationPath(projectRoot).toAbsolutePath().normalize().toString(), "--strict-mcp-config"));
                if (options.model() != null) {
                    command.addAll(List.of("--model", options.model()));
                }

                if (options.effort() != null) {
                    command.addAll(List.of("--effort", options.effort()));
                }

                // Project settings only: they carry the hooks Synesis installs. The user's own settings cannot widen the
                // run, and dontAsk denies whatever is not allowed, whatever default mode the project file names
                command.addAll(List.of("--setting-sources", "project", "--permission-mode", "dontAsk"));
                command.addAll(List.of("--allowedTools", "mcp__synesis", "Read", "Glob", "Grep"));
                // Last, because both tool lists are variadic. The prompt arrives on standard input, so nothing follows
                command.addAll(List.of("--disallowedTools", "Bash", "PowerShell", "Edit", "Write", "NotebookEdit", "WebFetch", "WebSearch", "Task", "Agent"));
                return List.copyOf(command);
            }

            /**
             * Builds the command that resumes a session.
             *
             * @param projectRoot       the project
             * @param providerSessionId the session to resume
             * @param options           the session's options
             * @return the command
             */
            @Override
            public List<String> resumeCommand(Path projectRoot, String providerSessionId, HeadlessOptions options) {
                var command = new ArrayList<>(startCommand(projectRoot, options));
                // Inserted ahead of the variadic tool lists, which would otherwise swallow it
                command.addAll(2, List.of("--resume", providerSessionId));
                return List.copyOf(command);
            }

            /**
             * Reads the session identifier from the {@code system} event.
             *
             * @param outputLine one output line
             * @return the identifier, or empty for any other line
             */
            @Override
            public Optional<String> sessionId(String outputLine) {
                return announcedIdentifier(outputLine, "system", "session_id");
            }

            /**
             * Returns the environment the session needs; Claude Code starts a stdio MCP server with its own.
             *
             * @param options the session's options
             * @return the connection instance variable, when one is set
             */
            @Override
            public Map<String, String> environment(HeadlessOptions options) {
                return options.connectionInstanceId() == null ? Map.of() : Map.of(CONNECTION_INSTANCE_VARIABLE, options.connectionInstanceId());
            }

            /**
             * Reads the log entries of one output line.
             *
             * @param outputLine one output line
             * @return the entries, none for a line that is not an event
             */
            @Override
            public List<AgentLogEntry> logEntries(String outputLine) {
                return claudeEntries(StreamEvents.parse(outputLine));
            }

            /**
             * Reads the tokens of one output line: an assistant message reports its request, the closing result the run's total.
             *
             * @param outputLine one output line
             * @return the usage, empty for a line that reports none
             */
            @Override
            public Optional<AgentTokenUsage> tokenUsage(String outputLine) {
                return claudeUsage(StreamEvents.parse(outputLine));
            }
        });
    }

    /**
     * The rule file earlier versions wrote so that Claude Code, which does not read {@code AGENTS.md}, would import
     * the managed {@code AGENTS.md} block. Neither exists any more: Claude Code learns the rules from the
     * {@code synesis-provider-manual} skill and the MCP server's instructions.
     *
     * @param projectRoot control project root
     * @return the retired Claude Code rule file
     */
    @Override
    public Optional<Path> retiredProjectInstructions(Path projectRoot) {
        return Optional.of(projectRoot.resolve(".claude/rules/synesis.md").toAbsolutePath().normalize());
    }

    /**
     * Returns the identifier of the managed PreToolUse hook.
     *
     * @return the hook identifier
     */
    @Override
    public String managedHookId() {
        return HOOK_ID;
    }

    /**
     * The shell tools are matched so a command that only sleeps is refused there too (ADR-0099), and the file-reading
     * tools so that Synesis's state and keys stay unreadable to them (ADR-0104).
     *
     * @return the tool matcher
     */
    @Override
    public String matcher() {
        return HOOK_MATCHER;
    }

    /**
     * Holds an agent told WAIT on its Stop event until something arrives for its lane (ADR-0099). Claude Code lets the
     * turn end when a hook outlives its timeout, so the timeout is the hold, ten minutes, plus a minute to answer.
     *
     * @param launcher generated Synesis launcher
     * @param profile  local provider profile
     * @return the hook entry
     */
    @Override
    public Map<String, Object> managedStopHook(Path launcher, Path profile) {
        var command = new LinkedHashMap<String, Object>();
        command.put("type", "command");
        command.put("command", hookCommand(launcher, profile));
        command.put("timeout", STOP_HOOK_TIMEOUT_SECONDS);
        var hook = new LinkedHashMap<String, Object>();
        hook.put("id", STOP_HOOK_ID);
        hook.put("hooks", List.of(command));
        return hook;
    }

    /**
     * Identifies the managed Stop hook.
     *
     * @param value candidate JSON value
     * @return true when the value is the managed Stop hook
     */
    @Override
    public boolean isManagedStopHook(Object value) {
        return value instanceof Map<?, ?> hook && STOP_HOOK_ID.equals(hook.get("id"));
    }

    /**
     * Runs the adapter on a protected and an unprotected edit event and reports what it answered.
     *
     * @param profile     local provider profile
     * @param projectRoot project root
     * @return the check's result
     */
    @Override
    public SyntheticCheck syntheticCheck(Path profile, Path projectRoot) {
        var adapter = new ClaudeCodeHookAdapter(profile);
        var blocked = adapter.processJson(editEvent(projectRoot, "src/protected.txt"));
        var allowed = adapter.processJson(editEvent(projectRoot, "src/free.txt"));
        return new SyntheticCheck(blocked.outcome() == ClaudeCodeHookAdapter.Outcome.BLOCKED,
                allowed.outcome() == ClaudeCodeHookAdapter.Outcome.ALLOWED,
                StreamEvents.parse(blocked.responseJson()) != null && StreamEvents.parse(allowed.responseJson()) != null,
                blocked.responseJson(),
                allowed.responseJson());
    }

    /**
     * Builds a synthetic Edit event, written as JSON so a Windows path's backslashes are escaped.
     *
     * @param projectRoot the project the event runs in
     * @param path        the edited file
     * @return the event JSON
     */
    private static String editEvent(Path projectRoot, String path) {
        var event = new LinkedHashMap<String, Object>();
        event.put("tool_name", "Edit");
        event.put("cwd", projectRoot.toString());
        event.put("tool_input", Map.of("file_path", path));
        return ProviderJson.write(event);
    }

    /**
     * Reads the usage of one {@code stream-json} event. An assistant message carries its request's usage, repeated on every line of the
     * same message, so the message identifier lets a reader count it once; the closing {@code result} carries the run's total.
     *
     * @param event the parsed event, or {@code null}
     * @return the usage, empty for an event that carries none
     */
    private static Optional<AgentTokenUsage> claudeUsage(Map<?, ?> event) {
        if (event == null) {
            return Optional.empty();
        }

        var type = StreamEvents.text(event, "type");
        var message = event.get("message") instanceof Map<?, ?> body ? body : Map.of();
        var source = "result".equals(type) ? event.get("usage") : "assistant".equals(type) ? message.get("usage") : null;
        if (!(source instanceof Map<?, ?> usage)) {
            return Optional.empty();
        }

        return Optional.of(new AgentTokenUsage("result".equals(type) ? "" : StreamEvents.text(message, "id"), AgentTokenUsage.count(usage, "input_tokens"),
                AgentTokenUsage.count(usage, "cache_read_input_tokens"), AgentTokenUsage.count(usage, "cache_creation_input_tokens"),
                AgentTokenUsage.count(usage, "output_tokens"), "result".equals(type)));
    }

    /**
     * Reads one {@code stream-json} event: the assistant's text and tool calls, the tool results the user turn carries
     * back, and a failed run. The closing {@code result} event repeats the last message, so only its failure is read.
     *
     * @param event the parsed event, or {@code null}
     * @return the entries
     */
    private static List<AgentLogEntry> claudeEntries(Map<?, ?> event) {
        if (event == null) {
            return List.of();
        }

        var type = StreamEvents.text(event, "type");
        if ("result".equals(type)) {
            return Boolean.TRUE.equals(event.get("is_error")) ? List.of(new AgentLogEntry(AgentLogEntry.Kind.FAILED, "", StreamEvents.text(event, "result"))) : List.of();
        }

        if (!(event.get("message") instanceof Map<?, ?> message) || !(message.get("content") instanceof List<?> blocks)) {
            return List.of();
        }

        var entries = new ArrayList<AgentLogEntry>();
        for (var block : blocks) {
            if (!(block instanceof Map<?, ?> part)) {
                continue;
            }

            switch (StreamEvents.text(part, "type")) {
                case "text" -> {
                    if (type.equals("assistant")) {
                        entries.add(new AgentLogEntry(AgentLogEntry.Kind.SAID, "", StreamEvents.text(part, "text")));
                    }
                }
                case "tool_use" -> entries.add(new AgentLogEntry(AgentLogEntry.Kind.CALLED, StreamEvents.text(part, "name"), ProviderJson.write(part.get("input"))));
                case "tool_result" -> entries.add(new AgentLogEntry(Boolean.TRUE.equals(part.get("is_error")) ? AgentLogEntry.Kind.FAILED : AgentLogEntry.Kind.RESULT, "", toolResultText(part.get("content"))));
                default -> {
                    // Thinking and other blocks are not logged
                }
            }
        }

        return entries;
    }

    /**
     * Reads a tool result, which is text, or a list of blocks of which the text ones and the names of loaded tools are
     * read.
     *
     * @param content the result's content
     * @return the text
     */
    private static String toolResultText(Object content) {
        if (content instanceof String text) {
            return text;
        }

        var text = new StringBuilder();
        if (content instanceof List<?> blocks) {
            for (var block : blocks) {
                if (block instanceof Map<?, ?> part) {
                    var piece = part.get("text") instanceof String words ? words : StreamEvents.text(part, "tool_name");
                    text.append(text.isEmpty() || piece.isEmpty() ? "" : " ").append(piece);
                }
            }
        }

        return text.toString();
    }

    /**
     * Reads an identifier from a JSON event line of the given type; any other line yields nothing.
     *
     * @param outputLine one output line
     * @param eventType  the event type that carries the identifier
     * @param field      the identifier's field
     * @return the identifier, or empty
     */
    private static Optional<String> announcedIdentifier(String outputLine, String eventType, String field) {
        if (outputLine == null || !outputLine.contains(field)) {
            return Optional.empty();
        }

        var event = StreamEvents.parse(outputLine);
        if (event != null && eventType.equals(event.get("type")) && event.get(field) instanceof String identifier && !identifier.isBlank()) {
            return Optional.of(identifier);
        }

        return Optional.empty();
    }
}
