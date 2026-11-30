package org.synesis.workspace.provider.claude;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.synesis.coordination.domain.ownership.OwnershipRegistry;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.project.ActionGuardrail;
import org.synesis.workspace.project.ProjectPathResolver;

/**
 * Pre-action hook adapter translating official Claude Code PreToolUse hook events into Synesis action-time constraint
 * checks via {@link ActionGuardrail}.
 *
 * <p>Enforces supported structured file-edit operations without modifying target files. Preserves Claude Code's
 * normal permission flow and exits with code 0. The event is parsed as JSON, never searched as text, so a value the
 * model wrote (an edit's content, a path holding a quote) cannot stand in for the field the decision is about. An
 * event that is not a JSON object is denied.
 *
 * @since 1.0
 */
public final class ClaudeCodeHookAdapter {

    // region Constants

    /**
     * The response that leaves Claude Code's own permission flow in charge.
     */
    private static final String EMPTY_JSON = "{}";

    /**
     * Lower-case names of the tools whose target paths this adapter judges.
     */
    private static final Set<String> FILE_EDIT_TOOLS = Set.of("edit", "write", "str_replace_editor", "write_file", "file_edit", "file_write", "notebookedit");

    /**
     * The tool-input fields that may name a target path, in the order they are reported.
     */
    private static final List<String> PATH_FIELDS = List.of("file_path", "path", "target_file", "filePath", "targetFile");

    /**
     * The deny decision; the reason is a JSON string literal.
     */
    private static final String DENY_TEMPLATE = """
            {
              "hookSpecificOutput": {
                "hookEventName": "PreToolUse",
                "permissionDecision": "deny",
                "permissionDecisionReason": %s
              }
            }""";

    /**
     * The warning decision; the context is a JSON string literal.
     */
    private static final String WARNING_TEMPLATE = """
            {
              "hookSpecificOutput": {
                "hookEventName": "PreToolUse",
                "additionalContext": %s
              }
            }""";

    // endregion

    // region Fields

    /**
     * The workspace profile whose constraints apply, and the project root when the event names no {@code cwd}.
     */
    private final Path profile;

    /**
     * Semantic ownership to enforce, or {@code null} for policy-only behavior.
     */
    private final OwnershipRegistry ownership;

    /**
     * The authenticated requester node, used with {@link #ownership}.
     */
    private final String requesterNodeId;

    // endregion

    // region Constructors

    /**
     * Constructs a Claude Code hook adapter bound to a specific workspace profile.
     *
     * @param profile path to workspace profile directory
     */
    public ClaudeCodeHookAdapter(Path profile) {
        this(profile, null, null);
    }

    /**
     * Constructs an adapter with optional semantic ownership enforcement.
     *
     * @param profile         workspace profile directory
     * @param ownership       ownership view, or null to use policy-only behavior
     * @param requesterNodeId authenticated requester node, required with ownership
     */
    public ClaudeCodeHookAdapter(Path profile, OwnershipRegistry ownership, String requesterNodeId) {
        this.profile = Objects.requireNonNull(profile, "profile").toAbsolutePath().normalize();
        this.ownership = ownership;
        this.requesterNodeId = requesterNodeId;
    }

    // endregion

    // region Public methods

    /**
     * Reads JSON event payload from an input stream and executes the constraint check.
     *
     * @param inputStream stream providing hook event JSON
     * @return adapter execution result
     */
    public Result processStream(InputStream inputStream) {
        try {
            return processJson(new String(inputStream.readAllBytes(), StandardCharsets.UTF_8).trim());
        } catch (Exception e) {
            return new Result(Outcome.INVALID_INPUT, denyJson("Invalid input: " + e.getMessage()), e.getMessage());
        }
    }

    /**
     * Processes pre-tool event JSON string.
     *
     * @param json payload string
     * @return adapter result
     */
    public Result processJson(String json) {
        if (json == null || json.isEmpty()) {
            return new Result(Outcome.INVALID_INPUT, denyJson("Empty input event"), "Empty input event");
        }

        var event = parseObject(json);
        if (event == null) {
            return new Result(Outcome.INVALID_INPUT, denyJson("Hook input is not a JSON object"), "Hook input is not a JSON object");
        }

        var toolName = text(event.get("tool_name"));
        if (toolName == null || toolName.isEmpty()) {
            toolName = text(event.get("name"));
        }

        if (toolName == null || !FILE_EDIT_TOOLS.contains(toolName.toLowerCase(Locale.ROOT))) {
            var diagnostic = "SYNESIS_HOOK_RESULT=UNSUPPORTED\nTOOL_NAME=" + (toolName == null ? "UNKNOWN" : toolName)
                    + "\nREASON=The current adapter does not safely determine affected paths for this tool.";
            return new Result(Outcome.UNSUPPORTED, EMPTY_JSON, diagnostic);
        }

        var projectRoot = projectRoot(text(event.get("cwd")));
        var rawPaths = targetPaths(event.get("tool_input") instanceof Map<?, ?> input ? input : event);
        if (rawPaths.isEmpty()) {
            return new Result(Outcome.INVALID_INPUT, denyJson("No target file path found in tool input"), "No target file path");
        }

        var relativePaths = new ArrayList<String>();
        for (var raw : rawPaths) {
            try {
                // A blank path resolves to nothing and is skipped
                var relative = resolveRelativePath(projectRoot, raw);
                if (relative != null) {
                    relativePaths.add(relative);
                }
            } catch (IllegalArgumentException e) {
                return new Result(Outcome.INVALID_INPUT, denyJson("Path outside project root or invalid: " + raw), e.getMessage());
            }
        }

        if (relativePaths.isEmpty()) {
            return new Result(Outcome.INVALID_INPUT, denyJson("No valid repository-relative target path could be resolved"), "No relative target path");
        }

        return result(decide(projectRoot, toolName, relativePaths));
    }

    // endregion

    // region Package methods

    /**
     * Resolves a raw target path (absolute or relative) against the project root.
     *
     * @param projectRoot project root directory
     * @param rawPath     raw file path string from tool input
     * @return normalized repository-relative path string
     * @throws IllegalArgumentException if path lies outside project root
     */
    static String resolveRelativePath(Path projectRoot, String rawPath) {
        return ProjectPathResolver.resolve(projectRoot, rawPath);
    }

    // endregion

    // region Input

    /**
     * Parses the event.
     *
     * @param json the event text
     * @return the event object, or {@code null} when the text is not a JSON object
     */
    private static Map<?, ?> parseObject(String json) {
        try {
            return ProviderJson.parse(json) instanceof Map<?, ?> map ? map : null;
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    /**
     * Reads a JSON string.
     *
     * @param value a parsed JSON value
     * @return the string, or {@code null} when the value is not one
     */
    private static String text(Object value) {
        return value instanceof String string ? string : null;
    }

    /**
     * Chooses the root target paths resolve against: the event's {@code cwd}, or the profile when it names none or an
     * unusable one.
     *
     * @param cwd the event's working directory, or {@code null}
     * @return the project root
     */
    private Path projectRoot(String cwd) {
        if (cwd == null || cwd.isBlank()) {
            return profile;
        }

        try {
            return Path.of(cwd).toAbsolutePath().normalize();
        } catch (RuntimeException unusable) {
            return profile;
        }
    }

    /**
     * Collects every non-empty path the tool input names.
     *
     * @param input the tool input
     * @return the raw paths, in {@link #PATH_FIELDS} order
     */
    private static List<String> targetPaths(Map<?, ?> input) {
        return PATH_FIELDS.stream().map(field -> text(input.get(field))).filter(path -> path != null && !path.isEmpty()).toList();
    }

    // endregion

    // region Decision

    /**
     * Runs every target path through the guardrail and keeps the strongest answer: a request for the owner ends the
     * search, a block outranks a warning, and a warning outranks an invalid path.
     *
     * @param projectRoot   the root the paths are relative to
     * @param toolName      the tool being called
     * @param relativePaths the target paths
     * @return the deciding response
     */
    private ActionGuardrail.Response decide(Path projectRoot, String toolName, List<String> relativePaths) {
        var finalResponse = new ActionGuardrail.Response(ActionGuardrail.Outcome.ALLOWED, null, null, "Allowed");
        for (var relativePath : relativePaths) {
            var request = new ActionGuardrail.Request(projectRoot, relativePath, toolName, null);
            var response = ownership == null ? ActionGuardrail.evaluate(profile, request) : ActionGuardrail.evaluate(profile, request, ownership, requesterNodeId);
            switch (response.outcome()) {
                case BLOCKED -> finalResponse = response;
                case REQUEST_OWNER -> {
                    return response;
                }
                case WARNING -> finalResponse = finalResponse.outcome() == ActionGuardrail.Outcome.BLOCKED ? finalResponse : response;
                case INVALID_INPUT -> finalResponse = finalResponse.outcome() == ActionGuardrail.Outcome.ALLOWED ? response : finalResponse;
                default -> {
                    // An allowed or unsupported path does not change the decision
                }
            }
        }

        return finalResponse;
    }

    /**
     * Translates the deciding guardrail response into the hook result.
     *
     * @param response the deciding response
     * @return the result
     */
    private static Result result(ActionGuardrail.Response response) {
        return switch (response.outcome()) {
            case BLOCKED -> new Result(Outcome.BLOCKED, denyJson(response.message()), response.message());
            case REQUEST_OWNER -> new Result(Outcome.REQUEST_OWNER, denyJson(response.message()), response.message());
            case WARNING -> {
                var constraint = response.warningConstraint();
                var title = constraint == null ? "Warning" : constraint.title();
                var rationale = constraint == null ? response.message() : constraint.rationale();
                var diagnostic = "SYNESIS_HOOK_RESULT=WARNING\nCONSTRAINT_TITLE=" + title + "\nREASON=" + response.message();
                var context = "Synesis Warning: Active constraint '" + title + "' applies to this scope. Rationale: " + rationale;
                yield new Result(Outcome.WARNING, WARNING_TEMPLATE.formatted(ProviderJson.write(context)), diagnostic);
            }
            case INVALID_INPUT -> new Result(Outcome.INVALID_INPUT, denyJson(response.message()), response.message());
            case UNSUPPORTED -> new Result(Outcome.UNSUPPORTED, EMPTY_JSON, response.message());
            case ALLOWED -> new Result(Outcome.ALLOWED, EMPTY_JSON, "Allowed");
        };
    }

    /**
     * Builds the deny decision.
     *
     * @param reason the reason shown to the agent
     * @return the decision JSON
     */
    private static String denyJson(String reason) {
        return DENY_TEMPLATE.formatted(ProviderJson.write(String.valueOf(reason)));
    }

    // endregion

    // region Types

    /**
     * Outcome classification of the adapter check.
     */
    public enum Outcome {

        /**
         * Operation is permitted.
         */
        ALLOWED,

        /**
         * Operation triggers a non-blocking warning.
         */
        WARNING,

        /**
         * Operation is blocked by an active constraint.
         */
        BLOCKED,

        /**
         * Operation must stop and request the semantic owner.
         */
        REQUEST_OWNER,

        /**
         * Operation is an unsupported tool/action.
         */
        UNSUPPORTED,

        /**
         * Event JSON or path format is invalid.
         */
        INVALID_INPUT
    }

    /**
     * Result container for adapter processing.
     *
     * @param outcome      check outcome
     * @param responseJson official Claude Code hook JSON response
     * @param humanReason  human readable explanation or hint
     */
    public record Result(Outcome outcome, String responseJson, String humanReason) {

    }

    // endregion
}
