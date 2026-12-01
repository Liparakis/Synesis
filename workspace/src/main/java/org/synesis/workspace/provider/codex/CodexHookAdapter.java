package org.synesis.workspace.provider.codex;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;

import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.infrastructure.filesystem.ProjectMetadataStorage;
import org.synesis.workspace.project.ActionGuardrail;
import org.synesis.workspace.project.ProjectPathResolver;

/**
 * Translates Codex {@code PreToolUse} apply-patch events into guardrail decisions.
 *
 * <p>The adapter fails closed: input it cannot read, a patch it cannot parse and a path outside the project all
 * produce a deny. The decision JSON is written by {@link ProviderJson}, which escapes every character JSON requires,
 * so no reason text can break the document Codex reads the decision from.
 */
public final class CodexHookAdapter {

    // region Constants

    /**
     * Longest reason text sent back to Codex.
     */
    private static final int MAX_REASON_LENGTH = 1_500;

    /**
     * What a reason cut at {@link #MAX_REASON_LENGTH} ends with.
     */
    private static final String ELLIPSIS = "...";

    /**
     * The reason used when no better one is known.
     */
    private static final String INVALID_INPUT = "Invalid Codex hook input";

    /**
     * The only Codex tool this adapter judges.
     */
    private static final String APPLY_PATCH = "apply_patch";

    /**
     * The hook event every decision answers.
     */
    private static final String PRE_TOOL_USE = "PreToolUse";

    // endregion

    // region Constructors

    /**
     * Creates the project-discovering Codex adapter.
     */
    public CodexHookAdapter() {
    }

    // endregion

    // region Public methods

    /**
     * Processes one Codex hook event without modifying any file.
     *
     * @param json event JSON
     * @return hook result
     */
    public Result processJson(String json) {
        return processJson(json, null);
    }

    /**
     * Processes an event using the assigned workspace for path resolution and an authenticated control project for
     * policy state.
     *
     * @param json           event JSON
     * @param policyLocation control project whose policy is authoritative, or {@code null} to use the project found
     *                       from the event's {@code cwd}
     * @return hook result
     */
    public Result processJson(String json, ProjectLocation policyLocation) {
        if (json == null || json.isBlank()) {
            return invalid("Empty hook input");
        }

        try {
            var event = object(ProviderJson.parse(json));
            var toolName = string(event.get("tool_name"));
            if (toolName == null || toolName.isBlank()) {
                return invalid("Missing tool_name");
            }

            if (!APPLY_PATCH.equals(toolName)) {
                return new Result(Outcome.UNSUPPORTED, "", "Unsupported Codex tool: " + bounded(toolName));
            }

            var cwd = string(event.get("cwd"));
            var toolInput = object(event.get("tool_input"));
            var command = toolInput == null ? null : string(toolInput.get("command"));
            if (cwd == null || cwd.isBlank() || command == null || command.isBlank()) {
                return invalid("Codex apply_patch event is missing cwd or tool_input.command");
            }

            var location = locate(Path.of(cwd), policyLocation);
            if (location == null) {
                return invalid("Codex cwd is not an initialized Synesis project");
            }

            var parsed = new CodexApplyPatchParser().parse(command);
            if (!parsed.valid()) {
                return invalid(parsed.errorMessage());
            }

            return judge(location, policyLocation == null ? location : policyLocation, parsed);
        } catch (RuntimeException failure) {
            return invalid(INVALID_INPUT);
        }
    }

    // endregion

    // region Decision

    /**
     * Finds the project a patch applies to.
     *
     * @param cwd            the directory Codex runs in
     * @param policyLocation the authenticated control project, or {@code null}
     * @return the project, an assigned worktree under the control project's policy, or {@code null} when neither
     */
    private static ProjectLocation locate(Path cwd, ProjectLocation policyLocation) {
        try {
            return new ProjectApplicationService().locate(cwd);
        } catch (Exception failure) {
            if (policyLocation == null) {
                return null;
            }

            // An assigned worktree has no metadata of its own, so it is judged under the control project's
            var assignedRoot = cwd.toAbsolutePath().normalize();
            var metadataRoot = assignedRoot.resolve(ProjectMetadataStorage.DIRECTORY_NAME);
            return new ProjectLocation(assignedRoot,
                    metadataRoot,
                    metadataRoot.resolve(ProjectMetadataStorage.PROJECT_METADATA_FILE),
                    policyLocation.profile(),
                    policyLocation.projectId(),
                    policyLocation.createdAt());
        }
    }

    /**
     * Runs every path a patch touches through the guardrail. The first block or invalid path decides; otherwise the
     * first warning is passed on.
     *
     * @param location where the paths resolve
     * @param policy   whose profile the guardrail applies
     * @param parsed   the parsed patch
     * @return the decision
     */
    private static Result judge(ProjectLocation location, ProjectLocation policy, CodexApplyPatchParser.ParseResult parsed) {
        var rawPaths = new LinkedHashSet<String>();
        for (var change : parsed.changes()) {
            rawPaths.add(change.sourcePath());
            if (change.destinationPath() != null) {
                rawPaths.add(change.destinationPath());
            }
        }

        var relativePaths = new ArrayList<String>();
        for (var rawPath : rawPaths) {
            try {
                relativePaths.add(ProjectPathResolver.resolve(location.root(), rawPath));
            } catch (IllegalArgumentException failure) {
                return invalid("Patch path is outside the project root");
            }
        }

        ActionGuardrail.Response warning = null;
        var requests = relativePaths.stream().map(relativePath -> new ActionGuardrail.Request(location.root(), relativePath, APPLY_PATCH, null)).toList();
        for (var response : ActionGuardrail.evaluate(policy.profile(), requests, null, null)) {
            switch (response.outcome()) {
                case BLOCKED -> {
                    return new Result(Outcome.BLOCKED, deny(response.message()), bounded(response.message()));
                }
                case INVALID_INPUT -> {
                    return invalid(response.message());
                }
                case WARNING -> warning = warning == null ? response : warning;
                default -> {
                    // An allowed path adds nothing to the decision
                }
            }
        }

        if (warning == null) {
            return new Result(Outcome.ALLOWED, "", null);
        }

        var message = bounded(warning.message());
        return new Result(Outcome.WARNING, hookOutput("additionalContext", message), message);
    }

    /**
     * Builds the fail-closed result for unreadable input.
     *
     * @param reason why, or {@code null} for the generic reason
     * @return the deny result
     */
    private static Result invalid(String reason) {
        var message = bounded(reason == null ? INVALID_INPUT : reason);
        return new Result(Outcome.INVALID_INPUT, deny(message), message);
    }

    /**
     * Builds the decision JSON that denies the tool call.
     *
     * @param reason the reason shown to the agent
     * @return the decision JSON
     */
    private static String deny(String reason) {
        var output = new LinkedHashMap<String, Object>();
        output.put("hookEventName", PRE_TOOL_USE);
        output.put("permissionDecision", "deny");
        output.put("permissionDecisionReason", reason);
        return ProviderJson.write(Map.of("hookSpecificOutput", output));
    }

    /**
     * Builds decision JSON that carries one field besides the event name.
     *
     * @param field the field
     * @param value its value
     * @return the decision JSON
     */
    private static String hookOutput(String field, String value) {
        var output = new LinkedHashMap<String, Object>();
        output.put("hookEventName", PRE_TOOL_USE);
        output.put(field, value);
        return ProviderJson.write(Map.of("hookSpecificOutput", output));
    }

    // endregion

    // region Input

    /**
     * Reads a JSON object.
     *
     * @param value a parsed JSON value
     * @return the object, or {@code null} when the value is not one
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }

    /**
     * Reads a JSON string.
     *
     * @param value a parsed JSON value
     * @return the string, or {@code null} when the value is not one
     */
    private static String string(Object value) {
        return value instanceof String string ? string : null;
    }

    /**
     * Puts a reason on one line and cuts it to {@link #MAX_REASON_LENGTH}.
     *
     * @param value the reason, or {@code null}
     * @return the bounded reason
     */
    private static String bounded(String value) {
        if (value == null) {
            return INVALID_INPUT;
        }

        var clean = value.replace('\r', ' ').replace('\n', ' ').trim();
        return clean.length() <= MAX_REASON_LENGTH ? clean : clean.substring(0, MAX_REASON_LENGTH - ELLIPSIS.length()) + ELLIPSIS;
    }

    // endregion

    // region Types

    /**
     * Outcome classification of one Codex hook event.
     */
    public enum Outcome {

        /**
         * The patch is allowed and no decision JSON is emitted.
         */
        ALLOWED,

        /**
         * The patch is allowed with additional warning context.
         */
        WARNING,

        /**
         * The patch is denied because a path is protected.
         */
        BLOCKED,

        /**
         * The tool is outside this adapter's supported contract.
         */
        UNSUPPORTED,

        /**
         * The event or patch is invalid and is denied fail-closed.
         */
        INVALID_INPUT
    }

    /**
     * Result of processing one Codex hook event.
     *
     * @param outcome      adapter outcome
     * @param responseJson provider response JSON, possibly empty
     * @param humanReason  bounded diagnostic reason, or {@code null}
     */
    public record Result(Outcome outcome, String responseJson, String humanReason) {

        /**
         * Validates the result shape.
         *
         * @throws NullPointerException when the outcome or response JSON is missing
         */
        public Result {
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(responseJson, "response JSON");
        }
    }

    // endregion
}
