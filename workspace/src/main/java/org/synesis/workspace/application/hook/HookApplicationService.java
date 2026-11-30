package org.synesis.workspace.application.hook;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.agent.run.LaneWake;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.infrastructure.diagnostics.LocalDiagnostics;
import org.synesis.workspace.infrastructure.json.JsonFields;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.project.SleepCommands;
import org.synesis.workspace.provider.ProviderIntegration;
import org.synesis.workspace.provider.claude.ClaudeCodeHookAdapter;
import org.synesis.workspace.provider.codex.CodexHookAdapter;

/**
 * Adapts provider hook streams to structured provider results.
 */
public final class HookApplicationService {

    // region Constants

    /**
     * The largest hook input read: 128 KiB; a larger one is refused rather than cut.
     */
    private static final int MAX_INPUT_BYTES = 128 * 1024;

    // endregion

    // region Fields

    /**
     * Finds and verifies the session binding a hook event belongs to.
     */
    private final ProviderSessionBindingService bindings;

    // endregion

    // region Constructors

    /**
     * Creates the service.
     */
    public HookApplicationService() {
        bindings = new ProviderSessionBindingService();
    }

    // endregion

    // region Public methods

    /**
     * Processes one Claude Code hook event.
     *
     * @param profile local profile directory
     * @param input   provider event stream
     * @return structured hook result
     */
    public HookExecutionResult claudeCode(Path profile, InputStream input) {
        String json;
        try {
            // Unbounded as before: a Write event carries the whole file.
            json = input == null ? "" : new String(input.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException unreadable) {
            json = "";
        }
        return claudeCode(profile, json, System.getenv(ProviderIntegration.CONNECTION_INSTANCE_VARIABLE), LaneWake.HOLD);
    }

    /**
     * Whether a Claude Code event the hook could not process at all must still stop the tool call: every event but Stop
     * (a failed Stop lets the agent stop, see {@link #stop}), and an event that cannot be read.
     *
     * @param json the event as received
     * @return {@code true} to block
     */
    public static boolean blocksWhenUndecided(String json) {
        Map<String, Object> event = parsed(json);
        return event == null || !"Stop".equals(event.get("hook_event_name"));
    }

    /**
     * Processes one Codex hook event using payload cwd project discovery: a PreToolUse or SessionStart event of the
     * project's hooks, or the Stop event of the hook the run controller gives its agents (ADR-0099).
     *
     * @param input provider event stream
     * @return structured hook result
     */
    public HookExecutionResult codex(InputStream input) {
        String json;
        try {
            json = read(input);
        } catch (Exception unreadable) {
            json = "";
        }
        return codex(json, System.getenv(ProviderIntegration.CONNECTION_INSTANCE_VARIABLE), LaneWake.HOLD);
    }

    // endregion

    // region Package methods

    /**
     * Builds the provider's {@code PreToolUse} deny answer. The reason is written as a JSON string because it can carry
     * text the agent chose, such as a patch's target path: concatenated raw, a quote in it ended the reason and let the
     * rest of the text add keys of its own, a second {@code permissionDecision} among them.
     *
     * @param reason why the call is denied
     * @return the deny answer as JSON
     */
    static String denyResponse(String reason) {
        return "{\"hookSpecificOutput\":{\"hookEventName\":\"PreToolUse\",\"permissionDecision\":\"deny\",\"permissionDecisionReason\":" + ProviderJson.write(reason) + "}}";
    }

    /**
     * Processes one Claude Code hook event for the agent behind a connection (ADR-0099). Only an agent the run
     * controller started has a connection identity; such an agent is held on its Stop event while it waits, and is
     * refused a shell command that only sleeps, since it waits by ending its turn and is woken. Anything else is the
     * PreToolUse constraint check it always was.
     *
     * @param profile              local profile directory
     * @param json                 the event
     * @param connectionInstanceId the connection identity the run controller gave the agent's process, or {@code null}
     * @param hold                 longest hold of a Stop event
     * @return structured hook result
     */
    HookExecutionResult claudeCode(Path profile, String json, String connectionInstanceId, Duration hold) {
        Map<String, Object> event = parsed(json);
        boolean runAgent = connectionInstanceId != null && !connectionInstanceId.isBlank();
        if (event != null && "Stop".equals(event.get("hook_event_name"))) {
            return stop("claude", event, runAgent ? connectionInstanceId : null, hold);
        }
        if (runAgent && event != null && object(event.get("tool_input")) instanceof Map<String, Object> toolInput && toolInput.get("command") instanceof String command
                && SleepCommands.onlySleeps(command)) {
            String reason = "Do not wait by sleeping. When Synesis says WAIT, end your turn: Synesis wakes you when something arrives for your lane.";
            LocalDiagnostics.hook(null, "claude", "PreToolUse", "BLOCKED", "sleep refused");
            return new HookExecutionResult("BLOCKED", denyResponse(reason), reason);
        }
        if (event != null && event.get("tool_name") instanceof String tool) {
            Optional<String> unreadable;
            try {
                unreadable = SynesisStateReadGuard.denial(tool, object(event.get("tool_input")), event.get("cwd") instanceof String cwd ? cwd : null);
            } catch (RuntimeException undecided) {
                // Fail closed: a call the guard cannot judge is refused.
                unreadable = Optional.of(SynesisStateReadGuard.UNDECIDED_REASON);
            }
            if (unreadable.isPresent()) {
                LocalDiagnostics.hook(null, "claude", "PreToolUse", "BLOCKED", tool + " of Synesis state refused");
                return new HookExecutionResult("BLOCKED", denyResponse(unreadable.get()), unreadable.get());
            }
        }
        ClaudeCodeHookAdapter.Result result = new ClaudeCodeHookAdapter(profile).processJson(json);
        // The adapter resolves the project from the event it reads; without one the record goes
        // to the diagnostics that belong to no project.
        LocalDiagnostics.hook(null, "claude", "PreToolUse", result.outcome().name(), result.humanReason());
        return new HookExecutionResult(result.outcome().name(), result.responseJson(), result.humanReason());
    }

    /**
     * Processes one Codex hook event for the agent behind a connection.
     *
     * @param json                 the event
     * @param connectionInstanceId the connection identity the run controller gave the agent's process, or {@code null}
     * @param hold                 longest hold of a Stop event
     * @return structured hook result
     */
    HookExecutionResult codex(String json, String connectionInstanceId, Duration hold) {
        Map<String, Object> stopEvent = parsed(json);
        if (stopEvent != null && "Stop".equals(stopEvent.get("hook_event_name"))) {
            return stop("codex", stopEvent, connectionInstanceId == null || connectionInstanceId.isBlank() ? null : connectionInstanceId, hold);
        }
        Path projectRoot = null;
        String eventName = null;
        try {
            Map<String, Object> event = object(ProviderJson.parse(json));
            eventName = text(event, "hook_event_name");
            Path eventCwd = Path.of(text(event, "cwd"));
            ProjectLocation location = new ProjectApplicationService().require(controlRoot(eventCwd));
            projectRoot = location.root();
            HookExecutionResult result = "SessionStart".equals(eventName) ? sessionStart(location, json) : toolEvent(location, event, eventCwd, json);
            // In a real run a native write reached the project checkout with this hook installed,
            // and nothing could say whether the hook had run.
            LocalDiagnostics.hook(projectRoot, "codex", eventName, result.outcome(), result.humanReason());
            return result;
        } catch (Exception failure) {
            LocalDiagnostics.hook(projectRoot, "codex", eventName, "DENIED", "failure " + LocalDiagnostics.failurePoint(projectRoot, "hook", "codex", "could not establish a trusted project session", failure));
            return denied("Synesis could not establish a trusted project session.");
        }
    }

    // endregion

    // region Helpers

    /**
     * Adds the session's identities to a result's diagnostic, so a person reading it can tell whose call it was.
     *
     * @param result  the result
     * @param binding the session binding
     * @return the result with the identities
     */
    private static HookExecutionResult withBinding(HookExecutionResult result, ProviderSessionBindingService.BindingResult binding) {
        String hint = "SESSION_ID=" + binding.binding().sessionId() + " SUPERVISOR_ID=" + binding.binding().supervisorId() + " WORKER_ID=" + binding.binding().workerId();
        return new HookExecutionResult(result.outcome(), result.responseJson(), result.humanReason() == null ? hint : result.humanReason() + " " + hint);
    }

    /**
     * Builds the result of a call the hook denies.
     *
     * @param reason why the call is denied
     * @return the denied result
     */
    private static HookExecutionResult denied(String reason) {
        return new HookExecutionResult("INVALID_INPUT", denyResponse(reason), reason);
    }

    /**
     * Reads a hook's whole input, refusing one over {@link #MAX_INPUT_BYTES}.
     *
     * @param input the input, or {@code null}
     * @return the input as UTF-8 text
     * @throws IOException when it is missing, too large or unreadable
     */
    private static String read(InputStream input) throws IOException {
        if (input == null) {
            throw new IOException("missing input");
        }
        byte[] bytes = input.readNBytes(MAX_INPUT_BYTES + 1);
        if (bytes.length > MAX_INPUT_BYTES) {
            throw new IOException("input exceeds bound");
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /**
     * Returns a JSON value as a string-keyed object, or {@code null} when it is not an object.
     *
     * @param value the parsed value
     * @return the object, or {@code null}
     */
    private static Map<String, Object> object(Object value) {
        return value instanceof Map<?, ?> map ? ProviderJson.stringKeyedObject(map) : null;
    }

    /**
     * Returns a required text field of an object.
     *
     * @param value the object
     * @param key   the field
     * @return its text
     * @throws IllegalArgumentException when the field is missing or not text
     */
    private static String text(Map<?, ?> value, String key) {
        return JsonFields.requiredText(value, key, IllegalArgumentException::new);
    }

    /**
     * Returns the provider's session evidence an event carries: its session or conversation ID.
     *
     * @param json the event
     * @return the evidence, or {@code null} when the event carries none
     */
    private static String evidence(String json) {
        Map<String, Object> value = object(ProviderJson.parse(json));
        for (String key : new String[]{"session_id", "sessionId", "conversation_id", "conversationId"}) {
            Object candidate = value == null ? null : value.get(key);
            if (candidate instanceof String text && !text.isBlank()) {
                return text;
            }
        }
        return null;
    }

    /**
     * Returns the control checkout of a working directory: the one the nearest lane marker names, once its project ID
     * matches, or else the project that holds the directory.
     *
     * @param cwd the working directory
     * @return the control checkout
     * @throws Exception when no project holds the directory
     */
    private static Path controlRoot(Path cwd) throws Exception {
        Path current = Objects.requireNonNull(cwd, "cwd").toAbsolutePath().normalize();
        while (current != null) {
            Path marker = current.resolve(".synesis/local/workspace-binding.json");
            if (Files.isRegularFile(marker)) {
                Map<String, Object> value = object(ProviderJson.parse(Files.readString(marker)));
                Path control = Path.of(text(value, "controlCheckoutPath"));
                var controlLocation = new ProjectApplicationService().require(control);
                if (!controlLocation.projectId().toString().equals(text(value, "projectId"))) {
                    throw new IllegalArgumentException("workspace marker project mismatch");
                }
                return controlLocation.root();
            }
            Path parent = current.getParent();
            current = parent == null || parent.equals(current) ? null : parent;
        }
        return new ProjectApplicationService().locate(cwd).root();
    }

    /**
     * Parses an event, or returns {@code null} when it is not a JSON object.
     *
     * @param json the event text
     * @return the event, or {@code null}
     */
    private static Map<String, Object> parsed(String json) {
        try {
            return object(ProviderJson.parse(json));
        } catch (RuntimeException notJson) {
            return null;
        }
    }

    /**
     * Answers a Stop event: holds the agent while it was told WAIT and nothing has arrived for its lane, then tells it
     * so. Any failure lets it stop: the run controller resumes a stopped agent on the next progress, while a stop
     * refused for nothing would keep it running. Claude Code and Codex send the same event and read the same answer.
     */
    private static HookExecutionResult stop(String provider, Map<String, Object> event, String connectionInstanceId, Duration hold) {
        Path projectRoot = null;
        String reason = null;
        try {
            if (connectionInstanceId != null && event.get("cwd") instanceof String cwd) {
                ProjectLocation location = new ProjectApplicationService().locate(Path.of(cwd));
                projectRoot = location.root();
                reason = LaneWake.awaitAddressed(location, connectionInstanceId, hold).orElse(null);
            }
        } catch (Exception unavailable) {
            reason = null;
        }
        HookExecutionResult result = reason == null ? new HookExecutionResult("STOP_ALLOWED", "{}", null)
                : new HookExecutionResult("WOKEN", ProviderJson.write(Map.of("decision", "block", "reason", reason)), reason);
        LocalDiagnostics.hook(projectRoot, provider, "Stop", result.outcome(), result.humanReason());
        return result;
    }

    /**
     * Answers a Codex session-start event: the session is bound to its worktree and the worktree's trust verified.
     *
     * @param location the project
     * @param json     the event
     * @return the result
     * @throws Exception when the session cannot be bound
     */
    private HookExecutionResult sessionStart(ProjectLocation location, String json) throws Exception {
        ProviderSessionBindingService.BindingResult session = bindings.ensure(location, "codex", evidence(json));
        if (session.binding().worktreePath() == null || session.binding().worktreePath().isBlank()) {
            return denied("WORKSPACE_UNASSIGNED");
        }
        ProviderSessionBindingService.WorkspaceVerificationResult trust = bindings.verifyWorkspaceTrust(location, "codex", session.binding().sessionId(), Path.of(session.binding().worktreePath()));
        if (!trust.verified()) {
            return denied(trust.code());
        }
        String response = "{\"systemMessage\":\"Synesis bound this Codex session to its assigned worktree. Native mutations will be routed through Synesis.\"}";
        return withBinding(new HookExecutionResult("SESSION_BOUND", response, "Synesis session bound"), new ProviderSessionBindingService.BindingResult(trust.binding(), false));
    }

    /**
     * Answers a Codex tool event: a call made in the control checkout is routed through the mutation broker, and a call
     * made in the verified assigned worktree goes to the provider's adapter.
     *
     * @param location the project
     * @param event    the parsed event
     * @param eventCwd the event's working directory
     * @param json     the event text
     * @return the result
     * @throws Exception when the session cannot be bound
     */
    private HookExecutionResult toolEvent(ProjectLocation location, Map<String, Object> event, Path eventCwd, String json) throws Exception {
        ProviderSessionBindingService.BindingResult binding = bindings.findByWorktree(location, "codex", eventCwd).map(existing -> new ProviderSessionBindingService.BindingResult(existing, false)).orElseGet(() -> {
            try {
                return bindings.ensure(location, "codex", evidence(json));
            } catch (ProviderSessionBindingService.BindingException failure) {
                throw new IllegalStateException(failure);
            }
        });
        ProviderSessionBindingService.WorkspaceCheck workspace = bindings.verifyWorkspace(location, binding.binding(), eventCwd);
        boolean inControlCheckout = eventCwd.toAbsolutePath().normalize().equals(location.root());
        if (!workspace.verified() && !inControlCheckout) {
            return denied(workspace.code());
        }
        if (inControlCheckout) {
            return routeNativeMutation(location, binding, event);
        }
        CodexHookAdapter.Result result = new CodexHookAdapter().processJson(json, location);
        return withBinding(new HookExecutionResult(result.outcome().name(), result.responseJson(), result.humanReason()), binding);
    }

    /**
     * Routes a native patch through the mutation broker, and denies the provider's own write, which the broker has made or
     * refused.
     *
     * @param location the project
     * @param binding  the session binding
     * @param event    the parsed event
     * @return the denied result naming what the broker did
     */
    private static HookExecutionResult routeNativeMutation(ProjectLocation location, ProviderSessionBindingService.BindingResult binding, Map<String, Object> event) {
        if (binding.binding().worktreePath() == null || binding.binding().worktreePath().isBlank()) {
            return denied("GIT_HEAD_UNAVAILABLE");
        }
        Map<String, Object> toolInput = object(event.get("tool_input"));
        String command = text(toolInput, "command");
        CodexNativePatchRouter.RouteResult routed = new CodexNativePatchRouter().route(location, binding.binding(), command);
        return denied(routed.message());
    }

    // endregion

    // region Types

    /**
     * Structured provider-hook execution result.
     *
     * @param outcome      adapter outcome
     * @param responseJson provider response JSON
     * @param humanReason  optional diagnostic
     */
    public record HookExecutionResult(String outcome, String responseJson, String humanReason) {

        /**
         * Validates the result.
         */
        public HookExecutionResult {
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(responseJson, "response JSON");
        }
    }

    // endregion
}
