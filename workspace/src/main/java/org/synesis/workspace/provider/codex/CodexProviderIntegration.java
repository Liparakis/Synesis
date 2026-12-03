package org.synesis.workspace.provider.codex;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.provider.AgentLogEntry;
import org.synesis.workspace.provider.AgentTokenUsage;
import org.synesis.workspace.provider.ProviderIntegration;
import org.synesis.workspace.provider.ProviderMcpEvidenceTier;
import org.synesis.workspace.provider.ProviderSupportLevel;
import org.synesis.workspace.provider.StreamEvents;

/**
 * Codex project-local PreToolUse provider integration.
 *
 * <p>A headless Codex session runs in Codex's read-only sandbox with the Synesis tools approved, so a change can only
 * reach the project through Synesis.
 */
public final class CodexProviderIntegration implements ProviderIntegration {

    /**
     * The identifier of the managed PreToolUse hook.
     */
    private static final String HOOK_ID = "synesis-codex";

    /**
     * The identifier of the managed session-start hook.
     */
    private static final String SESSION_HOOK_ID = "synesis-codex-session";

    /**
     * The tool the PreToolUse hook sees.
     */
    private static final String HOOK_MATCHER = "^apply_patch$";

    /**
     * The events the session-start hook sees.
     */
    private static final String SESSION_HOOK_MATCHER = "startup|resume";

    /**
     * What every managed hook command ends with.
     */
    private static final String HOOK_ARGUMENTS = " hook codex";

    /**
     * Creates the Codex integration.
     */
    public CodexProviderIntegration() {
    }

    /**
     * Returns {@code codex}.
     *
     * @return provider identifier
     */
    @Override
    public String id() {
        return "codex";
    }

    /**
     * {@code codex login status} prints "Logged in using ..." with exit 0, or "Not logged in" (checked
     * against Codex 0.163, 2026-10-20). A version without the command answers with a usage error and is
     * reported as unknown.
     *
     * @return the sign-in status arguments
     */
    @Override
    public Optional<List<String>> signInStatusArguments() {
        return Optional.of(List.of("login", "status"));
    }

    /**
     * Reads the last non-blank line of the sign-in status, since Codex may print a warning before its answer.
     *
     * @param exitCode the status command's exit code
     * @param output   what it printed
     * @return the sign-in state
     */
    @Override
    public SignIn signInState(int exitCode, String output) {
        // Codex may print a warning before its answer, so the answer is the last non-blank line.
        String answer = output == null ? "" : output.lines().map(String::strip).filter(line -> !line.isEmpty()).reduce((first, last) -> last).orElse("").toLowerCase(Locale.ROOT);
        if (answer.startsWith("not logged in")) {
            return SignIn.SIGNED_OUT;
        }
        return exitCode == 0 && answer.startsWith("logged in") ? SignIn.SIGNED_IN : SignIn.UNKNOWN;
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
     * Resolves the project's Codex hook file.
     *
     * @param projectRoot project root
     * @return {@code .codex/hooks.json}
     */
    @Override
    public Path configurationPath(Path projectRoot) {
        return projectRoot.resolve(".codex/hooks.json");
    }

    /**
     * Resolves the user's Codex configuration, which holds the MCP servers of every project.
     *
     * @param projectRoot project root, which does not matter
     * @return {@code ~/.codex/config.toml}, or {@code null} without a home directory
     */
    @Override
    public Path mcpConfigurationPath(Path projectRoot) {
        String userHome = System.getProperty("user.home");
        if (userHome == null || userHome.isBlank()) {
            return null;
        }
        return Path.of(userHome, ".codex", "config.toml");
    }

    /**
     * Runs Codex with {@code codex exec}, reading the prompt from standard input. Codex finds the
     * Synesis server through its own configuration and the project through the working directory.
     *
     * <p>The session is started in Codex's read-only sandbox with the Synesis server's tools
     * approved (ADR-0091). Codex starts in the project checkout, and it runs a project's hooks
     * only after a person has reviewed them, which a headless session has nobody to do: the hook
     * that should route a native write into the lane never ran, and a write reached the checkout.
     * Read-only makes that write impossible instead of forbidden. Alone it would also refuse
     * every Synesis tool, which is the only way such a session may change anything. Neither
     * setting loosens what Codex may do outside the Synesis tools.</p>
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
                List<String> command = new ArrayList<>(List.of("codex", "exec", "--json", "--cd", projectRoot.toAbsolutePath().normalize().toString()));
                command.addAll(sessionArguments(options));
                command.add("-");
                return List.copyOf(command);
            }

            /**
             * Builds the command that resumes a session.
             *
             * @param projectRoot       the project
             * @param providerSessionId the thread to resume
             * @param options           the session's options
             * @return the command
             */
            @Override
            public List<String> resumeCommand(Path projectRoot, String providerSessionId, HeadlessOptions options) {
                List<String> command = new ArrayList<>(List.of("codex", "exec", "resume", providerSessionId, "--json"));
                command.addAll(sessionArguments(options));
                command.add("-");
                return List.copyOf(command);
            }

            /**
             * Reads the thread identifier from the {@code thread.started} event.
             *
             * @param outputLine one output line
             * @return the identifier, or empty for any other line
             */
            @Override
            public Optional<String> sessionId(String outputLine) {
                if (outputLine == null || !outputLine.contains("thread.started")) {
                    return Optional.empty();
                }

                var event = StreamEvents.parse(outputLine);
                if (event != null && "thread.started".equals(event.get("type")) && event.get("thread_id") instanceof String thread && !thread.isBlank()) {
                    return Optional.of(thread);
                }

                return Optional.empty();
            }

            /**
             * Returns the environment the session needs; the Stop hook finds the agent's wait by this identity.
             *
             * @param options the session's options
             * @return the connection instance variable, when one is set
             */
            @Override
            public Map<String, String> environment(HeadlessOptions options) {
                // Codex's MCP servers get the identity through the configuration above; its hooks get
                // Codex's own environment, and the Stop hook finds the agent's wait by this identity.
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
                return codexEntries(StreamEvents.parse(outputLine));
            }

            /**
             * Reads the tokens of one output line: a completed turn reports what it used in total.
             *
             * @param outputLine one output line
             * @return the usage, empty for a line that reports none
             */
            @Override
            public Optional<AgentTokenUsage> tokenUsage(String outputLine) {
                return codexUsage(StreamEvents.parse(outputLine));
            }
        });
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
     * Returns the tool matcher of the PreToolUse hook.
     *
     * @return the matcher
     */
    @Override
    public String matcher() {
        return HOOK_MATCHER;
    }

    /**
     * Reports that the project's hook file may hold the user's own hooks.
     *
     * @return {@code true}
     */
    @Override
    public boolean sharesHookFileWithUser() {
        return true;
    }

    /**
     * Reports that the MCP configuration is the user's, shared by every project.
     *
     * @return {@code true}
     */
    @Override
    public boolean usesGlobalMcpConfiguration() {
        return true;
    }

    /**
     * Reports that Codex sessions can be continued under management.
     *
     * @return {@code true}
     */
    @Override
    public boolean supportsManagedContinuity() {
        return true;
    }

    /**
     * Codex runs this project's hooks in a session the person starts only after they trust the project and review the
     * hooks in Codex, and Synesis never does that for them. That is a step of theirs, not a fault of the installation:
     * an agent Synesis starts needs neither (its writes go through Synesis in Codex's read-only sandbox, and it is given
     * Synesis's own Stop hook for its run, {@link CodexStopHook}), so the state is reported beside a healthy install
     * rather than as a degraded one (ADR-0099, 2026-10-18).
     *
     * @return {@code REVIEW_REQUIRED}
     */
    @Override
    public String trustStatus() {
        return "REVIEW_REQUIRED";
    }

    /**
     * Explains the trust step the person takes.
     *
     * @return the note
     */
    @Override
    public String trustNote() {
        return "Codex runs this project's hooks in a session you start only after you trust the project and review its hooks with /hooks in Codex; agents that synesis agents run starts do not need that.";
    }

    /**
     * Returns the hook command; Codex finds the project from its working directory, so no profile is passed.
     *
     * @param launcher generated Synesis launcher
     * @param profile  local profile, which is not used
     * @return the command
     */
    @Override
    public String hookCommand(Path launcher, Path profile) {
        return quote(launcher) + HOOK_ARGUMENTS;
    }

    /**
     * Returns the hook command for Windows, run through {@code cmd.exe}.
     *
     * @param launcher generated Synesis launcher
     * @param profile  local profile, which is not used
     * @return the command
     */
    @Override
    public String windowsHookCommand(Path launcher, Path profile) {
        return windowsHookCommand(launcher);
    }

    /**
     * Builds the managed PreToolUse hook, which carries no identifier.
     *
     * @param launcher generated Synesis launcher
     * @param profile  local profile
     * @return the hook entry
     */
    @Override
    public Map<String, Object> managedHook(Path launcher, Path profile) {
        return managedHook(matcher(), null, launcher, profile);
    }

    /**
     * Builds the managed session-start hook.
     *
     * @param launcher generated Synesis launcher
     * @param profile  local profile
     * @return the hook entry
     */
    @Override
    public Map<String, Object> managedSessionHook(Path launcher, Path profile) {
        return managedHook(SESSION_HOOK_MATCHER, SESSION_HOOK_ID, launcher, profile);
    }

    /**
     * Identifies the managed session-start hook.
     *
     * @param value candidate JSON value
     * @return true when the value is the managed session-start hook
     */
    @Override
    public boolean isManagedSessionHook(Object value) {
        return value instanceof Map<?, ?> hook && SESSION_HOOK_ID.equals(hook.get("id"));
    }

    /**
     * Identifies the managed PreToolUse hook by its matcher and its one command, since it has no identifier.
     *
     * @param value candidate JSON value
     * @return true when the value is the managed PreToolUse hook
     */
    @Override
    public boolean isManagedHook(Object value) {
        if (!(value instanceof Map<?, ?> hook) || !matcher().equals(hook.get("matcher"))) {
            return false;
        }
        if (!(hook.get("hooks") instanceof List<?> handlers) || handlers.size() != 1 || !(handlers.getFirst() instanceof Map<?, ?> handler)) {
            return false;
        }
        return "command".equals(handler.get("type")) && handler.get("command") instanceof String text && text.endsWith(HOOK_ARGUMENTS);
    }

    /**
     * Runs the adapter on a protected and an unprotected patch event and reports what it answered.
     *
     * @param profile     local provider profile
     * @param projectRoot project root
     * @return the check's result
     */
    @Override
    public SyntheticCheck syntheticCheck(Path profile, Path projectRoot) {
        var adapter = new CodexHookAdapter();
        String protectedEvent = event(projectRoot, "src/protected.txt");
        String allowedEvent = event(projectRoot, "src/free.txt");
        CodexHookAdapter.Result blocked = adapter.processJson(protectedEvent);
        CodexHookAdapter.Result allowed = adapter.processJson(allowedEvent);
        return new SyntheticCheck(blocked.outcome() == CodexHookAdapter.Outcome.BLOCKED,
                allowed.outcome() == CodexHookAdapter.Outcome.ALLOWED,
                StreamEvents.parse(blocked.responseJson()) != null && allowed.responseJson().isEmpty(),
                blocked.responseJson(),
                allowed.responseJson());
    }

    /**
     * Builds a synthetic apply-patch event.
     *
     * @param root the project the event runs in
     * @param path the patched file
     * @return the event JSON
     */
    private static String event(Path root, String path) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("command", "*** Begin Patch\n*** Update File: " + path + "\n*** End Patch");
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("hook_event_name", "PreToolUse");
        event.put("cwd", root.toAbsolutePath().normalize().toString());
        event.put("tool_name", "apply_patch");
        event.put("tool_input", input);
        return ProviderJson.write(event);
    }

    /**
     * Quotes a path for a hook command.
     *
     * @param path the path
     * @return the absolute path in double quotes
     */
    private static String quote(Path path) {
        return "\"" + path.toAbsolutePath().normalize().toString().replace("\"", "\\\"") + "\"";
    }

    /**
     * Builds the Windows hook command, run through {@code cmd.exe} so a quoted launcher path works.
     *
     * @param launcher generated Synesis launcher
     * @return the command
     */
    private static String windowsHookCommand(Path launcher) {
        return "cmd.exe /d /s /c \"" + quote(launcher) + HOOK_ARGUMENTS + "\"";
    }

    /**
     * Reads one {@code exec --json} event. Only a completed item says what happened: its message, its MCP call with
     * the answer, or its command with the output. A failed turn is read as a failure.
     *
     * @param event the parsed event, or {@code null}
     * @return the entries
     */
    private static List<AgentLogEntry> codexEntries(Map<?, ?> event) {
        if (event == null) {
            return List.of();
        }
        String type = StreamEvents.text(event, "type");
        if ("turn.failed".equals(type) || "error".equals(type)) {
            return List.of(new AgentLogEntry(AgentLogEntry.Kind.FAILED, "", failureText(event.get("error") == null ? event.get("message") : event.get("error"))));
        }
        if (!"item.completed".equals(type) || !(event.get("item") instanceof Map<?, ?> item)) {
            return List.of();
        }
        switch (StreamEvents.text(item, "type")) {
            case "agent_message":
                return List.of(new AgentLogEntry(AgentLogEntry.Kind.SAID, "", StreamEvents.text(item, "text")));
            case "mcp_tool_call":
                String tool = StreamEvents.text(item, "server") + "." + StreamEvents.text(item, "tool");
                var call = new AgentLogEntry(AgentLogEntry.Kind.CALLED, tool, ProviderJson.write(item.get("arguments")));
                return item.get("error") != null ? List.of(call, new AgentLogEntry(AgentLogEntry.Kind.FAILED, tool, failureText(item.get("error"))))
                        : List.of(call, new AgentLogEntry(AgentLogEntry.Kind.RESULT, tool, mcpResultText(item.get("result"))));
            case "command_execution":
                return List.of(new AgentLogEntry(AgentLogEntry.Kind.CALLED, "command", StreamEvents.text(item, "command")),
                        new AgentLogEntry(AgentLogEntry.Kind.RESULT, "command", StreamEvents.text(item, "aggregated_output")));
            default:
                return List.of();
        }
    }

    /**
     * Reads the usage of a completed turn. Its input count includes the tokens read from the cache, so those are taken out of it to keep
     * the two apart. A turn spans several model requests, so it says nothing of how full the context was.
     *
     * @param event the parsed event, or {@code null}
     * @return the turn's total, empty for any other event
     */
    private static Optional<AgentTokenUsage> codexUsage(Map<?, ?> event) {
        if (event == null || !"turn.completed".equals(StreamEvents.text(event, "type")) || !(event.get("usage") instanceof Map<?, ?> usage)) {
            return Optional.empty();
        }

        var cached = AgentTokenUsage.count(usage, "cached_input_tokens");
        return Optional.of(new AgentTokenUsage("", Math.max(0L, AgentTokenUsage.count(usage, "input_tokens") - cached), cached,
                AgentTokenUsage.count(usage, "cache_write_input_tokens"), AgentTokenUsage.count(usage, "output_tokens"), true));
    }

    /**
     * Reads an MCP result, a list of content blocks of which the text ones are read.
     *
     * @param result the result object
     * @return the text
     */
    private static String mcpResultText(Object result) {
        var text = new StringBuilder();
        if (result instanceof Map<?, ?> answer && answer.get("content") instanceof List<?> blocks) {
            for (Object block : blocks) {
                if (block instanceof Map<?, ?> part && part.get("text") instanceof String words) {
                    text.append(text.isEmpty() ? "" : " ").append(words);
                }
            }
        }
        return text.toString();
    }

    /**
     * Reads the message of a failure.
     *
     * @param failure an error object or value
     * @return its message, or the value as text
     */
    private static String failureText(Object failure) {
        return failure instanceof Map<?, ?> detail && detail.get("message") instanceof String message ? message : String.valueOf(failure);
    }

    /**
     * Builds the arguments every session takes, as configuration overrides since {@code exec resume} takes no
     * sandbox flag.
     *
     * @param options the session's options
     * @return the arguments
     */
    private static List<String> sessionArguments(HeadlessOptions options) {
        List<String> arguments = new ArrayList<>(List.of("--config", "sandbox_mode=read-only", "--config", "mcp_servers.synesis.default_tools_approval_mode=approve"));
        if (options.model() != null) {
            arguments.addAll(List.of("--model", options.model()));
        }
        if (options.effort() != null) {
            arguments.addAll(List.of("--config", "model_reasoning_effort=" + options.effort()));
        }
        if (options.connectionInstanceId() != null) {
            // Codex gives an MCP server only the environment its configuration names, so the
            // identity is added to the Synesis server's entry for this one process. The value is
            // a plain token, which Codex takes literally.
            arguments.addAll(List.of("--config", "mcp_servers.synesis.env." + CONNECTION_INSTANCE_VARIABLE + "=" + options.connectionInstanceId()));
            if (options.hookLauncher() != null) {
                // Its Stop hook holds the agent told WAIT until something arrives for its lane, as
                // Claude Code's does (ADR-0099); trusted for this run only, and only this hook.
                arguments.addAll(CodexStopHook.arguments(options.hookLauncher(), System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")));
            }
        }
        return arguments;
    }

    /**
     * Builds a managed hook entry.
     *
     * @param hookMatcher what the hook sees
     * @param hookId      its identifier, or {@code null} for none
     * @param launcher    generated Synesis launcher
     * @param profile     local profile
     * @return the hook entry
     */
    private Map<String, Object> managedHook(String hookMatcher, String hookId, Path launcher, Path profile) {
        Map<String, Object> hook = new LinkedHashMap<>();
        if (hookId != null) {
            hook.put("id", hookId);
        }
        hook.put("matcher", hookMatcher);
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("type", "command");
        command.put("command", hookCommand(launcher, profile));
        command.put("commandWindows", windowsHookCommand(launcher));
        hook.put("hooks", List.of(command));
        return hook;
    }
}
