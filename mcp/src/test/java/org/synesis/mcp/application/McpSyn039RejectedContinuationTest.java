package org.synesis.mcp.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;

import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.domain.task.TaskCompletionState;
import org.synesis.coordination.persistence.PredictionEventStore;

import org.synesis.workspace.application.agent.session.AgentSessionService;
import org.synesis.workspace.application.agent.session.SessionResolutionRequest;
import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.provider.ProviderManualService;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.infrastructure.filesystem.TextFileDocument;
import org.synesis.workspace.infrastructure.json.ProviderJson;

/**
 * Exercises the reviewed immutable-snapshot continuation through the MCP boundary.
 */
@SuppressWarnings("TextBlockMigration")
final class McpSyn039RejectedContinuationTest {

    // region Tests

    /**
     * Proves that a continuation request without a pre-issued grant is not refused for the missing grant but for the
     * unknown source.
     */
    @Test
    void continuationRequestMayOmitPreIssuedGrant(@TempDir Path temp) throws Exception {
        Path project = temp.resolve("continuation-request");
        Files.createDirectories(project);
        git(project, "init");
        git(project, "config", "user.name", "Continuation Test");
        git(project, "config", "user.email", "continuation@example.test");
        Files.writeString(project.resolve("README.md"), "# continuation\n");
        git(project, "add", ".");
        git(project, "commit", "-m", "baseline");

        ProjectLocation location = new ProjectApplicationService().init(project).location();
        McpProviderTestSupport.install(location, "codex");
        new ProviderManualService().install("codex");
        var sessions = new AgentSessionService();
        sessions.ensureSession(new SessionResolutionRequest(project, "codex", "continuation-requester", null, false));
        var bindings = new ProviderSessionBindingService();
        var binding = bindings.find(location, "codex", "continuation-requester").orElseThrow();
        bindings.verifyWorkspaceTrust(location, "codex", binding.sessionId(), Path.of(binding.worktreePath()));
        var handler = new McpProtocolHandler(sessions, project, "codex", "continuation-requester");

        String response = handler.handleMessage(toolCall("request_coordination", ProviderJson.write(Map.of("kind", "continuation", "payload", Map.of("intentId", UUID.randomUUID().toString(), "claimEpoch", 1L)))));
        assertFalse(response.contains("COORDINATION_FIELD_REQUIRED:grantId"), response);
        assertTrue(response.contains("CONTINUATION_SOURCE_NOT_FOUND"), response);
    }

    /**
     * Proves that a rejected snapshot is corrected by a fresh reviewable snapshot under a new grant, a stale grant
     * is refused for it, and only the accepted correction integrates.
     */
    @Test
    void rejectedSnapshotCreatesFreshReviewableCorrectionAndOnlyAcceptedCorrectionIntegrates(@TempDir Path temp) throws Exception {
        Path project = temp.resolve("syn039-rejected-continuation");
        Files.createDirectories(project);
        git(project, "init");
        git(project, "config", "user.name", "SYN-039 Test");
        git(project, "config", "user.email", "syn039@example.test");
        Files.writeString(project.resolve("todo.py"), "def add_todo(items, item):\n    return [*items, item]\n");
        git(project, "add", ".");
        git(project, "commit", "-m", "baseline");

        var projectService = new ProjectApplicationService();
        ProjectLocation location = projectService.init(project).location();
        McpProviderTestSupport.install(location, "codex");
        new ProviderManualService().install("codex");
        var sessions = new AgentSessionService();
        sessions.ensureSession(new SessionResolutionRequest(project, "codex", "syn039-owner", null, false));
        sessions.ensureSession(new SessionResolutionRequest(project, "codex", "syn039-reviewer", null, false));
        var bindings = new ProviderSessionBindingService();
        for (var binding : bindings.list(location, "codex")) {
            if (binding.worktreePath() != null) {
                bindings.verifyWorkspaceTrust(location, "codex", binding.sessionId(), Path.of(binding.worktreePath()));
            }
        }
        var ownerBinding = bindings.find(location, "codex", "syn039-owner").orElseThrow();
        var ownerWorktree = Path.of(ownerBinding.worktreePath());

        var collaboration = new WorkspaceCollaborationService();
        var claim = collaboration.announce(project, "codex", "syn039-owner", "Implement Todo", "Todo completion must reject invalid indexes", List.of(ResourceSelector.pathExact("todo.py")));
        UUID groupId = claim.intent().workGroupId();
        UUID intentId = claim.intent().intentId();
        var reviewerClaim = collaboration.announce(project,
                "codex",
                "syn039-reviewer",
                "Review Todo",
                "Review the immutable Todo snapshot",
                List.of(ResourceSelector.pathExact("test_todo.py")),
                groupId,
                org.synesis.coordination.domain.collaboration.WorkIntent.Role.REVIEWER,
                List.of(ResourceSelector.pathExact("todo.py")));
        assertTrue(reviewerClaim.acquired());
        var owner = new McpProtocolHandler(sessions, project, "codex", "syn039-owner");
        var reviewer = new McpProtocolHandler(sessions, project, "codex", "syn039-reviewer");

        Map<String, Object> reviewerAdmission = innerResult(reviewer.handleMessage(toolCall("get_next_action", "{}")));
        Map<String, Object> admissionResult = map(reviewerAdmission.get("result"));
        Map<String, Object> admissionWorkflow = map(admissionResult.get("workflow"));
        Map<String, Object> admissionArguments = map(admissionWorkflow.get("arguments"));
        assertEquals("request_coordination", admissionWorkflow.get("recommendedTool"));
        String requestJson = reviewer.handleMessage(toolCall("request_coordination", ProviderJson.write(admissionArguments)));
        String requestId = nestedField(requestJson);
        assertNotNull(requestId, requestJson);

        Map<String, Object> ownerRequest = innerResult(owner.handleMessage(toolCall("get_next_action", "{}")));
        Map<String, Object> ownerRequestResult = map(ownerRequest.get("result"));
        Map<String, Object> ownerResponseArguments = map(map(ownerRequestResult.get("workflow")).get("arguments"));
        assertEquals(requestId, map(ownerResponseArguments.get("payload")).get("coordinationRequest"));
        owner.handleMessage(toolCall("respond_coordination", ProviderJson.write(ownerResponseArguments)));

        Map<String, Object> reviewerStatus = collaborationStatus(reviewer);
        Map<String, Object> grantOne = grants(reviewerStatus).getFirst();
        reviewer.handleMessage(toolCall("request_coordination",
                ProviderJson.write(Map.of("kind",
                        "work_group_join",
                        "payload",
                        Map.of("workGroupId",
                                groupId.toString(),
                                "grantId",
                                grantOne.get("grantId"),
                                "intentId",
                                intentId.toString(),
                                "claimEpoch",
                                grantOne.get("claimEpoch"),
                                "targetParticipant",
                                grantOne.get("targetParticipant"))))));

        Files.writeString(ownerWorktree.resolve("todo.py"), "def add_todo(items, item):\n    return [*items, item]\n\n" + "def complete_todo(items, index):\n    return items[:index] + items[index + 1:]\n");
        Map<String, Object> publication = innerResult(owner.handleMessage(toolCall("get_next_action", "{\"completionRequested\":true}")));
        Map<String, Object> publicationResult = map(publication.get("result"));
        Map<String, Object> finishArguments = map(map(publicationResult.get("workflow")).get("arguments"));
        Map<String, Object> firstCompletion = innerResult(owner.handleMessage(toolCall("finish_lane", ProviderJson.write(finishArguments))));
        Map<String, Object> firstCompletionResult = map(firstCompletion.get("result"));
        assertEquals("waiting", firstCompletion.get("status"), firstCompletion.toString());
        assertEquals("REVIEW_PENDING", firstCompletionResult.get("snapshotState"), firstCompletion.toString());

        PredictionEventStore store = store(project);
        var firstSnapshot = store.taskCompletionProjection().allSnapshots().getFirst();
        assertTrue(firstSnapshot.reviewRequired());
        assertEquals(TaskCompletionState.REVIEW_PENDING, store.taskCompletionProjection().snapshotState(firstSnapshot.snapshotId()).orElseThrow());
        Map<String, Object> firstReplay = innerResult(owner.handleMessage(toolCall("finish_lane", ProviderJson.write(finishArguments))));
        assertEquals("retry_required", firstReplay.get("status"), firstReplay.toString());
        assertEquals("task_not_ready", firstReplay.get("reason"), firstReplay.toString());
        assertEquals("SNAPSHOT_COMPLETION_EVIDENCE_STALE", map(firstReplay.get("result")).get("reason"), firstReplay.toString());
        Map<String, Object> replayWorkflow = map(map(firstReplay.get("result")).get("workflow"));
        assertEquals("get_next_action", replayWorkflow.get("recommendedTool"));
        assertEquals(Map.of("completionRequested", true), replayWorkflow.get("arguments"));
        store = store(project);
        assertEquals(1, store.taskCompletionProjection().allSnapshots().size());
        assertTrue(store.collaborationProjection().intent(intentId).isPresent());
        assertEquals(1L, store.collaborationProjection().intent(intentId).orElseThrow().version());
        assertFalse(store.events().stream().anyMatch(event -> event.type() == PredictionEventType.TASK_INTEGRATED));
        assertFalse(store.events().stream().anyMatch(event -> event.type() == PredictionEventType.WORK_INTENT_RELEASED));
        assertEquals("BOUND", bindings.find(location, "codex", "syn039-owner").orElseThrow().status());

        Map<String, Object> reviewAction = innerResult(reviewer.handleMessage(toolCall("get_next_action", "{}")));
        Map<String, Object> reviewResult = map(reviewAction.get("result"));
        Map<String, Object> rejectedPayload = new LinkedHashMap<>(map(reviewResult.get("nextProtocolPayload")));
        rejectedPayload.put("result", "rejected");
        rejectedPayload.put("reason", "invalid indexes do not raise IndexError");
        reviewer.handleMessage(toolCall("respond_coordination", ProviderJson.write(Map.of("kind", "review_validation", "payload", rejectedPayload))));

        store = store(project);
        var rejectedIntent = store.collaborationProjection().intent(intentId).orElseThrow();
        assertEquals(2L, rejectedIntent.version());
        assertEquals(claim.intent().authorityLineageId(), rejectedIntent.authorityLineageId());
        assertEquals(TaskCompletionState.REVIEW_REJECTED, store.taskCompletionProjection().snapshotState(firstSnapshot.snapshotId()).orElseThrow());
        assertEquals("ACTIVE", store.collaborationProjection().participantState(claim.intent().participant()).orElseThrow().name());

        Map<String, Object> correction = innerResult(owner.handleMessage(toolCall("get_next_action", "{}")));
        Map<String, Object> correctionResult = map(correction.get("result"));
        Map<String, Object> correctionWorkflow = map(correctionResult.get("workflow"));
        assertEquals("ready", correction.get("status"), correction.toString());
        assertEquals("revision_required", correction.get("reason"), correction.toString());
        assertEquals("IMPLEMENT", correctionWorkflow.get("type"), correction.toString());
        assertEquals(firstSnapshot.snapshotId(), correctionResult.get("latestRejectedSnapshotId"));
        assertFalse(correctionWorkflow.containsKey("recommendedTool"));
        Map<String, Object> askedToFinish = innerResult(owner.handleMessage(toolCall("get_next_action", "{\"completionRequested\":true}")));
        assertEquals("revision_required", askedToFinish.get("reason"), "a reviewer's rejection asks for a change: unchanged files are not offered again; " + askedToFinish);

        Map<String, Object> secondAdmission = innerResult(reviewer.handleMessage(toolCall("get_next_action", "{}")));
        Map<String, Object> secondAdmissionArgs = map(map(map(secondAdmission.get("result")).get("workflow")).get("arguments"));
        String secondRequestJson = reviewer.handleMessage(toolCall("request_coordination", ProviderJson.write(secondAdmissionArgs)));
        String secondRequestId = nestedField(secondRequestJson);
        assertNotEquals(requestId, secondRequestId);

        Map<String, Object> secondOwnerRequest = innerResult(owner.handleMessage(toolCall("get_next_action", "{}")));
        Map<String, Object> secondOwnerResponse = map(map(map(secondOwnerRequest.get("result")).get("workflow")).get("arguments"));
        owner.handleMessage(toolCall("respond_coordination", ProviderJson.write(secondOwnerResponse)));
        Map<String, Object> secondStatus = collaborationStatus(reviewer);
        assertFalse(grants(secondStatus).isEmpty(), secondStatus.toString());
        reviewerStatus = secondStatus;
        Map<String, Object> grantTwo = grants(reviewerStatus).stream().filter(grant -> ((Number) grant.get("claimEpoch")).longValue() == 2L).findFirst().orElseThrow(() -> new AssertionError(secondStatus.toString()));
        assertNotEquals(grantOne.get("grantId"), grantTwo.get("grantId"));
        reviewer.handleMessage(toolCall("request_coordination",
                ProviderJson.write(Map.of("kind",
                        "work_group_join",
                        "payload",
                        Map.of("workGroupId",
                                groupId.toString(),
                                "grantId",
                                grantTwo.get("grantId"),
                                "intentId",
                                intentId.toString(),
                                "claimEpoch",
                                grantTwo.get("claimEpoch"),
                                "targetParticipant",
                                grantTwo.get("targetParticipant"))))));

        // The reviewer's next request is admitted and its grant consumed. The implementer is still
        // told that its first snapshot was rejected, and why: one left without ever learning it.
        Map<String, Object> afterAdmission = map(innerResult(owner.handleMessage(toolCall("get_next_action", "{}"))).get("result"));
        assertEquals("invalid indexes do not raise IndexError", map(map(afterAdmission.get("rejectedSnapshot")).get("reviewDecision")).get("reason"), afterAdmission.toString());

        String rejectedImplementation = "def complete_todo(items, index):\n" + "    return items[:index] + items[index + 1:]\n";
        String correctedImplementation = "def complete_todo(items, index):\n" + "    if index < 0 or index >= len(items):\n" + "        raise IndexError(index)\n" + "    return items[:index] + items[index + 1:]\n";
        String currentRevision = TextFileDocument.decode(Files.readAllBytes(ownerWorktree.resolve("todo.py"))).revision();
        Map<String, Object> correctionArguments = Map.of("path",
                "todo.py",
                "expectedHash",
                currentRevision,
                "edits",
                List.of(Map.of("find", rejectedImplementation, "replace", correctedImplementation, "expectedOccurrences", 1)));
        Map<String, Object> correctionResponse = innerResult(owner.handleMessage(toolCall("apply_patch", ProviderJson.write(correctionArguments))));
        assertEquals("completed", correctionResponse.get("status"), correctionResponse.toString());
        assertTrue(Files.readString(ownerWorktree.resolve("todo.py")).contains("raise IndexError(index)"));
        Map<String, Object> secondPublication = innerResult(owner.handleMessage(toolCall("get_next_action", "{\"completionRequested\":true}")));
        Map<String, Object> secondPublicationResult = map(secondPublication.get("result"));
        Map<String, Object> secondFinish = map(map(secondPublicationResult.get("workflow")).get("arguments"));
        assertEquals(2L, ((Number) secondFinish.get("claimEpoch")).longValue());
        PredictionEventStore beforeSecondFinish = store(project);
        assertEquals(beforeSecondFinish.headSequence(), ((Number) secondFinish.get("expectedRevision")).longValue(), secondFinish.toString());
        assertEquals(beforeSecondFinish.workGroupProjection().group(groupId).orElseThrow().version(), ((Number) secondFinish.get("workGroupVersion")).longValue(), secondFinish.toString());
        var beforeIntent = beforeSecondFinish.collaborationProjection().intent(intentId).orElseThrow();
        assertEquals(intentId.toString(), secondFinish.get("intentId"), secondFinish.toString());
        assertEquals(groupId.toString(), secondFinish.get("workGroupId"), secondFinish.toString());
        assertEquals(beforeIntent.participant(), secondFinish.get("participant"), secondFinish.toString());
        assertEquals("ANNOUNCED", beforeIntent.status().name(), beforeIntent.toString());
        Map<String, Object> secondCompletion = innerResult(owner.handleMessage(toolCall("finish_lane", ProviderJson.write(secondFinish))));
        Map<String, Object> secondCompletionResult = map(secondCompletion.get("result"));
        assertEquals("waiting", secondCompletion.get("status"), secondCompletion.toString());
        assertEquals("REVIEW_PENDING", secondCompletionResult.get("snapshotState"), secondCompletion.toString());

        store = store(project);
        var secondSnapshot = store.taskCompletionProjection().allSnapshots().stream().filter(snapshot -> snapshot.provenance().claimEpoch() == 2L).findFirst().orElseThrow();
        assertNotEquals(firstSnapshot.snapshotId(), secondSnapshot.snapshotId());
        assertEquals(firstSnapshot.commitSha(), store.taskCompletionProjection().findSnapshotById(firstSnapshot.snapshotId()).orElseThrow().commitSha());
        assertEquals(TaskCompletionState.REVIEW_REJECTED, store.taskCompletionProjection().snapshotState(firstSnapshot.snapshotId()).orElseThrow());
        assertEquals(TaskCompletionState.REVIEW_PENDING, store.taskCompletionProjection().snapshotState(secondSnapshot.snapshotId()).orElseThrow());

        Map<String, Object> staleGrantPayload = new LinkedHashMap<>();
        staleGrantPayload.put("grantId", grantOne.get("grantId"));
        staleGrantPayload.put("snapshotId", secondSnapshot.snapshotId());
        staleGrantPayload.put("intentId", intentId.toString());
        staleGrantPayload.put("claimEpoch", 1L);
        staleGrantPayload.put("result", "accepted");
        String staleGrant = reviewer.handleMessage(toolCall("respond_coordination", ProviderJson.write(Map.of("kind", "review_validation", "payload", staleGrantPayload))));
        assertTrue(staleGrant.contains("REVIEW_SNAPSHOT"), staleGrant);

        Map<String, Object> secondReview = innerResult(reviewer.handleMessage(toolCall("get_next_action", "{}")));
        Map<String, Object> secondReviewResult = map(secondReview.get("result"));
        assertEquals("review_decision", secondReviewResult.get("nextProtocolAction"), secondReview.toString());
        Map<String, Object> acceptedPayload = new LinkedHashMap<>(map(secondReviewResult.get("nextProtocolPayload")));
        acceptedPayload.put("result", "accepted");
        String acceptedReview = reviewer.handleMessage(toolCall("respond_coordination", ProviderJson.write(Map.of("kind", "review_validation", "payload", acceptedPayload))));
        Map<String, Object> acceptedReviewResult = innerResult(acceptedReview);
        assertEquals("completed", acceptedReviewResult.get("status"), acceptedReviewResult.toString());
        collaboration.release(project, "codex", "syn039-reviewer");
        bindings.complete(location, "codex", "syn039-reviewer");
        store = store(project);
        assertEquals(TaskCompletionState.REVIEW_ACCEPTED, store.taskCompletionProjection().snapshotState(secondSnapshot.snapshotId()).orElseThrow(), store.events().toString());
        assertEquals("ACCEPTED", store.workGroupProjection().reviewValidationForSnapshot(secondSnapshot.snapshotId()).orElseThrow().result(), store.events().toString());
        Map<String, Object> terminal = innerResult(owner.handleMessage(toolCall("get_next_action", "{}")));
        assertEquals("completed", terminal.get("status"), terminal.toString());
        store = store(project);
        assertEquals(TaskCompletionState.INTEGRATED, store.taskCompletionProjection().snapshotState(secondSnapshot.snapshotId()).orElseThrow());
        assertTrue(store.collaborationProjection().activeIntents().isEmpty());
        assertEquals("COMPLETED", store.workGroupProjection().group(groupId).orElseThrow().status().name());
        assertEquals("COMPLETED", store.collaborationProjection().participantState(claim.intent().participant()).orElseThrow().name());
        assertEquals("COMPLETED", bindings.find(location, "codex", "syn039-owner").orElseThrow().status());

        long integratedSequence = sequenceOf(store, secondSnapshot.snapshotId());
        long releasedSequence = store.events().stream().filter(event -> event.type() == PredictionEventType.WORK_INTENT_RELEASED).mapToLong(PredictionEvent::sequence).max().orElseThrow();
        assertTrue(integratedSequence < releasedSequence);
    }

    // endregion

    // region Helpers

    /**
     * Opens the project's coordination event store, replaying its log.
     */
    private static PredictionEventStore store(Path project) throws Exception {
        ProjectLocation location = new ProjectApplicationService().locate(project);
        return new PredictionEventStore(location.root().resolve(".synesis/coordination"), location.projectId());
    }

    /**
     * Finds the sequence number of the event that integrated the given snapshot.
     */
    private static long sequenceOf(PredictionEventStore store, String snapshotId) {
        return store.events().stream().filter(event -> event.type() == PredictionEventType.TASK_INTEGRATED).filter(event -> new String(event.payload()).contains(snapshotId)).mapToLong(PredictionEvent::sequence)
                .findFirst().orElseThrow();
    }

    /**
     * Reads the collaboration status result as the handler's lane sees it.
     */
    private static Map<String, Object> collaborationStatus(McpProtocolHandler handler) {
        return map(innerResult(handler.handleMessage(toolCall("request_coordination", "{\"kind\":\"collaboration_status\",\"payload\":{}}"))).get("result"));
    }

    /**
     * Reads the review grants out of a collaboration status.
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> grants(Map<String, Object> status) {
        return (List<Map<String, Object>>) status.get("grants");
    }

    /**
     * Builds a tools/call request line from a tool name and raw JSON arguments.
     */
    private static String toolCall(String name, String arguments) {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\"," + "\"params\":{\"name\":\"" + name + "\",\"arguments\":" + arguments + "}}";
    }

    /**
     * Unwraps the JSON a tool returned as the text content of a JSON-RPC response.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> innerResult(String json) {
        var outer = (Map<String, Object>) ProviderJson.parse(json);
        var rpcResult = (Map<String, Object>) outer.get("result");
        var content = (List<Map<String, Object>>) rpcResult.get("content");
        return (Map<String, Object>) ProviderJson.parse((String) content.getFirst().get("text"));
    }

    /**
     * Casts a decoded JSON value to a JSON object.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    /**
     * Reads the coordination request ID out of a request_coordination response, or null when there is none.
     */
    private static String nestedField(String json) {
        Object result = innerResult(json).get("result");
        if (!(result instanceof Map<?, ?> map)) {
            return null;
        }
        Object value = map.get("request");
        return value instanceof Map<?, ?> nested && nested.get("requestId") instanceof String text ? text : null;
    }

    /**
     * Runs a Git command in the given directory and fails with its output when it exits non-zero.
     */
    private static void git(Path root, String... arguments) throws Exception {
        String[] command = new String[arguments.length + 3];
        command[0] = "git";
        command[1] = "-C";
        command[2] = root.toString();
        System.arraycopy(arguments, 0, command, 3, arguments.length);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        var output = new String(process.getInputStream().readAllBytes());
        if (process.waitFor() != 0) {
            throw new IllegalStateException(output);
        }
    }

    // endregion
}
