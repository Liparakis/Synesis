package org.synesis.mcp.contract;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * The authoritative, dependency-safe MCP wire and guidance catalog.
 *
 * <p>One immutable descriptor set drives wire compatibility, catalog content, generated tools/list entries, and
 * provider-facing guidance inputs. Two digests identify it: the wire compatibility digest covers only what changes how
 * a call is made and answered, and the catalog content digest adds descriptions and guidance, so a reworded
 * description never looks like a protocol break. The guidance artifact digest is computed by the renderer over its
 * output and is never part of either catalog identity, which keeps the identities free of cycles. The catalog contains
 * exactly eleven tools; adding or removing a descriptor is a protocol surface change and must update the contract
 * tests, including the pinned digests.</p>
 *
 * @since 1.0
 */
public final class McpToolCatalog {

    // region Constants

    /**
     * MCP session establishment and lane binding tool.
     */
    public static final String ENSURE_SESSION = "ensure_session";

    /**
     * MCP read tool.
     */
    public static final String READ_FILE = "read_file";

    /**
     * MCP revision-checked mutation tool.
     */
    public static final String APPLY_PATCH = "apply_patch";

    /**
     * MCP direct-argv command execution tool.
     */
    public static final String RUN_COMMAND = "run_command";

    /**
     * MCP durable inbox/action discovery tool.
     */
    public static final String GET_NEXT_ACTION = "get_next_action";

    /**
     * MCP coordination request tool.
     */
    public static final String REQUEST_COORDINATION = "request_coordination";

    /**
     * MCP coordination response and validation tool.
     */
    public static final String RESPOND_COORDINATION = "respond_coordination";

    /**
     * MCP capability implementation publication tool.
     */
    public static final String PUBLISH_CAPABILITY_IMPLEMENTATION = "publish_capability_implementation";

    /**
     * MCP isolated lane completion tool.
     */
    public static final String FINISH_LANE = "finish_lane";

    /**
     * MCP isolated lane cancellation tool.
     */
    public static final String CANCEL_LANE = "cancel_lane";

    /**
     * MCP tool that sends text to other lanes or to the operator.
     */
    public static final String SEND_MESSAGE = "send_message";

    /**
     * Current descriptor schema version.
     */
    public static final int DESCRIPTOR_VERSION = 1;

    /**
     * Supported MCP protocol range.
     */
    public static final String PROTOCOL_RANGE = "2025-06-18..2025-06-18";

    /**
     * Error codes every tool can return, in their published order.
     */
    private static final List<String> STABLE_ERROR_CODES = List.of("INVALID_REQUEST", "STALE_AUTHORITY", "COORDINATION_BLOCKED", "RETRYABLE_FAILURE");

    /**
     * What a caller should do after each error code.
     */
    private static final Map<String, String> ERROR_RECOVERABILITY = Map.of("INVALID_REQUEST", "terminal", "STALE_AUTHORITY", "reestablish_session", "COORDINATION_BLOCKED", "inspect_inbox",
            "RETRYABLE_FAILURE", "bounded_retry");

    /**
     * Idempotency promise shared by every tool.
     */
    private static final Map<String, String> IDEMPOTENCY_SEMANTICS = Map.of("default", "server-issued identity and exact-caller idempotent");

    /**
     * Authorization every tool requires.
     */
    private static final List<String> AUTHORIZATION_REQUIREMENTS = List.of("EXACT_SESSION_BINDING");

    /**
     * Documentation metadata shared by every tool.
     */
    private static final Map<String, Object> DOCUMENTATION_METADATA = Map.of("source", "synesis-mcp-contract", "version", DESCRIPTOR_VERSION);

    /**
     * Guidance every tool's descriptor starts with; a descriptor may carry its own.
     */
    private static final List<String> GUIDANCE_TEMPLATES = List.of("follow the durable next action and typed arguments");

    /**
     * Rules every guidance renderer applies.
     */
    private static final List<String> RENDERING_RULES = List.of("render raw tool names without provider namespace decoration");

    /**
     * Agent-facing instructions shared by every tool.
     */
    private static final List<String> BEHAVIORAL_INSTRUCTIONS = List.of("never guess identifiers or retry failed mutations blindly");

    /**
     * Pattern of a server-issued capability request handle.
     */
    private static final String REQUEST_HANDLE_PATTERN = "^req_[A-Za-z0-9]{12,64}$";

    /**
     * Output schema of every tool that does not declare its own.
     */
    private static final Map<String, Object> GENERIC_OUTPUT = objectSchema(Map.of("status", property("string"), "result", Map.of("type", "object")), List.of());

    /**
     * The descriptors in display order.
     */
    private static final List<Descriptor> DESCRIPTORS = buildDescriptors();

    /**
     * Raw wire names in tools/list order.
     */
    private static final List<String> RAW_NAMES = DESCRIPTORS.stream().map(Descriptor::wireName).toList();

    /**
     * Both identities of {@link #DESCRIPTORS}, computed once.
     */
    private static final Identity IDENTITIES = identities(DESCRIPTORS);

    // endregion

    // region Constructors

    /**
     * Not instantiable; the catalog is static.
     */
    private McpToolCatalog() {
    }

    // endregion

    // region Public methods

    /**
     * Returns the immutable raw wire names in tools/list order.
     *
     * @return raw names
     */
    public static List<String> rawNames() {
        return RAW_NAMES;
    }

    /**
     * Returns the safe-call protocol identity.
     *
     * @return SHA-256 wire compatibility digest
     */
    public static String wireCompatibilityDigest() {
        return IDENTITIES.wireCompatibilityDigest();
    }

    /**
     * Returns the complete descriptor and renderer-input identity.
     *
     * @return SHA-256 catalog content digest
     */
    public static String catalogContentDigest() {
        return IDENTITIES.catalogContentDigest();
    }

    /**
     * Returns the tools/list projection generated from the descriptors.
     *
     * @return immutable MCP tool maps
     */
    public static List<Map<String, Object>> toolsList() {
        return DESCRIPTORS.stream().map(Descriptor::toolsListEntry).toList();
    }

    /**
     * Computes a guidance artifact digest over rendered bytes.
     *
     * @param artifactRole  stable artifact role
     * @param provider      provider identifier
     * @param renderedBytes rendered artifact bytes
     * @return SHA-256 artifact digest
     * @throws NullPointerException if an argument is null
     */
    public static String guidanceArtifactDigest(String artifactRole, String provider, byte[] renderedBytes) {
        Objects.requireNonNull(artifactRole, "artifactRole");
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(renderedBytes, "renderedBytes");
        var manifest = new LinkedHashMap<String, Object>();
        manifest.put("artifactRole", artifactRole);
        manifest.put("provider", provider);
        manifest.put("rendererVersion", DESCRIPTOR_VERSION);
        manifest.put("artifactContentHash", digest(renderedBytes));
        return digest(canonical(manifest));
    }

    // endregion

    // region Package-private methods

    /**
     * Returns the immutable descriptors in deterministic display order.
     *
     * @return descriptor list
     */
    static List<Descriptor> descriptors() {
        return DESCRIPTORS;
    }

    /**
     * Derives the two catalog identities from an authoritative descriptor set.
     *
     * <p>This operation intentionally excludes rendered guidance artifacts. It exists so tests can prove that a
     * content-only descriptor change does not masquerade as a wire incompatibility.</p>
     *
     * @param descriptors authoritative descriptors
     * @return wire and complete catalog identities
     * @throws NullPointerException     if the list or a descriptor is null
     * @throws IllegalArgumentException if the list is empty
     */
    static Identity identities(List<Descriptor> descriptors) {
        var copy = List.copyOf(descriptors);
        if (copy.isEmpty()) {
            throw new IllegalArgumentException("descriptor set must not be empty");
        }

        // The wire digest ignores display order, so only a protocol change can move it
        return new Identity(digest(canonical(copy.stream().sorted(Comparator.comparing(Descriptor::wireName)).map(Descriptor::wireSemantics).toList())),
                digest(canonical(copy.stream().sorted(Comparator.comparingInt(Descriptor::displayOrder)).map(Descriptor::contentSemantics).toList())));
    }

    /**
     * Returns deterministic inputs used by a guidance renderer.
     *
     * @param provider provider identifier
     * @return canonical renderer input
     */
    static String guidanceRendererInput(String provider) {
        Objects.requireNonNull(provider, "provider");
        var input = new LinkedHashMap<String, Object>();
        input.put("provider", provider);
        input.put("wireCompatibilityDigest", wireCompatibilityDigest());
        input.put("catalogContentDigest", catalogContentDigest());
        input.put("descriptors", DESCRIPTORS.stream().map(Descriptor::guidanceSemantics).toList());
        return canonical(input);
    }

    // endregion

    // region Descriptors

    /**
     * Lists every descriptor in display order.
     *
     * @return descriptors
     */
    private static List<Descriptor> buildDescriptors() {
        return List.of(
                ensureSession(),
                readFile(),
                applyPatch(),
                runCommand(),
                getNextAction(),
                requestCoordination(),
                respondCoordination(),
                publishCapabilityImplementation(),
                finishLane(),
                cancelLane(),
                sendMessage());
    }

    /**
     * Describes {@link #ENSURE_SESSION}.
     *
     * @return descriptor
     */
    private static Descriptor ensureSession() {
        return descriptor(ENSURE_SESSION,
                "Ensures an active, verified Synesis workspace session. Keep every task member inside task, including role, workGroupId, reviewTargets, intentId, claimEpoch, and claims; top-level task fields beside a task object are rejected. Before visible task mutation, include task.goal, task.acceptance, task.claims, and any knownDependencies as structured capability identifiers to announce intent and acquire the exact repository-relative ownership selectors; likelyScopes alone does not announce work or acquire claims. To extend a lane, follow the projected ensure_session continuation with its exact task.intentId and task.claimEpoch; existing claims and dependencies are retained.",
                objectSchema(Map.of("task", taskSchema(), "refresh", property("boolean")), List.of()),
                GENERIC_OUTPUT, "ensure-session",
                "MUTATING",
                List.of("SESSION_BINDING"),
                1);
    }

    /**
     * Builds the {@code task} input of {@link #ENSURE_SESSION}.
     *
     * @return schema
     */
    private static Map<String, Object> taskSchema() {
        Map<String, Object> claimSelector = objectSchema(Map.of("path", text("Repository-relative path"),
                "kind", enumOf(List.of("path_exact", "path_subtree"), null)), List.of("path"));
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("goal", text("Announced task goal"));
        properties.put("acceptance", text("Announced acceptance criteria"));
        properties.put("likelyScopes", stringArray("Descriptive planning hints only; these do not announce intent or acquire ownership"));
        properties.put("knownDependencies",
                stringArray("Explicit capability identifiers required by this task; prose and file changes do not create dependencies"));
        properties.put("workGroupId", uuid(null));
        properties.put("intentId", uuid("Exact current intent required to extend a lane"));
        properties.put("claimEpoch", positiveInteger("Exact current claim epoch required to extend a lane"));
        properties.put("role", enumOf(List.of("producer", "reviewer"), "Semantic review-routing role; it does not change ownership claims"));
        properties.put("reviewTargets", selectorArray("Non-ownership selectors identifying producer work this reviewer may review", claimSelector));
        properties.put("unwindCompletion", bool("Authorized unwind of this caller's prepared but unpublished completion"));
        properties.put("repairIntentId", uuid(null));
        properties.put("repairSnapshotId", property("string"));
        properties.put("claims", selectorArray("Intent and ownership selectors acquired by this session; keep them disjoint from other work", claimSelector));
        return objectSchema(properties, List.of());
    }

    /**
     * Describes {@link #READ_FILE}.
     *
     * @return descriptor
     */
    private static Descriptor readFile() {
        return descriptor(READ_FILE,
                "Reads text file content from the assigned worktree or REVIEW snapshot. During capability validation, provide capabilityRequestHandle and implementationRevision from get_next_action to read that request's exact immutable validation revision.",
                objectSchema(Map.of("path", text("Repository-relative file path"),
                        "startLine", integer("1-based starting line number (default: 1)"),
                        "endLine", integer("1-based ending line number (default: EOF)"),
                        "maxBytes", integer("Maximum UTF-8 bytes to return (default: 65536)"),
                        "capabilityRequestHandle", validationHandle(),
                        "implementationRevision", validationRevision()), List.of("path")),
                GENERIC_OUTPUT, "read-file",
                "READ_ONLY",
                List.of("SESSION_BINDING"),
                2);
    }

    /**
     * Describes {@link #APPLY_PATCH}.
     *
     * @return descriptor
     */
    private static Descriptor applyPatch() {
        Map<String, Object> editSchema = objectSchema(Map.of("find", property("string"), "replace", property("string"), "expectedOccurrences", property("integer")), List.of("find", "replace", "expectedOccurrences"));
        return descriptor(APPLY_PATCH,
                "Applies a structured file patch to the assigned worktree.",
                objectSchema(Map.of("path", text("Repository-relative file path"),
                        "create", bool("Set true for new file creation"),
                        "content", text("Full file content for creation mode"),
                        "expectedHash", text("SHA-256 hex string of existing contentHash returned by synesis.read_file (required for modification)"),
                        "edits", Map.of("type", "array", "items", editSchema, "description", "List of replacement edits (required for modification)")), List.of("path")),
                GENERIC_OUTPUT, "apply-patch",
                "MUTATING",
                List.of("SESSION_BINDING", "CLAIM"),
                3);
    }

    /**
     * Describes {@link #RUN_COMMAND}, the one tool with its own output schema.
     *
     * @return descriptor
     */
    private static Descriptor runCommand() {
        Map<String, Object> commandEvidence = objectSchema(Map.ofEntries(Map.entry("outcome", property("string")),
                Map.entry("exitCode", property("integer")),
                Map.entry("stdout", property("string")),
                Map.entry("stderr", property("string")),
                Map.entry("stdoutTruncated", property("boolean")),
                Map.entry("stderrTruncated", property("boolean")),
                Map.entry("stdoutBytesRead", property("integer")),
                Map.entry("stderrBytesRead", property("integer")),
                Map.entry("stdoutBytesRetained", property("integer")),
                Map.entry("stderrBytesRetained", property("integer")),
                Map.entry("sandbox", text("How the command was confined: the sandbox's name, NONE_ALLOWED_BY_DECISION when the project's signed decision allowed it to run without one, or NONE when it was refused"))), List.of());
        Map<String, Object> commandResult = objectSchema(Map.of("status", property("string"), "result", commandEvidence), List.of());
        return descriptor(RUN_COMMAND,
                "Executes direct argv inside the assigned worktree or REVIEW snapshot. During capability validation, provide capabilityRequestHandle and implementationRevision from get_next_action to run tests against that request's exact immutable validation revision.",
                objectSchema(Map.of("argv",
                        Map.of("type", "array", "minItems", 1, "items", property("string"), "description", "Executable and arguments passed directly without a shell"),
                        "workingDirectory", text("Relative lane directory; default '.'"),
                        "timeoutSeconds",
                        Map.of("type", "integer", "minimum", 1, "maximum", 3600, "description", "Execution timeout in seconds; default 120"),
                        "capabilityRequestHandle", validationHandle(),
                        "implementationRevision", validationRevision()), List.of("argv")),
                commandResult,
                "run-command",
                "MUTATING",
                List.of("SESSION_BINDING"),
                4);
    }

    /**
     * Describes {@link #GET_NEXT_ACTION}.
     *
     * @return descriptor
     */
    private static Descriptor getNextAction() {
        return descriptor(GET_NEXT_ACTION,
                "Retrieves the highest-priority actionable coordination item. Call without arguments to read the durable coordination inbox. The optional completionRequested boolean is a call-local request to evaluate completion; after implementation, tests, and acceptance criteria are complete, call get_next_action once with completionRequested:true to request the exact publication projection. Missing or false continues implementation and does not inherit a prior request. The optional integrationCheck input is a read-only compatibility check of explicitly supplied candidate facts; it never advances a lane or WorkGroup and must not replace empty-argument polling or be treated as lifecycle completion. If the response is workflow IMPLEMENT without a concrete recommendedTool and arguments, continue ordinary coding in the assigned worktree and do not inspect protected .synesis/** metadata. Execute each concrete recommendedTool with its exact arguments before another lifecycle action. When the response is WAIT, end your turn: do not sleep or poll on a timer; Synesis wakes you when something arrives for your lane. For repeated IMPLEMENT or blocked projections, compare workflow.actionId, honor workflow.retryAfterMs (default 5000 ms), and stop after workflow.maxUnchangedPolls unchanged responses (default 3). Reset the count when actionId changes. At the limit, report the stalled actionId and stop polling until a fresh state-change signal or human input; an active WorkGroup alone does not justify repeated unchanged calls.",
                objectSchema(Map.of("completionRequested", bool("Request completion projection for this call only; false or absent continues implementation"),
                                "integrationCheck",
                                Map.of("type", "object", "description", "Read-only compatibility facts; never advances lifecycle. Do not use as a substitute for get_next_action with empty arguments or to close a lane.")),
                        List.of()),
                GENERIC_OUTPUT, "get-next-action",
                "READ_ONLY",
                List.of("SESSION_BINDING"),
                5);
    }

    /**
     * Describes {@link #REQUEST_COORDINATION}.
     *
     * @return descriptor
     */
    private static Descriptor requestCoordination() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("intentId", uuid(null));
        payload.put("selectors", stringArray(null));
        payload.put("revision", positiveInteger("Contract revision the caller read and accepts"));
        payload.put("targetParticipant", property("string"));
        payload.put("proposal", property("string"));
        payload.put("artifact", property("string"));
        payload.put("capability", text("The caller's own name for what it depends on, as listed in its task.knownDependencies"));
        payload.put("contract", contractSchema());
        payload.put("paths", stringArray("Repository-relative files the contract covers, all claimed by the caller; a path ending in / names a subtree"));
        payload.put("answers", stringArray("changeRequest identifiers this revision covers"));
        payload.put("ownerPath", text("Repository-relative file the caller builds on; the lane claiming it is the owner"));
        payload.put("need", text("What the caller needs from that file that its contract does not say"));
        payload.put("workGroupId", uuid(null));
        payload.put("goal", property("string"));
        payload.put("acceptance", property("string"));
        payload.put("snapshotId", property("string"));
        payload.put("reviewPolicy", objectSchema(Map.of("mandatory", property("boolean"), "independenceRequired", property("boolean")), List.of("mandatory", "independenceRequired")));
        payload.put("grantId", uuid(null));
        payload.put("claimEpoch", positiveInteger(null));
        Map<String, Object> schema = kindDiscriminatedSchema(
                List.of("contract_publish", "contract_bind", "contract_change_request", "collaboration_status", "scope_revision", "handoff", "work_group_join", "continuation", "work_group_create"),
                payload,
                List.of(new PayloadKind("contract_publish", List.of("paths", "contract", "answers"), List.of("paths", "contract")),
                        new PayloadKind("contract_bind", List.of("capability", "ownerPath", "revision"), List.of("capability", "ownerPath", "revision")),
                        new PayloadKind("contract_change_request", List.of("ownerPath", "need"), List.of("ownerPath", "need"))));
        return descriptor(REQUEST_COORDINATION,
                "Submits one strict contract or collaboration request. One public contract covers a claimed file: every agent can read it, and only the lane that claims the file publishes it. contract_publish publishes the complete contract over paths the caller claims, or its next revision, and may list in answers the change requests it covers. contract_bind accepts the exact revision of the contract over ownerPath for the dependency the caller names in capability; after the owner publishes a new revision, bind again. contract_change_request tells the lane claiming ownerPath what the caller needs, and asks for a contract where none exists yet. Only fields declared for the selected kind are allowed.",
                schema,
                GENERIC_OUTPUT, "request-coordination",
                "MUTATING",
                List.of("SESSION_BINDING", "COORDINATION"),
                6);
    }

    /**
     * Describes {@link #RESPOND_COORDINATION}.
     *
     * @return descriptor
     */
    private static Descriptor respondCoordination() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("capabilityRequestHandle", requestHandle(null));
        payload.put("changeRequest", uuid("Identifier of the contract change request being answered"));
        payload.put("decision", enumOf(List.of("accepted", "declined"), null));
        payload.put("contractField", enumOf(List.of("purpose", "inputs", "output", "requiredBehavior", "errorSemantics", "sideEffects", "invariants", "compatibility", "performance", "concurrency", "acceptanceTests"),
                "The field of the contract that the implementation breaks; required with result revision_required"));
        payload.put("reason", property("string"));
        payload.put("coordinationRequest", uuid(null));
        payload.put("coordinationStatus", enumOf(List.of("ACCEPTED", "REVISED", "REJECTED", "CANCELLED", "COMPLETED"), null));
        payload.put("proposal", property("string"));
        payload.put("inboxItemId", uuid(null));
        payload.put("resolution", enumOf(List.of("ACCEPTED", "REVISED", "REJECTED", "CANCELLED", "COMPLETED"), null));
        payload.put("grantId", uuid(null));
        payload.put("snapshotId", property("string"));
        payload.put("intentId", uuid(null));
        payload.put("claimEpoch", positiveInteger(null));
        payload.put("result", enumOf(List.of("inspect", "accepted", "revision_required", "rejected"), null));
        payload.put("implementationRevision", positiveInteger(null));
        payload.put("failedAcceptanceTests", stringArray(null));
        Map<String, Object> schema = kindDiscriminatedSchema(
                List.of("contract_change_response", "coordination_response", "inbox_acknowledge", "inbox_resolve", "implementation_validation", "review_validation"),
                payload,
                List.of(new PayloadKind("contract_change_response", List.of("changeRequest", "decision", "reason"), List.of("changeRequest", "decision")),
                        new PayloadKind("coordination_response", List.of("coordinationRequest", "coordinationStatus", "proposal"), List.of("coordinationRequest", "coordinationStatus")),
                        new PayloadKind("implementation_validation",
                                List.of("inboxItemId", "capabilityRequestHandle", "implementationRevision", "result", "reason", "contractField", "failedAcceptanceTests"),
                                List.of("inboxItemId", "capabilityRequestHandle", "implementationRevision", "result"))));
        return descriptor(RESPOND_COORDINATION,
                "Responds to a pending coordination item or validates an implementation. For implementation_validation, get_next_action first projects result=inspect; execute it before reading/running tests with the projected capabilityRequestHandle and implementationRevision. Only after that exact validation workspace is active may you choose accepted or revision_required; revision_required needs a reason and contractField, the field of the contract you bound to that the implementation breaks. contract_change_response answers one change request against a contract of the caller's lane: accepted when the current revision covers it, or declined with a reason. For kind coordination_response, payload requires the owned request UUID and status; proposal is optional. The request target chooses the status; Synesis does not choose a CONTRACT judgment.",
                schema,
                GENERIC_OUTPUT, "respond-coordination",
                "MUTATING",
                List.of("SESSION_BINDING", "COORDINATION"),
                7);
    }

    /**
     * Describes {@link #PUBLISH_CAPABILITY_IMPLEMENTATION}.
     *
     * @return descriptor
     */
    private static Descriptor publishCapabilityImplementation() {
        return descriptor(PUBLISH_CAPABILITY_IMPLEMENTATION,
                "Publishes an immutable claimed-source snapshot for the accepted capability request and exact owner intent. Supply contractRevision, intentId, claimEpoch, and expectedTreeHash from the current get_next_action projection; stale evidence is rejected.",
                objectSchema(Map.of("capabilityRequestHandle", requestHandle("Server-issued capability request handle"),
                        "summary", text("Human-readable summary of this implementation"),
                        "contractRevision", positiveInteger("Exact accepted contract revision from the current projection"),
                        "intentId", uuid("Exact active owner intent ID from the current projection"),
                        "claimEpoch", positiveInteger("Exact active owner claim epoch from the current projection"),
                        "expectedTreeHash",
                        Map.of("type", "string", "pattern", "^[0-9a-f]{40}([0-9a-f]{24})?$", "description", "Projected Git tree hash for the claimed source snapshot")),
                        List.of("capabilityRequestHandle", "contractRevision", "intentId", "claimEpoch", "expectedTreeHash")),
                GENERIC_OUTPUT, "publish-capability",
                "MUTATING",
                List.of("SESSION_BINDING", "CAPABILITY"),
                8);
    }

    /**
     * Describes {@link #FINISH_LANE}.
     *
     * @return descriptor
     */
    private static Descriptor finishLane() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("outcome", enumOf(List.of("snapshot", "no_change"), "Terminal artifact outcome; no_change requires the server's clean-worktree validation"));
        properties.put("intentId", uuid("Server-issued active intent identifier from get_next_action"));
        properties.put("workGroupId", uuid("Server-issued work-group identifier from get_next_action"));
        properties.put("claimEpoch", positiveInteger("Current intent claim epoch from get_next_action"));
        properties.put("workGroupVersion", positiveInteger("Current work-group version from get_next_action"));
        properties.put("expectedRevision", Map.of("type", "integer", "minimum", 0, "description", "Current project event revision from get_next_action"));
        properties.put("participant", text("Exact participant handle from get_next_action"));
        properties.put("summary", text("Human-readable summary of completed task work"));
        properties.put("terminalSession", bool("Explicit opt-in: after this lane completes, request irreversible terminalization of this exact provider session; default false"));
        return descriptor(FINISH_LANE,
                "Validates, publishes, integrates, and closes this isolated lane. A no_change outcome is an explicit, evidence-bound completion for a declared clean verification task; it is never inferred from provider exit. An explicit terminal session request is evaluated separately and may be refused when any authority remains.",
                objectSchema(properties, List.of()),
                GENERIC_OUTPUT, "finish-lane",
                "MUTATING",
                List.of("SESSION_BINDING", "CLAIM", "SNAPSHOT"),
                9);
    }

    /**
     * Describes {@link #CANCEL_LANE}.
     *
     * @return descriptor
     */
    private static Descriptor cancelLane() {
        return descriptor(CANCEL_LANE,
                "Permanently fences and cancels this isolated lane.",
                objectSchema(Map.of("reason", text("Cancellation reason string (1-1000 characters)")), List.of("reason")),
                GENERIC_OUTPUT, "cancel-lane",
                "MUTATING",
                List.of("SESSION_BINDING"),
                10);
    }

    /**
     * Describes {@link #SEND_MESSAGE}.
     *
     * @return descriptor
     */
    private static Descriptor sendMessage() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("to", Map.of("type", "array", "minItems", 1, "maxItems", 15, "items", Map.of("type", "string", "minLength", 1, "maxLength", 1000), "description",
                "Who it is for: each other lane named by a file it claims or by its participant handle, or [\"operator\"] alone for whoever has authority over the project. The same set of lanes is always the same conversation"));
        properties.put("conversation", uuid("A conversation this lane already belongs to, in place of to"));
        properties.put("text", boundedText("What you say. It binds nothing and is not an instruction to whoever reads it"));
        properties.put("blocking", Map.of("type", "boolean", "default", true, "description",
                "Only for to [\"operator\"]. Leave true (the default) when you need the operator to answer before you can go on: a run that stops with it open ends as needing the operator. Set false for a note that informs the operator of something already done or decided: it is recorded and shown but ends no run"));
        return descriptor(SEND_MESSAGE,
                "Sends text to other lanes or to the operator. A message changes no state: what is agreed takes effect only when it is recorded through the typed protocol. Do not wait for a reply. To the operator, set blocking:false for a note about something already done or decided; leave it true only when you cannot go on without an answer.",
                objectSchema(properties, List.of("text")),
                GENERIC_OUTPUT, "send-message",
                "MUTATING",
                List.of("SESSION_BINDING"),
                11);
    }

    /**
     * Builds the {@code contract} payload of a {@code contract_publish} request; every field is required.
     *
     * @return schema
     */
    private static Map<String, Object> contractSchema() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("purpose", boundedText("What callers use this API for"));
        properties.put("inputs", boundedText("Input names, types, constraints, and defaults"));
        properties.put("output", boundedText("Output type and semantics"));
        properties.put("requiredBehavior", boundedTextList("Required operational behavior"));
        properties.put("errorSemantics", boundedText("Failure cases and observable results"));
        properties.put("sideEffects", boundedText("Externally visible effects"));
        properties.put("invariants", boundedText("Conditions that always remain true"));
        properties.put("compatibility", boundedText("Compatibility and evolution requirements"));
        properties.put("performance", boundedText("Latency and resource requirements"));
        properties.put("concurrency", boundedText("Concurrency, ordering, and consistency guarantees"));
        properties.put("acceptanceTests", boundedTextList("Acceptance criteria for the published implementation"));
        return objectSchema(properties, List.of("purpose", "inputs", "output", "requiredBehavior", "errorSemantics", "sideEffects", "invariants", "compatibility", "performance", "concurrency", "acceptanceTests"));
    }

    /**
     * Builds one descriptor with the policy every tool shares.
     *
     * @param name         wire name
     * @param description  display description
     * @param input        input schema
     * @param output       output schema
     * @param handler      protocol handler identity
     * @param mutability   READ_ONLY or MUTATING
     * @param capabilities capabilities the call requires
     * @param order        display order
     * @return descriptor
     */
    private static Descriptor descriptor(String name, String description, Map<String, Object> input, Map<String, Object> output, String handler, String mutability, List<String> capabilities, int order) {
        return new Descriptor(name, input, output, mutability, capabilities, handler, description, order, GUIDANCE_TEMPLATES);
    }

    // endregion

    // region Schema builders

    /**
     * Builds a schema with only a type.
     *
     * @param type JSON Schema type
     * @return schema
     */
    private static Map<String, Object> property(String type) {
        return Map.of("type", type);
    }

    /**
     * Builds a schema from key/value pairs, adding a description when one is given.
     *
     * @param description description, or null for none
     * @param keyValues   alternating keys and values
     * @return mutable schema
     */
    private static Map<String, Object> described(String description, Object... keyValues) {
        var schema = new LinkedHashMap<String, Object>();
        for (var i = 0; i < keyValues.length; i += 2) {
            schema.put((String) keyValues[i], keyValues[i + 1]);
        }
        if (description != null) {
            schema.put("description", description);
        }
        return schema;
    }

    /**
     * Builds a UUID string schema.
     *
     * @param description description, or null for none
     * @return schema
     */
    private static Map<String, Object> uuid(String description) {
        return described(description, "type", "string", "format", "uuid");
    }

    /**
     * Builds a described string schema.
     *
     * @param description description
     * @return schema
     */
    private static Map<String, Object> text(String description) {
        return described(description, "type", "string");
    }

    /**
     * Builds a described integer schema.
     *
     * @param description description
     * @return schema
     */
    private static Map<String, Object> integer(String description) {
        return described(description, "type", "integer");
    }

    /**
     * Builds a described boolean schema.
     *
     * @param description description
     * @return schema
     */
    private static Map<String, Object> bool(String description) {
        return described(description, "type", "boolean");
    }

    /**
     * Builds an integer schema with a minimum of one.
     *
     * @param description description, or null for none
     * @return schema
     */
    private static Map<String, Object> positiveInteger(String description) {
        return described(description, "type", "integer", "minimum", 1);
    }

    /**
     * Builds a string enumeration schema.
     *
     * @param values      allowed values in order
     * @param description description, or null for none
     * @return schema
     */
    private static Map<String, Object> enumOf(List<String> values, String description) {
        return described(description, "type", "string", "enum", values);
    }

    /**
     * Builds a string array schema.
     *
     * @param description description, or null for none
     * @return schema
     */
    private static Map<String, Object> stringArray(String description) {
        return described(description, "type", "array", "items", property("string"));
    }

    /**
     * Builds a described array schema of selector objects.
     *
     * @param description description
     * @param selector    item schema
     * @return schema
     */
    private static Map<String, Object> selectorArray(String description, Map<String, Object> selector) {
        return described(description, "type", "array", "items", selector);
    }

    /**
     * Builds a capability request handle schema.
     *
     * @param description description, or null for none
     * @return schema
     */
    private static Map<String, Object> requestHandle(String description) {
        return described(description, "type", "string", "pattern", REQUEST_HANDLE_PATTERN);
    }

    /**
     * Builds the handle input that selects the request under validation.
     *
     * @return schema
     */
    private static Map<String, Object> validationHandle() {
        return requestHandle("Exact requester-owned capability handle shown for the current validation");
    }

    /**
     * Builds the revision input that selects the implementation under validation.
     *
     * @return schema
     */
    private static Map<String, Object> validationRevision() {
        return positiveInteger("Exact implementation revision shown for the current validation");
    }

    /**
     * Builds a described string schema of 1 to 2,000 characters.
     *
     * @param description description
     * @return schema
     */
    private static Map<String, Object> boundedText(String description) {
        return described(description, "type", "string", "minLength", 1, "maxLength", 2000);
    }

    /**
     * Builds a described array of at most 16 strings of 1 to 1,000 characters.
     *
     * @param description description
     * @return schema
     */
    private static Map<String, Object> boundedTextList(String description) {
        return described(description, "type", "array", "maxItems", 16, "items", Map.of("type", "string", "minLength", 1, "maxLength", 1000));
    }

    /**
     * Builds a {@code kind}/{@code payload} object schema. Each constrained kind gets its own strict alternative, in the
     * order given, followed by one alternative that admits the remaining kinds with the unrestricted payload.
     *
     * @param allKinds          every kind, in order
     * @param payloadProperties every payload field any kind may use
     * @param constrained       kinds whose payload is restricted to named fields
     * @return schema
     */
    private static Map<String, Object> kindDiscriminatedSchema(List<String> allKinds, Map<String, Object> payloadProperties, List<PayloadKind> constrained) {
        var payloadSchema = objectSchema(payloadProperties, List.of());
        var schema = objectSchema(Map.of("kind", enumOf(allKinds, null), "payload", payloadSchema), List.of("kind", "payload"));
        var alternatives = new ArrayList<Map<String, Object>>();
        for (var payloadKind : constrained) {
            var selected = new LinkedHashMap<String, Object>();
            payloadKind.allowedFields().forEach(field -> selected.put(field, payloadProperties.get(field)));
            var strictPayload = objectSchema(selected, payloadKind.requiredFields());
            strictPayload.put("additionalProperties", false);
            alternatives.add(objectSchema(Map.of("kind", enumOf(List.of(payloadKind.kind()), null), "payload", strictPayload), List.of("kind", "payload")));
        }

        var constrainedKinds = constrained.stream().map(PayloadKind::kind).toList();
        var otherKinds = allKinds.stream().filter(value -> !constrainedKinds.contains(value)).toList();
        if (!otherKinds.isEmpty()) {
            alternatives.add(objectSchema(Map.of("kind", enumOf(otherKinds, null), "payload", payloadSchema), List.of("kind", "payload")));
        }
        schema.put("oneOf", List.copyOf(alternatives));
        return schema;
    }

    /**
     * Builds an object schema, leaving out {@code required} when nothing is.
     *
     * @param properties property schemas
     * @param required   required property names
     * @return mutable schema
     */
    private static Map<String, Object> objectSchema(Map<String, Object> properties, List<String> required) {
        var value = new LinkedHashMap<String, Object>();
        value.put("type", "object");
        value.put("properties", properties);
        if (!required.isEmpty()) {
            value.put("required", required);
        }
        return value;
    }

    // endregion

    // region Canonical form and digests

    /**
     * Deep-copies a schema into unmodifiable maps and lists, so a descriptor cannot change after construction.
     *
     * @param value schema
     * @return frozen copy, or null for null
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> freeze(Map<String, Object> value) {
        return (Map<String, Object>) freezeObject(value);
    }

    /**
     * Deep-copies one schema value; maps keep their iteration order and their keys become strings.
     *
     * @param value map, list or scalar
     * @return frozen copy
     */
    private static Object freezeObject(Object value) {
        if (value instanceof Map<?, ?> map) {
            var copy = new LinkedHashMap<String, Object>();
            map.forEach((key, item) -> copy.put(String.valueOf(key), freezeObject(item)));
            return Collections.unmodifiableMap(copy);
        }
        if (value instanceof List<?> list) {
            return List.copyOf(list.stream().map(McpToolCatalog::freezeObject).toList());
        }
        return value;
    }

    /**
     * Renders a value as compact JSON with object keys sorted, so equal content always yields equal bytes.
     *
     * @param value null, string, number, boolean, map or list
     * @return canonical JSON
     * @throws IllegalArgumentException for any other type
     */
    private static String canonical(Object value) {
        return switch (value) {
            case null -> "null";
            case String string -> quote(string);
            case Number number -> number.toString();
            case Boolean bool -> bool.toString();
            case Map<?, ?> map -> map.entrySet()
                    .stream()
                    .sorted(Map.Entry.comparingByKey(Comparator.comparing(String::valueOf)))
                    .map(entry -> quote(String.valueOf(entry.getKey())) + ":" + canonical(entry.getValue()))
                    .collect(Collectors.joining(",", "{", "}"));
            case List<?> list -> list.stream().map(McpToolCatalog::canonical).collect(Collectors.joining(",", "[", "]"));
            default -> throw new IllegalArgumentException("unsupported canonical value: " + value.getClass());
        };
    }

    /**
     * Quotes a string as JSON, escaping quotes, backslashes and control characters.
     *
     * @param value string
     * @return JSON string literal
     */
    private static String quote(String value) {
        var builder = new StringBuilder("\"");
        value.codePoints().forEach(codePoint -> {
            switch (codePoint) {
                case '"' -> builder.append("\\\"");
                case '\\' -> builder.append("\\\\");
                case '\b' -> builder.append("\\b");
                case '\f' -> builder.append("\\f");
                case '\n' -> builder.append("\\n");
                case '\r' -> builder.append("\\r");
                case '\t' -> builder.append("\\t");
                default -> {
                    if (codePoint < 0x20) {
                        builder.append(String.format("\\u%04x", codePoint));
                    } else {
                        builder.appendCodePoint(codePoint);
                    }
                }
            }
        });
        return builder.append('"').toString();
    }

    /**
     * Hashes a string's UTF-8 bytes.
     *
     * @param value string
     * @return lowercase hex SHA-256
     */
    private static String digest(String value) {
        return digest(value.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Hashes bytes.
     *
     * @param value bytes
     * @return lowercase hex SHA-256
     */
    private static String digest(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    // endregion

    // region Types

    /**
     * One kind of a kind/payload request whose payload is restricted to exactly the fields it names.
     *
     * @param kind           kind value
     * @param allowedFields  payload fields the kind may use, in schema order
     * @param requiredFields payload fields the kind must use
     */
    private record PayloadKind(String kind, List<String> allowedFields, List<String> requiredFields) {

    }

    /**
     * Pair of non-circular catalog identities.
     *
     * @param wireCompatibilityDigest protocol and execution identity
     * @param catalogContentDigest    complete descriptor-content identity
     */
    record Identity(String wireCompatibilityDigest, String catalogContentDigest) {

    }

    /**
     * Immutable MCP descriptor: the fields that differ between tools. The policy every tool shares is emitted from the
     * catalog's constants, under the same keys, when the descriptor is hashed.
     *
     * @param wireName                 wire name
     * @param inputSchema              input schema
     * @param outputSchema             output schema
     * @param mutabilityClassification mutability classification
     * @param requiredCapabilities     required capabilities
     * @param handlerKey               protocol handler identity
     * @param description              display description
     * @param displayOrder             display order
     * @param guidanceTemplates        guidance templates
     */
    record Descriptor(String wireName, Map<String, Object> inputSchema, Map<String, Object> outputSchema, String mutabilityClassification, List<String> requiredCapabilities, String handlerKey,
                      String description, int displayOrder, List<String> guidanceTemplates) {

        /**
         * Rejects missing values and freezes every collection.
         *
         * @throws NullPointerException if a component is null
         */
        Descriptor {
            Objects.requireNonNull(wireName, "wireName");
            Objects.requireNonNull(inputSchema, "inputSchema");
            Objects.requireNonNull(outputSchema, "outputSchema");
            Objects.requireNonNull(mutabilityClassification, "mutabilityClassification");
            Objects.requireNonNull(handlerKey, "handlerKey");
            Objects.requireNonNull(description, "description");
            inputSchema = freeze(inputSchema);
            outputSchema = freeze(outputSchema);
            requiredCapabilities = List.copyOf(requiredCapabilities);
            guidanceTemplates = List.copyOf(guidanceTemplates);
        }

        /**
         * Returns what the wire compatibility digest covers: everything that changes how a call is made and answered.
         *
         * @return wire fields by key
         */
        private Map<String, Object> wireSemantics() {
            var value = new LinkedHashMap<String, Object>();
            value.put("wireName", wireName);
            value.put("descriptorVersion", DESCRIPTOR_VERSION);
            value.put("inputSchema", inputSchema);
            value.put("outputSchema", outputSchema);
            value.put("stableErrorCodes", STABLE_ERROR_CODES);
            value.put("errorRecoverability", ERROR_RECOVERABILITY);
            value.put("idempotencySemantics", IDEMPOTENCY_SEMANTICS);
            value.put("authorizationRequirements", AUTHORIZATION_REQUIREMENTS);
            value.put("mutabilityClassification", mutabilityClassification);
            value.put("requiredCapabilities", requiredCapabilities);
            value.put("supportedProtocolRange", PROTOCOL_RANGE);
            value.put("handlerKey", handlerKey);
            return value;
        }

        /**
         * Returns what the catalog content digest covers: the wire fields plus descriptions and guidance.
         *
         * @return content fields by key
         */
        private Map<String, Object> contentSemantics() {
            var value = wireSemantics();
            value.put("description", description);
            value.put("documentationMetadata", DOCUMENTATION_METADATA);
            value.put("displayOrder", displayOrder);
            value.put("guidanceTemplates", guidanceTemplates);
            value.put("renderingRules", RENDERING_RULES);
            value.put("behavioralInstructions", BEHAVIORAL_INSTRUCTIONS);
            return value;
        }

        /**
         * Returns what a guidance renderer needs about this tool.
         *
         * @return guidance fields by key
         */
        private Map<String, Object> guidanceSemantics() {
            var value = new LinkedHashMap<String, Object>();
            value.put("wireName", wireName);
            value.put("description", description);
            value.put("guidanceTemplates", guidanceTemplates);
            value.put("renderingRules", RENDERING_RULES);
            value.put("behavioralInstructions", BEHAVIORAL_INSTRUCTIONS);
            return value;
        }

        /**
         * Returns the tool's tools/list entry.
         *
         * @return unmodifiable name, description and input schema
         */
        private Map<String, Object> toolsListEntry() {
            var value = new LinkedHashMap<String, Object>();
            value.put("name", wireName);
            value.put("description", description);
            value.put("inputSchema", inputSchema);
            return Collections.unmodifiableMap(value);
        }
    }

    // endregion
}
