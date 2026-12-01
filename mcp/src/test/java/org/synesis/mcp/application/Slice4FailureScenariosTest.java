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

import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.command.CoordinationCommand;
import org.synesis.coordination.domain.ownership.OwnershipClaim;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.persistence.PredictionEventStore;

import org.synesis.link.identity.IdentityBootstrap;

import org.synesis.workspace.application.agent.session.AgentSessionService;
import org.synesis.workspace.application.agent.session.SessionResolutionRequest;
import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.infrastructure.json.ProviderJson;

/**
 * Verifies fail-closed MCP behavior for bounded failure scenarios.
 */
@SuppressWarnings("TextBlockMigration")
class Slice4FailureScenariosTest {

    // region Fields

    /**
     * The temporary directory that holds the project.
     */
    @TempDir
    Path tempDir;

    /**
     * The Git project both agents work in.
     */
    private Path projectRoot;

    /**
     * The handler of the claude session that requests the capability.
     */
    private McpProtocolHandler requesterHandler;

    /**
     * The handler of the codex session that owns the capability.
     */
    private McpProtocolHandler ownerHandler;

    /**
     * The binding of the requesting session.
     */
    @SuppressWarnings("FieldCanBeLocal")
    private ProviderSessionBindingService.Binding b1;

    /**
     * The binding of the owning session.
     */
    private ProviderSessionBindingService.Binding b2;

    /**
     * The service that created both sessions.
     */
    @SuppressWarnings("FieldCanBeLocal")
    private AgentSessionService sessionService;

    // endregion

    // region Setup

    /**
     * Builds a Git project with both providers installed, a requester and an owner session with tasks and an
     * ownership claim, and an announced lane for each.
     */
    @BeforeEach
    void setUp() throws Exception {
        projectRoot = tempDir.resolve("failure-scenarios-test-" + UUID.randomUUID().toString().substring(0, 8));
        Files.createDirectories(projectRoot);

        git(projectRoot, "init");
        git(projectRoot, "config", "user.name", "Test User");
        git(projectRoot, "config", "user.email", "test@example.com");
        Files.writeString(projectRoot.resolve("README.md"), "# Slice 4 Failure Scenarios Test\n");
        Files.writeString(projectRoot.resolve(".gitignore"), ".synesis/\n");
        git(projectRoot, "add", ".");
        git(projectRoot, "commit", "-m", "Initial commit");

        var projectService = new ProjectApplicationService();
        projectService.init(projectRoot);
        var location = projectService.locate(projectRoot);
        McpProviderTestSupport.install(location, "codex");
        McpProviderTestSupport.install(location, "claude");
        new org.synesis.workspace.application.provider.ProviderManualService().install("codex");
        new org.synesis.workspace.application.provider.ProviderManualService().install("claude");

        git(projectRoot, "add", ".");
        commitIfNeeded(projectRoot);

        location = projectService.locate(projectRoot);
        var bindingService = new ProviderSessionBindingService();

        sessionService = new AgentSessionService();
        sessionService.ensureSession(new SessionResolutionRequest(projectRoot, "claude", "inst-req-1", null, false));
        sessionService.ensureSession(new SessionResolutionRequest(projectRoot, "codex", "inst-owner-1", null, false));

        var bindings1 = bindingService.list(location, "claude");
        if (!bindings1.isEmpty() && bindings1.getLast().worktreePath() != null) {
            bindingService.verifyWorkspaceTrust(location, "claude", bindings1.getLast().sessionId(), Path.of(bindings1.getLast().worktreePath()));
        }
        var bindings2 = bindingService.list(location, "codex");
        if (!bindings2.isEmpty() && bindings2.getLast().worktreePath() != null) {
            bindingService.verifyWorkspaceTrust(location, "codex", bindings2.getLast().sessionId(), Path.of(bindings2.getLast().worktreePath()));
        }

        b1 = bindings1.getLast();
        b2 = bindings2.getLast();

        var identity = new IdentityBootstrap(location.profile().resolve("link")).loadOrCreate().identity();
        var store = new PredictionEventStore(location.root().resolve(".synesis/coordination"), location.projectId());

        var ownerTaskId = UUID.randomUUID();
        org.synesis.coordination.domain.task.CoordinationTask ownerTask = new org.synesis.coordination.domain.task.CoordinationTask(ownerTaskId,
                location.projectId(),
                "Product Query Task",
                "catalog.product-query",
                identity.nodeId(),
                b2.supervisorId(),
                b2.workerId());
        store.append(ownerTaskId,
                PredictionEventType.TASK_CREATED,
                identity.nodeId(),
                CoordinationCommand.create(UUID.randomUUID(), location.projectId(), ownerTaskId, PredictionEventType.TASK_CREATED, identity.nodeId(), ownerTask.encoded(), identity).encoded(),
                identity);

        org.synesis.coordination.domain.task.TaskClaim claim1 = new org.synesis.coordination.domain.task.TaskClaim(ownerTaskId, identity.nodeId(), b2.supervisorId(), b2.workerId());
        store.append(ownerTaskId,
                PredictionEventType.TASK_CLAIMED,
                identity.nodeId(),
                CoordinationCommand.create(UUID.randomUUID(), location.projectId(), ownerTaskId, PredictionEventType.TASK_CLAIMED, identity.nodeId(), claim1.encoded(), identity).encoded(),
                identity);

        var claim2 = new OwnershipClaim(ownerTaskId, "catalog.product-query", identity.nodeId(), b2.supervisorId(), List.of("catalog"), 1L);
        store.append(ownerTaskId,
                PredictionEventType.OWNERSHIP_CLAIMED,
                identity.nodeId(),
                CoordinationCommand.create(UUID.randomUUID(), location.projectId(), ownerTaskId, PredictionEventType.OWNERSHIP_CLAIMED, identity.nodeId(), claim2.encoded(), identity).encoded(),
                identity);

        var reqTaskId = UUID.randomUUID();
        org.synesis.coordination.domain.task.CoordinationTask reqTask = new org.synesis.coordination.domain.task.CoordinationTask(reqTaskId,
                location.projectId(),
                "Product CLI Task",
                "catalog.product-cli",
                identity.nodeId(),
                b1.supervisorId(),
                b1.workerId());
        store.append(reqTaskId,
                PredictionEventType.TASK_CREATED,
                identity.nodeId(),
                CoordinationCommand.create(UUID.randomUUID(), location.projectId(), reqTaskId, PredictionEventType.TASK_CREATED, identity.nodeId(), reqTask.encoded(), identity).encoded(),
                identity);

        org.synesis.coordination.domain.task.TaskClaim claim3 = new org.synesis.coordination.domain.task.TaskClaim(reqTaskId, identity.nodeId(), b1.supervisorId(), b1.workerId());
        store.append(reqTaskId,
                PredictionEventType.TASK_CLAIMED,
                identity.nodeId(),
                CoordinationCommand.create(UUID.randomUUID(), location.projectId(), reqTaskId, PredictionEventType.TASK_CLAIMED, identity.nodeId(), claim3.encoded(), identity).encoded(),
                identity);

        requesterHandler = new McpProtocolHandler(sessionService, projectRoot, "claude", "inst-req-1");
        ownerHandler = new McpProtocolHandler(sessionService, projectRoot, "codex", "inst-owner-1");

        var collaboration = new WorkspaceCollaborationService();
        collaboration.announce(projectRoot, "claude", "inst-req-1", "Implement the product CLI", "Publish the CLI implementation", List.of(ResourceSelector.pathExact("ProductCli.java")));
        collaboration.announce(projectRoot,
                "codex",
                "inst-owner-1",
                "Implement the product query service",
                "Publish the query implementation",
                List.of(ResourceSelector.pathExact("ProductQuery.java"), ResourceSelector.pathExact("NewFeature.java")));

        String initReq = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"rootUri\":\"" + projectRoot.toUri().toString().replace("\\", "/") + "\"}}";
        requesterHandler.handleMessage(initReq);
        ownerHandler.handleMessage(initReq);
    }

    // endregion

    // region Tests

    /**
     * Proves that a requester that completes before the owner's implementation is validated is blocked as an
     * unresolved dependency.
     */
    @Test
    void testCompleteTaskBeforeValidationReturnsBlockedUnresolvedDependency() throws Exception {
        ownerPublishesContract("Return product when found");
        requesterBinds(1);
        var ownerWt = Path.of(b2.worktreePath());
        Files.writeString(ownerWt.resolve("ProductQuery.java"), "public class ProductQuery {}\n");
        git(ownerWt, "add", ".");
        git(ownerWt, "commit", "-m", "Implement ProductQuery");
        Map<String, Object> publication = extractWorkflowArguments(toolCall(ownerHandler, "get_next_action", Map.of("completionRequested", true)));
        publication.put("summary", "Revision 1");
        assertEquals("waiting", extractResponseStatus(toolCall(ownerHandler, "publish_capability_implementation", publication)));

        // Requester attempts completion before validation
        String reqCompJson = "{\n" + "  \"jsonrpc\": \"2.0\",\n" + "  \"id\": 3,\n" + "  \"method\": \"tools/call\",\n" + "  \"params\": {\n" + "    \"name\": \"finish_lane\",\n" + "    \"arguments\": {\n"
                + "      \"summary\": \"Premature completion attempt\"\n" + "    }\n" + "  }\n" + "}";
        String reqCompRes = requesterHandler.handleMessage(reqCompJson);
        assertNotNull(reqCompRes);
        assertEquals("blocked", extractResponseStatus(reqCompRes));
        assertEquals("unresolved_dependency", extractResponseReason(reqCompRes));
    }

    /**
     * Proves that a contract revision is rebound, and that an implementation rejected as revision_required is
     * republished and then accepted without changing the control checkout early.
     */
    @Test
    void testContractRevisionAndValidationRevisionLoop() throws Exception {
        // 1. Owner publishes the contract and the requester binds to it
        ownerPublishesContract("Return product when found");
        String reqHandle = requesterBinds(1);
        assertEquals(b2.baseCommit(), gitOutput(projectRoot, "rev-parse", "HEAD"), "Publishing and binding must not change the control checkout");
        var ownerReadiness = new org.synesis.workspace.application.workspace.WorkspaceReadinessService().assess(new ProjectApplicationService().locate(projectRoot), "codex", "inst-owner-1");
        assertEquals(true, ownerReadiness.ready(), "Owner workspace became stale before the request: " + ownerReadiness.internalReason() + " " + ownerReadiness.response());

        // 2. Owner publishes revision 2; the requester is handed the exact call that binds to it
        ownerPublishesContract("Return product when found", "Return empty when absent");
        String requesterNext = toolCall(requesterHandler, "get_next_action", Map.of());
        @SuppressWarnings("unchecked") Map<String, Object> bindAgain = (Map<String, Object>) extractInnerResult(requesterNext).get("bindAgain");
        assertNotNull(bindAgain, requesterNext);
        @SuppressWarnings("unchecked") String boundAgain = toolCall(requesterHandler, "request_coordination", (Map<String, Object>) bindAgain.get("arguments"));
        assertEquals("ready", extractResponseStatus(boundAgain), boundAgain);
        assertEquals(reqHandle, extractResultField(boundAgain), "binding again keeps the same binding");

        // 3. Owner implements the accepted contract and publishes revision 1
        var ownerWt = Path.of(b2.worktreePath());
        Files.writeString(ownerWt.resolve("ProductQuery.java"), "public class ProductQuery { // v1 }\n");
        git(ownerWt, "add", ".");
        git(ownerWt, "commit", "-m", "Implement ProductQuery v1");

        String firstPublicationReady = ownerHandler.handleMessage("{\"jsonrpc\":\"2.0\",\"id\":36,\"method\":\"tools/call\",\"params\":{\"name\":\"get_next_action\",\"arguments\":{\"completionRequested\":true}}}");
        assertEquals("ready", extractResponseStatus(firstPublicationReady), firstPublicationReady);
        Map<String, Object> firstPublicationArguments = extractWorkflowArguments(firstPublicationReady);
        assertEquals(reqHandle, firstPublicationArguments.get("capabilityRequestHandle"));
        assertNotNull(firstPublicationArguments.get("contractRevision"));
        firstPublicationArguments.put("summary", "Revision 1");
        String pub1Json = "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"publish_capability_implementation\",\"arguments\":" + ProviderJson.write(firstPublicationArguments) + "}}";
        String pub1Res = ownerHandler.handleMessage(pub1Json);
        assertEquals("waiting", extractResponseStatus(pub1Res), pub1Res);
        assertEquals("validation_required", extractResponseReason(pub1Res), pub1Res);
        assertEquals(1, ((Number) extractInnerResult(pub1Res).get("revision")).intValue());
        assertNotNull(extractInnerResult(pub1Res).get("commitSha"));
        assertNotNull(extractInnerResult(pub1Res).get("snapshotId"));
        var firstCommit = String.valueOf(extractInnerResult(pub1Res).get("commitSha"));
        String firstInboxItemId = inspectValidationRevision(reqHandle, 1, "v1", firstCommit);

        // 4. Requester rejects revision 1 (revision_required)
        String valReqJson = "{\n" + "  \"jsonrpc\": \"2.0\",\n" + "  \"id\": 6,\n" + "  \"method\": \"tools/call\",\n" + "  \"params\": {\n" + "    \"name\": \"respond_coordination\",\n" + "    \"arguments\": {\n"
                + "      \"kind\": \"implementation_validation\",\n" + "      \"payload\": {\"inboxItemId\": \"" + firstInboxItemId + "\", \"capabilityRequestHandle\": \"" + reqHandle
                + "\", \"implementationRevision\": 1, \"result\": \"revision_required\", \"contractField\": \"errorSemantics\", \"reason\": \"Missing null check\"}\n" + "    }\n" + "  }\n" + "}";
        String valReqRes = requesterHandler.handleMessage(valReqJson);
        assertNotNull(valReqRes);
        assertEquals("waiting", extractResponseStatus(valReqRes), valReqRes);
        assertEquals("revision_required", extractResponseReason(valReqRes), valReqRes);

        // 5. Owner publishes revision 2
        Files.writeString(ownerWt.resolve("ProductQuery.java"), "public class ProductQuery { // v2 null check }\n");
        git(ownerWt, "add", ".");
        git(ownerWt, "commit", "-m", "Implement ProductQuery v2");

        String secondPublicationReady = ownerHandler.handleMessage("{\"jsonrpc\":\"2.0\",\"id\":37,\"method\":\"tools/call\",\"params\":{\"name\":\"get_next_action\",\"arguments\":{\"completionRequested\":true}}}");
        assertEquals("ready", extractResponseStatus(secondPublicationReady), secondPublicationReady);
        Map<String, Object> secondPublicationArguments = extractWorkflowArguments(secondPublicationReady);
        assertEquals(reqHandle, secondPublicationArguments.get("capabilityRequestHandle"));
        assertEquals(firstPublicationArguments.get("contractRevision"), secondPublicationArguments.get("contractRevision"), "a new implementation revision is made under the same contract revision");
        secondPublicationArguments.put("summary", "Revision 2");
        String pub2Json = "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"publish_capability_implementation\",\"arguments\":" + ProviderJson.write(secondPublicationArguments) + "}}";
        String pub2Res = ownerHandler.handleMessage(pub2Json);
        assertEquals("waiting", extractResponseStatus(pub2Res), pub2Res);
        assertEquals("validation_required", extractResponseReason(pub2Res), pub2Res);
        assertEquals(2, ((Number) extractInnerResult(pub2Res).get("revision")).intValue());
        assertNotNull(extractInnerResult(pub2Res).get("commitSha"));
        assertNotNull(extractInnerResult(pub2Res).get("snapshotId"));
        var secondCommit = String.valueOf(extractInnerResult(pub2Res).get("commitSha"));
        String secondInboxItemId = inspectValidationRevision(reqHandle, 2, "v2 null check", secondCommit);

        // 6. Requester accepts revision 2
        String val2Json = "{\n" + "  \"jsonrpc\": \"2.0\",\n" + "  \"id\": 8,\n" + "  \"method\": \"tools/call\",\n" + "  \"params\": {\n" + "    \"name\": \"respond_coordination\",\n" + "    \"arguments\": {\n"
                + "      \"kind\": \"implementation_validation\",\n" + "      \"payload\": {\"inboxItemId\": \"" + secondInboxItemId + "\", \"capabilityRequestHandle\": \"" + reqHandle
                + "\", \"implementationRevision\": 2, \"result\": \"accepted\"}\n" + "    }\n" + "  }\n" + "}";
        String val2Res = requesterHandler.handleMessage(val2Json);
        assertNotNull(val2Res);
        assertEquals("completed", extractResponseStatus(val2Res), val2Res);
    }

    /**
     * Proves that a dirty control checkout refuses the owner's completion and the caller is told an operator is
     * required, naming the stray file.
     */
    @Test
    void testDirtyControlCheckoutPreventsAdvancement() throws Exception {
        // Owner writes and commits a new file in worktree
        var ownerWt = Path.of(b2.worktreePath());
        Files.writeString(ownerWt.resolve("NewFeature.java"), "public class NewFeature {}\n");
        git(ownerWt, "add", ".");
        git(ownerWt, "commit", "-m", "Add NewFeature");

        // Dirty the control checkout
        Files.writeString(projectRoot.resolve("dirty_file.tmp"), "uncommitted change");

        // Owner completes task
        String ownerCompJson = "{\n" + "  \"jsonrpc\": \"2.0\",\n" + "  \"id\": 2,\n" + "  \"method\": \"tools/call\",\n" + "  \"params\": {\n" + "    \"name\": \"finish_lane\",\n" + "    \"arguments\": {\n"
                + "      \"summary\": \"Complete while control checkout is dirty\"\n" + "    }\n" + "  }\n" + "}";
        String ownerCompRes = ownerHandler.handleMessage(ownerCompJson);
        assertNotNull(ownerCompRes);
        // The checkout refuses the advancement as before. Since ADR-0091 the caller is told who
        // can clear it, where it used to be told only to wait.
        assertEquals("blocked", extractResponseStatus(ownerCompRes), ownerCompRes);
        assertEquals("operator_required", extractResponseReason(ownerCompRes));
        assertTrue(ownerCompRes.contains("dirty_file.tmp"), ownerCompRes);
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
            throw new IllegalStateException("git failed: " + String.join(" ", args));
        }
    }

    /**
     * Runs a Git command and returns its trimmed output, failing when it exits non-zero.
     */
    private static String gitOutput(Path root, String... args) throws Exception {
        String[] command = new String[args.length + 3];
        command[0] = "git";
        command[1] = "-C";
        command[2] = root.toString();
        System.arraycopy(args, 0, command, 3, args.length);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        var output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
        if (process.waitFor() != 0) {
            throw new IllegalStateException("git failed: " + String.join(" ", args));
        }
        return output;
    }

    /**
     * Commits the working tree of the control checkout when it has uncommitted changes.
     */
    private static void commitIfNeeded(Path root) throws Exception {
        Process process = new ProcessBuilder("git", "-C", root.toString(), "status", "--porcelain").redirectErrorStream(true).start();
        var output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        if (process.waitFor() != 0) {
            throw new IllegalStateException("git status failed");
        }
        if (!output.isBlank()) {
            git(root, "commit", "-m", "Commit agent session files");
        }
    }

    /**
     * Reads the capability request handle out of a response, or null when the result has none.
     */
    @SuppressWarnings("unchecked")
    private static String extractResultField(String jsonRpcRes) {
        var map = (Map<String, Object>) ProviderJson.parse(jsonRpcRes);
        var result = (Map<String, Object>) map.get("result");
        var content = (List<Map<String, Object>>) result.get("content");
        var text = (String) content.getFirst().get("text");
        var parsed = (Map<String, Object>) ProviderJson.parse(text);
        var innerResult = (Map<String, Object>) parsed.get("result");
        return innerResult != null ? (String) innerResult.get("capabilityRequestHandle") : null;
    }

    /**
     * Builds the contract the owner publishes for the product query, with the given required behaviour.
     */
    private static Map<String, Object> productQueryContract(String... behavior) {
        Map<String, Object> contract = new java.util.LinkedHashMap<>();
        contract.put("purpose", "Look up a product by id");
        contract.put("inputs", "UUID id");
        contract.put("output", "Optional<Product>");
        contract.put("requiredBehavior", List.of(behavior));
        contract.put("errorSemantics", "Malformed ids are rejected; unknown products return empty");
        contract.put("sideEffects", "none");
        contract.put("invariants", "Does not mutate product records");
        contract.put("compatibility", "Additive changes only");
        contract.put("performance", "One lookup per call");
        contract.put("concurrency", "Concurrent reads are safe");
        contract.put("acceptanceTests", List.of("ProductQueryTest"));
        return contract;
    }

    /**
     * Has the owner publish the product query contract and checks that it completed.
     */
    private void ownerPublishesContract(String... behavior) {
        String published = toolCall(ownerHandler, "request_coordination",
                Map.of("kind", "contract_publish", "payload", Map.of("paths", List.of("ProductQuery.java"), "contract", productQueryContract(behavior))));
        assertEquals("completed", extractResponseStatus(published), published);
    }

    /**
     * Has the requester bind to the given contract revision and returns the capability request handle.
     */
    private String requesterBinds(long revision) {
        String bound = toolCall(requesterHandler, "request_coordination",
                Map.of("kind", "contract_bind", "payload", Map.of("capability", "catalog.product-query", "ownerPath", "ProductQuery.java", "revision", revision)));
        String handle = extractResultField(bound);
        assertNotNull(handle, bound);
        return handle;
    }

    /**
     * Reads the arguments of the workflow action out of a response.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractWorkflowArguments(String jsonRpcRes) {
        Map<String, Object> innerResult = extractInnerResult(jsonRpcRes);
        var workflow = (Map<String, Object>) innerResult.get("workflow");
        return (Map<String, Object>) workflow.get("arguments");
    }

    /**
     * Unwraps the JSON a tool returned as the text content of a response frame.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractInnerResponse(String jsonRpcRes) {
        var map = (Map<String, Object>) ProviderJson.parse(jsonRpcRes);
        var result = (Map<String, Object>) map.get("result");
        var content = (List<Map<String, Object>>) result.get("content");
        var text = (String) content.getFirst().get("text");
        return (Map<String, Object>) ProviderJson.parse(text);
    }

    /**
     * Reads the {@code result} object out of a response frame.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractInnerResult(String jsonRpcRes) {
        return (Map<String, Object>) extractInnerResponse(jsonRpcRes).get("result");
    }

    /**
     * Reads the workflow object out of a response frame.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> workflow(String jsonRpcResponse) {
        return (Map<String, Object>) extractInnerResult(jsonRpcResponse).get("workflow");
    }

    /**
     * Calls an MCP tool on the handler and returns the raw response frame.
     */
    private String toolCall(McpProtocolHandler handler, String name, Map<String, Object> arguments) {
        return handler.handleMessage(ProviderJson.write(Map.of("jsonrpc",
                "2.0",
                "id",
                UUID.randomUUID().toString(),
                "method",
                "tools/call",
                "params",
                Map.of("name", name, "arguments", arguments))));
    }

    /**
     * Has the requester open the validation of one implementation revision, reads the file and runs a command in its
     * snapshot, and returns the inbox item to answer.
     */
    private String inspectValidationRevision(String requestHandle, int revision, String expectedSource, String expectedCommit) {
        String next = toolCall(requesterHandler, "get_next_action", Map.of());
        assertEquals("ready", extractResponseStatus(next), next);
        Map<String, Object> workflow = workflow(next);
        assertEquals("respond_coordination", workflow.get("recommendedTool"), next);
        Map<String, Object> arguments = extractWorkflowArguments(next);
        @SuppressWarnings("unchecked") Map<String, Object> payload = (Map<String, Object>) arguments.get("payload");
        assertEquals("inspect", payload.get("result"), next);
        assertEquals(requestHandle, payload.get("capabilityRequestHandle"), next);
        assertEquals(revision, ((Number) payload.get("implementationRevision")).intValue(), next);

        String opened = toolCall(requesterHandler, "respond_coordination", arguments);
        assertEquals("ready", extractResponseStatus(opened), opened);

        Map<String, Object> readArguments = Map.of("path", "ProductQuery.java",
                "capabilityRequestHandle", requestHandle,
                "implementationRevision", revision);
        String read = toolCall(requesterHandler, "read_file", readArguments);
        assertEquals("completed", extractResponseStatus(read), read);
        Map<String, Object> file = extractInnerResult(read);
        assertEquals("capability_validation_snapshot", file.get("workspace"), read);
        assertEquals(requestHandle, file.get("capabilityRequestHandle"), read);
        assertTrue(((String) file.get("content")).contains(expectedSource), read);

        String checked = toolCall(requesterHandler,
                "run_command",
                Map.of("argv", List.of("git", "rev-parse", "HEAD"),
                        "capabilityRequestHandle", requestHandle,
                        "implementationRevision", revision));
        assertEquals("completed", extractResponseStatus(checked), checked);
        Map<String, Object> commandResult = extractInnerResult(checked);
        assertEquals("capability_validation_snapshot", commandResult.get("workspace"), checked);
        assertEquals(expectedCommit, String.valueOf(commandResult.get("stdout")).trim(), checked);
        assertFalse(read.contains(projectRoot.toString().replace('\\', '/')), read);
        assertFalse(checked.contains(projectRoot.toString().replace('\\', '/')), checked);
        return String.valueOf(payload.get("inboxItemId"));
    }

    /**
     * Reads the status out of a response frame.
     */
    @SuppressWarnings("unchecked")
    private static String extractResponseStatus(String jsonRpcRes) {
        var map = (Map<String, Object>) ProviderJson.parse(jsonRpcRes);
        var result = (Map<String, Object>) map.get("result");
        var content = (List<Map<String, Object>>) result.get("content");
        var text = (String) content.getFirst().get("text");
        var parsed = (Map<String, Object>) ProviderJson.parse(text);
        return (String) parsed.get("status");
    }

    /**
     * Reads the reason out of a response frame.
     */
    @SuppressWarnings("unchecked")
    private static String extractResponseReason(String jsonRpcRes) {
        var map = (Map<String, Object>) ProviderJson.parse(jsonRpcRes);
        var result = (Map<String, Object>) map.get("result");
        var content = (List<Map<String, Object>>) result.get("content");
        var text = (String) content.getFirst().get("text");
        var parsed = (Map<String, Object>) ProviderJson.parse(text);
        return (String) parsed.get("reason");
    }

    // endregion
}
