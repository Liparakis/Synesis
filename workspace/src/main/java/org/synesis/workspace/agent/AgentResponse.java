package org.synesis.workspace.agent;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.synesis.workspace.doctor.DoctorFindingCode;
import org.synesis.workspace.infrastructure.json.ProviderJson;

/**
 * Shared provider-neutral agent response contract envelope.
 *
 * <p>All normal agent-facing outcomes serialize into this bounded envelope. Unused
 * fields (reason, nextAction, result) are omitted rather than serializing unnecessary nulls. The
 * assigned worktree is returned as Synesis coordination context; provider hooks route native
 * mutations there without requiring the agent to change directory.
 *
 * @param status     public operational status
 * @param reason     optional public reason code
 * @param nextAction optional public next action
 * @param result     optional bounded result payload
 * @since 1.0
 */
public record AgentResponse(AgentStatus status, AgentReason reason, AgentNextAction nextAction, Object result) {

    // region Constants

    /**
     * Maximum allowed size for a serialized normal agent response (1 MiB). This accommodates two
     * bounded 64 KiB raw output streams plus JSON escaping and structured evidence metadata.
     */
    public static final int MAX_RESPONSE_BYTES = 1_048_576;

    /**
     * Reason reported when a provider session's terminal state could not be read.
     */
    public static final String SESSION_TERMINAL_STATE_UNAVAILABLE = "SESSION_TERMINAL_STATE_UNAVAILABLE";

    // endregion

    // region Constructors

    /**
     * Validates required response fields.
     */
    public AgentResponse {
        Objects.requireNonNull(status, "status");
    }

    // endregion

    // region Public methods

    /**
     * Creates a mutation success response carrying the updated file revision.
     *
     * @param relativePath repository-relative target path
     * @param revision     updated opaque file revision
     * @return completed response
     */
    public static AgentResponse completed(String relativePath, String revision) {
        return new AgentResponse(AgentStatus.COMPLETED, null, null, new AgentMutationResult(relativePath, revision, 1));
    }

    /**
     * Creates a ready response with workspace readiness status.
     *
     * @param workspace workspace state identifier (e.g. "isolated")
     * @param pending   pending item count
     * @return ready agent response
     */
    public static AgentResponse ready(String workspace, int pending) {
        return new AgentResponse(AgentStatus.READY, null, null, new AgentStatusResult(workspace, pending));
    }

    /**
     * Creates a readiness response with explicit assigned-worktree guidance.
     *
     * @param workspace workspace state identifier
     * @param pending   pending coordination item count
     * @param worktree  assigned worktree path
     * @return ready agent response
     */
    public static AgentResponse ready(String workspace, int pending, String worktree) {
        return new AgentResponse(AgentStatus.READY,
                null,
                null,
                new AgentStatusResult(workspace,
                        pending,
                        worktree,
                        "Keep the provider in its current project directory. Use Synesis MCP for all reads, writes, " + "and commands; Synesis applies them internally in this assigned worktree. Do not "
                                + "switch branches, cd, or relaunch into the worktree. Native provider hooks are " + "optional and may be unavailable in desktop harnesses. If native editing is attempted "
                                + "and Synesis reports workspace_mismatch, stop native mutations and verify with Synesis MCP."));
    }

    /**
     * Creates a blocked response with a public reason code.
     *
     * @param reason public reason code
     * @return blocked agent response
     */
    public static AgentResponse blocked(AgentReason reason) {
        return new AgentResponse(AgentStatus.BLOCKED, Objects.requireNonNull(reason, "reason"), null, null);
    }

    /**
     * Creates a policy refusal that tells the caller why, with what detail, and what to do next, so it can retry
     * differently.
     *
     * @param reason      the stable reason code
     * @param detail      the detail fields, placed between the reason and the instruction
     * @param instruction what the caller does next
     * @return blocked agent response
     */
    public static AgentResponse policyDenied(String reason, Map<String, Object> detail, String instruction) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("reason", reason);
        result.putAll(detail);
        result.put("instruction", instruction);
        return new AgentResponse(AgentStatus.BLOCKED, AgentReason.POLICY_DENIED, AgentNextAction.RETRY, result);
    }

    /**
     * Creates the fail-closed response used when the terminal state of a provider session could not
     * be determined.
     *
     * @param failure the failure raised while reading the terminal state; its cause, when present,
     *                is the one classified
     * @return failed response asking for human help, tagged with bounded failure details
     */
    public static AgentResponse sessionTerminalStateUnavailable(Throwable failure) {
        Throwable cause = Objects.requireNonNullElse(failure.getCause(), failure);
        return new AgentResponse(AgentStatus.FAILED,
                AgentReason.INTERNAL_FAILURE,
                AgentNextAction.REQUEST_HUMAN_HELP,
                Map.of("reason", SESSION_TERMINAL_STATE_UNAVAILABLE, "causeType", cause.getClass().getSimpleName(), "causeCode", DoctorFindingCode.classifyDurableStateFailure(cause).value()));
    }

    /**
     * Reconstructs a bounded response previously produced by {@link #toMap()}.
     *
     * @param map response map produced by {@link #toMap()}
     * @return reconstructed response
     */
    public static AgentResponse fromMap(Map<String, Object> map) {
        Objects.requireNonNull(map, "map");
        Object rawStatus = map.get("status");
        if (!(rawStatus instanceof String status)) {
            throw new IllegalArgumentException("response status is required");
        }
        AgentReason reason = map.get("reason") instanceof String value ? AgentReason.fromValue(value) : null;
        AgentNextAction nextAction = map.get("nextAction") instanceof String value ? AgentNextAction.fromValue(value) : null;
        Object result = map.get("result");
        return new AgentResponse(AgentStatus.fromValue(status), reason, nextAction, result);
    }

    /**
     * Converts this response to a map omitting any null fields.
     *
     * @return map representation
     */
    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("status", status.value());
        if (reason != null) {
            map.put("reason", reason.value());
        }
        if (nextAction != null) {
            map.put("nextAction", nextAction.value());
        }
        if (result != null) {
            switch (result) {
                case AgentMutationResult(String path, String revision, int changedFiles) -> {
                    Map<String, Object> mutation = new LinkedHashMap<>();
                    mutation.put("path", path);
                    if (revision != null && !revision.isBlank()) {
                        mutation.put("revision", revision);
                        mutation.put("changedFiles", changedFiles);
                    }
                    map.put("result", mutation);
                }
                case AgentCapabilityResult(String capability, java.util.List<String> requiredFields) -> {
                    Map<String, Object> capMap = new LinkedHashMap<>();
                    if (capability != null) {
                        capMap.put("capability", capability);
                    }
                    if (requiredFields != null && !requiredFields.isEmpty()) {
                        capMap.put("requiredFields", requiredFields);
                    }
                    map.put("result", capMap);
                }
                case AgentStatusResult(
                        String workspace, int pending, String worktree, String instruction
                ) -> {
                    Map<String, Object> status = new LinkedHashMap<>();
                    status.put("workspace", workspace);
                    status.put("pending", pending);
                    if (worktree != null) {
                        status.put("worktree", worktree);
                    }
                    if (instruction != null) {
                        status.put("instruction", instruction);
                    }
                    map.put("result", status);
                }
                case AgentWorkspaceGuidance(
                        String controlCheckout, String assignedWorktree, String instruction
                ) -> map.put("result", Map.of("controlCheckout", controlCheckout, "assignedWorktree", assignedWorktree, "instruction", instruction));
                case Map<?, ?> resMap -> map.put("result", resMap);
                default -> map.put("result", result);
            }
        }
        return map;
    }

    /**
     * Serializes this response to a compact JSON string, omitting null fields.
     *
     * @return compact JSON representation
     * @throws IllegalStateException if response exceeds size limits
     */
    public String toJson() {
        String json = ProviderJson.write(toMap());
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_RESPONSE_BYTES) {
            throw new IllegalStateException("Agent response exceeds maximum size of " + MAX_RESPONSE_BYTES + " bytes (actual: " + bytes.length + " bytes)");
        }
        return json;
    }

    // endregion
}
