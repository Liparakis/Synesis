package org.synesis.mcp.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;

import org.synesis.coordination.domain.command.CoordinationCommand;
import org.synesis.coordination.domain.ownership.OwnershipClaim;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.persistence.PredictionEventStore;

import org.synesis.link.identity.IdentityBootstrap;

import org.synesis.workspace.application.agent.session.AgentSessionService;
import org.synesis.workspace.application.agent.session.SessionResolutionRequest;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.infrastructure.json.ProviderJson;

/**
 * Exercises Stage 2B MCP request and response boundaries.
 */
@SuppressWarnings("TextBlockMigration")
class McpStage2BSlice1Test {

    // region Fields

    /**
     * The temporary directory that holds the project.
     */
    @TempDir
    Path tempDir;

    /**
     * The Git project the handler serves.
     */
    private Path projectRoot;

    /**
     * The protocol handler for the claude session created in {@link #setUp()}.
     */
    private McpProtocolHandler handler;

    // endregion

    // region Setup

    /**
     * Builds a Git project with both providers installed, a claude session, and a task created, claimed and owned in
     * the coordination log.
     */
    @BeforeEach
    void setUp() throws Exception {
        projectRoot = tempDir.resolve("mcp-slice1-test");
        Files.createDirectories(projectRoot);

        git(projectRoot, "init");
        git(projectRoot, "config", "user.name", "Test User");
        git(projectRoot, "config", "user.email", "test@example.com");
        Files.writeString(projectRoot.resolve("README.md"), "# MCP Test\n");
        git(projectRoot, "add", ".");
        git(projectRoot, "commit", "-m", "Initial commit");

        var projectService = new ProjectApplicationService();
        projectService.init(projectRoot);
        var location = projectService.locate(projectRoot);
        McpProviderTestSupport.install(location, "codex");
        McpProviderTestSupport.install(location, "claude");
        new org.synesis.workspace.application.provider.ProviderManualService().install("codex");
        new org.synesis.workspace.application.provider.ProviderManualService().install("claude");

        var sessionService = new AgentSessionService();
        sessionService.ensureSession(new SessionResolutionRequest(projectRoot, "claude", "inst-mcp-1", null, false));

        location = projectService.locate(projectRoot);
        var bindingService = new ProviderSessionBindingService();
        var bindings = bindingService.list(location, "claude");
        if (!bindings.isEmpty() && bindings.getLast().worktreePath() != null) {
            bindingService.verifyWorkspaceTrust(location, "claude", bindings.getLast().sessionId(), Path.of(bindings.getLast().worktreePath()));
        }

        var identity = new IdentityBootstrap(location.profile().resolve("link")).loadOrCreate().identity();
        var store = new PredictionEventStore(location.root().resolve(".synesis/coordination"), location.projectId());
        var taskId = UUID.randomUUID();
        org.synesis.coordination.domain.task.CoordinationTask task = new org.synesis.coordination.domain.task.CoordinationTask(taskId,
                location.projectId(),
                "Product Query Task",
                "catalog.product-query",
                identity.nodeId(),
                "supervisor-1",
                "worker-1");
        CoordinationCommand cmd1 = CoordinationCommand.create(UUID.randomUUID(), location.projectId(), taskId, PredictionEventType.TASK_CREATED, identity.nodeId(), task.encoded(), identity);
        store.append(taskId, PredictionEventType.TASK_CREATED, identity.nodeId(), cmd1.encoded(), identity);

        org.synesis.coordination.domain.task.TaskClaim claim1 = new org.synesis.coordination.domain.task.TaskClaim(taskId, identity.nodeId(), "supervisor-1", "worker-1");
        CoordinationCommand cmd2 = CoordinationCommand.create(UUID.randomUUID(), location.projectId(), taskId, PredictionEventType.TASK_CLAIMED, identity.nodeId(), claim1.encoded(), identity);
        store.append(taskId, PredictionEventType.TASK_CLAIMED, identity.nodeId(), cmd2.encoded(), identity);

        var claim2 = new OwnershipClaim(taskId, "catalog.product-query", identity.nodeId(), "supervisor-1", List.of("catalog"), 1L);
        CoordinationCommand cmd3 = CoordinationCommand.create(UUID.randomUUID(), location.projectId(), taskId, PredictionEventType.OWNERSHIP_CLAIMED, identity.nodeId(), claim2.encoded(), identity);
        store.append(taskId, PredictionEventType.OWNERSHIP_CLAIMED, identity.nodeId(), cmd3.encoded(), identity);

        handler = new McpProtocolHandler(sessionService, projectRoot, "claude", "inst-mcp-1");
    }

    // endregion

    // region Tests

    /**
     * Proves that tools/list advertises the eleven tools in order and describes the publish tool's strict input
     * schema.
     */
    @Test
    void toolsListContainsTenTools() {
        String req = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}";
        String res = handler.handleMessage(req);
        assertNotNull(res);

        @SuppressWarnings("unchecked") Map<String, Object> map = (Map<String, Object>) ProviderJson.parse(res);
        @SuppressWarnings("unchecked") Map<String, Object> result = (Map<String, Object>) map.get("result");
        @SuppressWarnings("unchecked") List<Map<String, Object>> tools = (List<Map<String, Object>>) result.get("tools");

        assertEquals(11, tools.size());
        assertEquals("ensure_session", tools.get(0).get("name"));
        assertEquals("read_file", tools.get(1).get("name"));
        assertEquals("apply_patch", tools.get(2).get("name"));
        assertEquals("run_command", tools.get(3).get("name"));
        assertEquals("get_next_action", tools.get(4).get("name"));
        assertEquals("request_coordination", tools.get(5).get("name"));
        assertEquals("respond_coordination", tools.get(6).get("name"));
        assertEquals("publish_capability_implementation", tools.get(7).get("name"));
        @SuppressWarnings("unchecked") Map<String, Object> publicationSchema = (Map<String, Object>) tools.get(7).get("inputSchema");
        assertEquals(List.of("capabilityRequestHandle", "contractRevision", "intentId", "claimEpoch", "expectedTreeHash"), publicationSchema.get("required"));
        @SuppressWarnings("unchecked") Map<String, Object> publicationProperties = (Map<String, Object>) publicationSchema.get("properties");
        assertEquals("integer", ((Map<?, ?>) publicationProperties.get("contractRevision")).get("type"));
        assertEquals("uuid", ((Map<?, ?>) publicationProperties.get("intentId")).get("format"));
        assertEquals("integer", ((Map<?, ?>) publicationProperties.get("claimEpoch")).get("type"));
        assertTrue(((Map<?, ?>) publicationProperties.get("expectedTreeHash")).get("pattern").toString().contains("[0-9a-f]"));
        assertEquals("finish_lane", tools.get(8).get("name"));
        assertEquals("cancel_lane", tools.get(9).get("name"));
    }

    /**
     * Proves that a contract_publish call answers with a contract ID and neither leaks the project path nor exposes
     * an event ID.
     */
    @Test
    void contractPublishCallReturnsConciseResponseWithoutPathLeak() {
        String ensure = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"ensure_session\",\"arguments\":{\"task\":{\"goal\":\"query\",\"acceptance\":\"published\","
                + "\"claims\":[{\"kind\":\"path_exact\",\"path\":\"ProductQuery.java\"}]}}}}";
        assertTrue(handler.handleMessage(ensure).contains("ready"));
        String callJson = "{\n" + "  \"jsonrpc\": \"2.0\",\n" + "  \"id\": 2,\n" + "  \"method\": \"tools/call\",\n" + "  \"params\": {\n" + "    \"name\": \"request_coordination\",\n" + "    \"arguments\": {\n"
                + "      \"kind\": \"contract_publish\",\n" + "      \"payload\": {\n" + "      \"paths\": [\"ProductQuery.java\"],\n" + "      \"contract\": {\n" + "        \"purpose\": \"Look up a product by id\",\n" + "        \"inputs\": \"UUID productId\",\n"
                + "        \"output\": \"Optional<Product>\",\n" + "        \"requiredBehavior\": [\"Return exact matching product\"],\n" + "        \"errorSemantics\": \"Malformed ids are rejected; unknown products return empty\",\n" + "        \"sideEffects\": \"none\",\n" + "        \"invariants\": \"Does not mutate product records\",\n" + "        \"compatibility\": \"Additive changes only\",\n" + "        \"performance\": \"One lookup per call\",\n" + "        \"concurrency\": \"Concurrent reads are safe\",\n" + "        \"acceptanceTests\": [\"existing product returned\"]\n" + "      }\n"
                + "      }\n" + "    }\n" + "  }\n" + "}";

        String res = handler.handleMessage(callJson);
        assertNotNull(res);
        assertTrue(res.contains("contractId"), res);
        assertFalse(res.contains(projectRoot.toString().replace('\\', '/')));
        assertFalse(res.contains("eventId"));
    }

    /**
     * Proves that a retired tool name is unknown and a coordination request without a kind and payload is refused.
     */
    @Test
    void lifecycleRejectsLegacyNamesAndNonDiscriminatedCoordinationPayloads() {
        String legacy = handler.handleMessage("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"complete_task\",\"arguments\":{}}}");
        assertTrue(legacy.contains("Unknown tool"));
        String nonDiscriminated = handler.handleMessage("{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"tools/call\",\"params\":{\"name\":\"request_coordination\",\"arguments\":{\"capability\":\"x\"}}}");
        assertTrue(nonDiscriminated.contains("COORDINATION_SCHEMA_REQUIRES_KIND_AND_PAYLOAD"));
    }

    // endregion

    // region Helpers

    /**
     * Runs a Git command in the given directory and fails when it exits non-zero.
     */
    private static void git(Path root, String... args) throws Exception {
        String[] cmd = new String[args.length + 3];
        cmd[0] = "git";
        cmd[1] = "-C";
        cmd[2] = root.toString();
        System.arraycopy(args, 0, cmd, 3, args.length);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        if (p.waitFor() != 0) {
            throw new IllegalStateException("git failed");
        }
    }

    // endregion
}
