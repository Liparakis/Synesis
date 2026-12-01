package org.synesis.workspace.agent;


import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import org.synesis.workspace.application.agent.workflow.AgentNextActionService;
import org.synesis.workspace.application.agent.workflow.AgentWorkflowReducer;
import org.synesis.workspace.application.agent.workflow.NextActionRequest;

/**
 * Verifies stable, transport-neutral durable workflow action metadata.
 */
final class AgentWorkflowReducerTest {

    // region Tests

    /**
     * Proves that an owner-judgment response projects a decision and no executable tool or arguments.
     */
    @Test
    void ownerJudgmentDoesNotProjectAnEmptyExecutableResponse() {
        var request = new NextActionRequest(Path.of("."), "codex", "owner");
        var response = new AgentWorkflowReducer().decorate(request,
                new AgentResponse(AgentStatus.READY, AgentReason.OWNER_REQUEST_PENDING, AgentNextAction.RESPOND_COORDINATION, Map.of("reviewDecision", Map.of("required", true, "field", "coordinationStatus"))));
        var workflow = (Map<?, ?>) ((Map<?, ?>) response.result()).get("workflow");
        assertFalse(workflow.containsKey("recommendedTool"));
        assertFalse(workflow.containsKey("arguments"));
        assertTrue(workflow.containsKey("decision"));
    }

    /**
     * Proves that a lane the binding closed is described as closed with no patch operation permitted, while a bare
     * completed state during a review wait stays implement work.
     */
    @Test
    void laneClosedByItsBindingIsDescribedAsClosedNotAsOpenWork() {
        var reducer = new AgentWorkflowReducer();
        var request = new NextActionRequest(Path.of("."), "claude", "connection-1");
        AgentResponse closed = reducer.decorate(request, new AgentResponse(AgentStatus.COMPLETED, null, null, Map.of("state", "COMPLETED", "lane", "session-1")));
        Map<?, ?> workflow = (Map<?, ?>) ((Map<?, ?>) closed.result()).get("workflow");
        assertEquals("CLOSE", workflow.get("type"));
        assertFalse(((java.util.List<?>) workflow.get("permittedOperations")).contains("apply_patch"), workflow.toString());

        // A state value alone is not a closed lane: review waits reuse the same key.
        AgentResponse waiting = reducer.decorate(request, new AgentResponse(AgentStatus.READY, null, null, Map.of("state", "COMPLETED")));
        assertEquals("IMPLEMENT", ((Map<?, ?>) ((Map<?, ?>) waiting.result()).get("workflow")).get("type"));
    }

    /**
     * Proves that stale finish evidence projects a poll of the next action that asks for a fresh completion.
     */
    @Test
    void staleFinishEvidenceProjectsAnExplicitFreshCompletionPoll() {
        var reducer = new AgentWorkflowReducer();
        var request = new NextActionRequest(Path.of("."), "codex", "connection-1");
        AgentResponse stale = reducer.decorate(request, new AgentResponse(AgentStatus.RETRY_REQUIRED, AgentReason.TASK_NOT_READY, AgentNextAction.RETRY, Map.of("reason", "SNAPSHOT_COMPLETION_EVIDENCE_STALE")));
        Map<?, ?> workflow = (Map<?, ?>) ((Map<?, ?>) stale.result()).get("workflow");
        assertEquals("get_next_action", workflow.get("recommendedTool"));
        assertEquals(Map.of("completionRequested", true), workflow.get("arguments"));
    }

    /**
     * Verifies repeated retrieval derives the same action identity and policy.
     */
    @Test
    void derivesStableAtLeastOnceAction() {
        var reducer = new AgentWorkflowReducer();
        var request = new NextActionRequest(Path.of("."), "codex", "connection-1");
        var input = new AgentResponse(AgentStatus.WAITING, AgentReason.OWNER_RESPONSE_PENDING, AgentNextAction.WAIT, Map.of("pending", 1, "request", "request-1"));

        AgentResponse first = reducer.decorate(request, input);
        AgentResponse second = reducer.decorate(request, input);
        Map<?, ?> firstResult = (Map<?, ?>) first.result();
        Map<?, ?> secondResult = (Map<?, ?>) second.result();
        assertEquals(firstResult.get("actionId"), secondResult.get("actionId"));
        assertEquals("AT_LEAST_ONCE", firstResult.get("delivery"));
        assertEquals(Boolean.TRUE, firstResult.get("acknowledgementRequired"));
        Map<?, ?> workflow = (Map<?, ?>) firstResult.get("workflow");
        assertEquals("WAIT", workflow.get("type"));
        assertTrue((Boolean) workflow.get("retrySafe"));
    }

    /**
     * Proves that a wait projects a poll hint with a retry delay, a bound on unchanged polls and no arguments.
     */
    @Test
    void waitWorkflowHintsAGetNextActionPollAndBoundsUnchangedPolling() {
        var reducer = new AgentWorkflowReducer();
        var request = new NextActionRequest(Path.of("."), "codex", "connection-1");
        AgentResponse waiting = reducer.decorate(request,
                new AgentResponse(AgentStatus.WAITING, AgentReason.OWNER_RESPONSE_PENDING, AgentNextAction.WAIT, Map.of("pending", 1)));

        Map<?, ?> result = (Map<?, ?>) waiting.result();
        Map<?, ?> workflow = (Map<?, ?>) result.get("workflow");
        assertEquals(5000, workflow.get("retryAfterMs"));
        assertEquals(12, workflow.get("maxUnchangedPolls"), "a wait for a peer outlasts the time the peer takes to be resumed");
        assertEquals("get_next_action", workflow.get("recommendedTool"));
        assertEquals(Map.of(), workflow.get("arguments"));
    }

    /**
     * Proves that the action identity of a capability publication ignores key order and changes with the contract
     * revision and the tree hash.
     */
    @Test
    void capabilityPublicationActionIdentityCanonicalizesAndTracksItsFences() {
        var reducer = new AgentWorkflowReducer();
        var request = new NextActionRequest(Path.of("."), "codex", "connection-1");
        AgentResponse first = reducer.decorate(request, capabilityPublication(2, "intent-1", 3, "tree-a", false));
        AgentResponse reordered = reducer.decorate(request, capabilityPublication(2, "intent-1", 3, "tree-a", true));
        AgentResponse newRevision = reducer.decorate(request, capabilityPublication(3, "intent-1", 3, "tree-a", true));
        AgentResponse newTree = reducer.decorate(request, capabilityPublication(2, "intent-1", 3, "tree-b", true));

        assertEquals(((Map<?, ?>) first.result()).get("actionId"), ((Map<?, ?>) reordered.result()).get("actionId"));
        assertNotEquals(((Map<?, ?>) first.result()).get("actionId"), ((Map<?, ?>) newRevision.result()).get("actionId"));
        assertNotEquals(((Map<?, ?>) first.result()).get("actionId"), ((Map<?, ?>) newTree.result()).get("actionId"));
    }

    /**
     * Terminal and recovery lane states produce autonomous lifecycle actions.
     */
    @Test
    void derivesCloseAndRecoverLifecycleActions() {
        var reducer = new AgentWorkflowReducer();
        var request = new NextActionRequest(Path.of("."), "codex", "connection-1");
        AgentResponse terminal = reducer.decorate(request, new AgentResponse(AgentStatus.READY, null, null, Map.of("intents", java.util.List.of(Map.of("status", "COMPLETED")))));
        AgentResponse recovery = reducer.decorate(request, new AgentResponse(AgentStatus.READY, null, null, Map.of("intents", java.util.List.of(Map.of("status", "RECOVERY_HELD")))));
        assertEquals("CLOSE", ((Map<?, ?>) ((Map<?, ?>) terminal.result()).get("workflow")).get("type"));
        assertEquals("RECOVER", ((Map<?, ?>) ((Map<?, ?>) recovery.result()).get("workflow")).get("type"));
    }

    /**
     * Capability handoff does not fence the owner's already-authorized lane.
     */
    @Test
    void capabilityOwnerMayImplementAfterRequestAcceptance() {
        var reducer = new AgentWorkflowReducer();
        var request = new NextActionRequest(Path.of("."), "codex", "connection-1");

        AgentResponse ownerReview = reducer.decorate(request,
                new AgentResponse(AgentStatus.READY, null, AgentNextAction.RESPOND_COORDINATION, Map.of("capabilityRequestHandle", "req_123456789012", "capability", "task-tracker")));
        Map<?, ?> reviewWorkflow = (Map<?, ?>) ((Map<?, ?>) ownerReview.result()).get("workflow");
        assertTrue(((java.util.List<?>) reviewWorkflow.get("permittedOperations")).contains("apply_patch"));

        AgentResponse implementation = reducer.decorate(request,
                new AgentResponse(AgentStatus.WAITING, AgentReason.IMPLEMENTATION_UNAVAILABLE, AgentNextAction.WAIT, Map.of("capabilityRequestHandle", "req_123456789012")));
        Map<?, ?> implementationWorkflow = (Map<?, ?>) ((Map<?, ?>) implementation.result()).get("workflow");
        assertEquals("IMPLEMENT", implementationWorkflow.get("type"));
        assertFalse(((java.util.List<?>) implementationWorkflow.get("permittedOperations")).contains("publish_capability_implementation"));
    }

    /**
     * Proves that an accepted capability publication projects the publish tool with exactly its fenced arguments.
     */
    @Test
    void acceptedCapabilityPublicationProjectsItsExactFencedArguments() {
        var reducer = new AgentWorkflowReducer();
        var request = new NextActionRequest(Path.of("."), "codex", "connection-1");
        Map<String, Object> arguments = Map.of("capabilityRequestHandle", "req_123456789012",
                "contractRevision", 2,
                "intentId", "intent-1",
                "claimEpoch", 3,
                "expectedTreeHash", "tree-hash-1");

        AgentResponse publication = reducer.decorate(request,
                new AgentResponse(AgentStatus.READY,
                        null,
                        AgentNextAction.PUBLISH_CAPABILITY_IMPLEMENTATION,
                        Map.of("capabilityRequestHandle", "req_123456789012", "nextProtocolPayload", arguments)));

        Map<?, ?> result = (Map<?, ?>) publication.result();
        Map<?, ?> workflow = (Map<?, ?>) result.get("workflow");
        assertEquals("PUBLISH", workflow.get("type"));
        assertEquals("publish_capability_implementation", workflow.get("recommendedTool"));
        assertEquals(arguments, workflow.get("arguments"));
        assertTrue(((java.util.List<?>) workflow.get("permittedOperations")).contains("publish_capability_implementation"));
    }

    /**
     * A publication-required response recommends the existing finish lane tool.
     */
    @Test
    @SuppressWarnings("ExtractMethodRecommender")
    void snapshotPublicationUsesExistingFinishLaneTool() {
        var reducer = new AgentWorkflowReducer();
        var request = new NextActionRequest(Path.of("."), "codex", "connection-1");

        AgentResponse publication = reducer.decorate(request,
                new AgentResponse(AgentStatus.READY,
                        AgentReason.SNAPSHOT_PUBLICATION_REQUIRED,
                        AgentNextAction.FINISH_LANE,
                        Map.of("snapshotPublicationRequired", true, "workGroupId", "group-1", "nextProtocolPayload", Map.of("summary", "Publish the completed immutable snapshot"))));
        Map<?, ?> result = (Map<?, ?>) publication.result();
        Map<?, ?> workflow = (Map<?, ?>) result.get("workflow");
        Map<?, ?> arguments = (Map<?, ?>) workflow.get("arguments");

        assertEquals("PUBLISH", workflow.get("type"));
        assertTrue(((java.util.List<?>) workflow.get("permittedOperations")).contains("finish_lane"));
        assertEquals("finish_lane", workflow.get("recommendedTool"));
        assertEquals("Publish the completed immutable snapshot", arguments.get("summary"));
    }

    /**
     * A review decision remains an explicit reviewer choice, not a guessed command.
     */
    @Test
    void reviewValidationExposesChoicesWithoutProjectingAnInvalidCommand() {
        var reducer = new AgentWorkflowReducer();
        var request = new NextActionRequest(Path.of("."), "codex", "connection-1");
        Map<String, Object> decision = Map.of("required", true, "field", "result", "allowedResults", java.util.List.of("accepted", "rejected"), "rejectionReasonRequired", true);
        AgentResponse review = reducer.decorate(request,
                new AgentResponse(AgentStatus.READY,
                        AgentReason.VALIDATION_REQUIRED,
                        AgentNextAction.REVIEW_DECISION,
                        Map.of("nextProtocolAction",
                                "review_decision",
                                "nextProtocolKind",
                                "review_validation",
                                "nextProtocolPayload",
                                Map.of("grantId", "grant-1", "snapshotId", "snap-1", "intentId", "intent-1", "claimEpoch", 1),
                                "reviewDecision",
                                decision)));

        assertEquals(AgentNextAction.REVIEW_DECISION, review.nextAction());
        Map<?, ?> workflow = (Map<?, ?>) ((Map<?, ?>) review.result()).get("workflow");
        assertEquals("REVIEW_CONTRACT", workflow.get("type"));
        assertEquals(decision, workflow.get("decision"));
        assertFalse(workflow.containsKey("recommendedTool"));
        assertFalse(workflow.containsKey("arguments"));
        assertTrue(((java.util.List<?>) workflow.get("permittedOperations")).contains("respond_coordination"));
    }

    /**
     * Implementation validation exposes the provider decision without projecting a response that
     * omits the required result field.
     */
    @Test
    void implementationValidationExposesDecisionWithoutGuessingResult() {
        var reducer = new AgentWorkflowReducer();
        var request = new NextActionRequest(Path.of("."), "codex", "connection-1");
        Map<String, Object> decision = Map.of("required", true, "field", "result", "allowedResults", java.util.List.of("accepted", "revision_required"), "revisionReasonRequired", true);
        AgentResponse validation = reducer.decorate(request,
                new AgentResponse(AgentStatus.READY, null, AgentNextAction.VALIDATE_IMPLEMENTATION, Map.of("capabilityRequestHandle", "req_123456789012", "revision", 1, "reviewDecision", decision)));

        Map<?, ?> result = (Map<?, ?>) validation.result();
        Map<?, ?> workflow = (Map<?, ?>) result.get("workflow");
        assertEquals("VALIDATE", workflow.get("type"));
        assertEquals(decision, workflow.get("decision"));
        assertFalse(workflow.containsKey("recommendedTool"));
        assertFalse(workflow.containsKey("arguments"));
        assertTrue(((java.util.List<?>) workflow.get("permittedOperations")).contains("respond_coordination"));
        assertFalse(((java.util.List<?>) workflow.get("permittedOperations")).contains("publish_capability_implementation"));
    }

    /**
     * Proves that implementation validation projects an inspection through the coordination response first and
     * permits reading and running only for the later review step.
     */
    @Test
    void implementationValidationProjectsInspectionBeforeAllowingSnapshotReads() {
        var reducer = new AgentWorkflowReducer();
        var request = new NextActionRequest(Path.of("."), "claude", "requester-connection");
        Map<String, Object> inspectPayload = Map.of("inboxItemId", "cae8868e-4dc9-4aaf-9b31-18cbd48130f0",
                "capabilityRequestHandle", "req_123456789012",
                "implementationRevision", 2,
                "result", "inspect");
        AgentResponse inspect = reducer.decorate(request,
                new AgentResponse(AgentStatus.READY,
                        null,
                        AgentNextAction.VALIDATE_IMPLEMENTATION,
                        Map.of("capabilityRequestHandle", "req_123456789012",
                                "revision", 2,
                                "nextProtocolKind", "implementation_validation",
                                "nextProtocolPayload", inspectPayload)));

        Map<?, ?> inspectResult = (Map<?, ?>) inspect.result();
        Map<?, ?> inspectWorkflow = (Map<?, ?>) inspectResult.get("workflow");
        assertEquals("respond_coordination", inspectWorkflow.get("recommendedTool"));
        assertEquals(Map.of("kind", "implementation_validation", "payload", inspectPayload), inspectWorkflow.get("arguments"));
        assertFalse(((java.util.List<?>) inspectWorkflow.get("permittedOperations")).contains("read_file"));

        AgentResponse readyToReview = reducer.decorate(request,
                new AgentResponse(AgentStatus.READY,
                        AgentReason.VALIDATION_REQUIRED,
                        AgentNextAction.VALIDATE_IMPLEMENTATION,
                        Map.of("capabilityRequestHandle", "req_123456789012",
                                "revision", 2,
                                "validationWorkspaceAvailable", true,
                                "reviewDecision", Map.of("required", true, "field", "result", "allowedResults", java.util.List.of("accepted", "revision_required")))));
        Map<?, ?> reviewWorkflow = (Map<?, ?>) ((Map<?, ?>) readyToReview.result()).get("workflow");
        java.util.List<?> permitted = (java.util.List<?>) reviewWorkflow.get("permittedOperations");
        assertTrue(permitted.contains("read_file"));
        assertTrue(permitted.contains("run_command"));
        assertFalse(permitted.contains("publish_capability_implementation"));
        assertFalse(reviewWorkflow.containsKey("recommendedTool"));
    }

    /**
     * A missing capability exposes the contract fields without inventing an executable request whose
     * payload is incomplete.
     */
    @Test
    void missingCapabilityDoesNotRecommendUnshapedRequest() {
        var reducer = new AgentWorkflowReducer();
        var request = new NextActionRequest(Path.of("."), "codex", "connection-1");
        AgentResponse missing = reducer.decorate(request,
                new AgentResponse(AgentStatus.NEEDS_CAPABILITY,
                        AgentReason.OWNER_REQUIRED,
                        AgentNextAction.REQUEST_COORDINATION,
                        Map.of("capability", "tasktracker.domain", "requiredFields", java.util.List.of("inputs", "output", "requiredBehavior", "acceptanceTests"))));

        Map<?, ?> workflow = (Map<?, ?>) ((Map<?, ?>) missing.result()).get("workflow");
        assertEquals("REVISE_SCOPE", workflow.get("type"));
        assertFalse(workflow.containsKey("recommendedTool"));
        assertFalse(workflow.containsKey("arguments"));
        assertTrue(((java.util.List<?>) workflow.get("permittedOperations")).contains("request_coordination"));
    }

    // endregion

    // region Helpers

    /**
     * Builds a capability-publication response whose payload fields are put in the reverse order when {@code
     * reverseOrder} is true.
     */
    private static AgentResponse capabilityPublication(long contractRevision, String intentId, long claimEpoch, String treeHash, boolean reverseOrder) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (reverseOrder) {
            payload.put("expectedTreeHash", treeHash);
            payload.put("claimEpoch", claimEpoch);
            payload.put("intentId", intentId);
            payload.put("contractRevision", contractRevision);
            payload.put("capabilityRequestHandle", "req_123456789012");
        } else {
            payload.put("capabilityRequestHandle", "req_123456789012");
            payload.put("contractRevision", contractRevision);
            payload.put("intentId", intentId);
            payload.put("claimEpoch", claimEpoch);
            payload.put("expectedTreeHash", treeHash);
        }
        return new AgentResponse(AgentStatus.READY,
                null,
                AgentNextAction.PUBLISH_CAPABILITY_IMPLEMENTATION,
                Map.of("capabilityRequestHandle", "req_123456789012",
                        "contractRevision", contractRevision,
                        "claimEpoch", claimEpoch,
                        "nextProtocolPayload", payload));
    }

    // endregion
}
