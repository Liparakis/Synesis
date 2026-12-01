package org.synesis.workspace.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Exercises provider-neutral agent response encoding and bounded fields.
 */
class AgentResponseTest {

    /**
     * Proves that a completed response is serialised without its null fields or any session, project or evidence
     * identifiers.
     */
    @Test
    void testCompletedResponseSerializationOmitsNullFields() {
        var response = AgentResponse.completed("src/example.txt", null);
        assertEquals(AgentStatus.COMPLETED, response.status());

        String json = response.toJson();
        assertNotNull(json);
        assertTrue(json.contains("\"status\":\"completed\""));
        assertTrue(json.contains("\"result\":{\"path\":\"src/example.txt\"}"));
        assertFalse(json.contains("\"reason\""));
        assertFalse(json.contains("\"nextAction\""));
        assertFalse(json.contains("projectId"));
        assertFalse(json.contains("sessionId"));
        assertFalse(json.contains("worktree"));
        assertFalse(json.contains("decisionId"));
        assertFalse(json.contains("evidence"));
    }

    /**
     * Proves that a blocked response carries its status and reason and omits the result and next action.
     */
    @Test
    void testBlockedResponseSerializationOmitsResultAndNextAction() {
        var response = AgentResponse.blocked(AgentReason.PROTECTED_CONFIGURATION);
        assertEquals(AgentStatus.BLOCKED, response.status());
        assertEquals(AgentReason.PROTECTED_CONFIGURATION, response.reason());

        String json = response.toJson();
        assertTrue(json.contains("\"status\":\"blocked\""));
        assertTrue(json.contains("\"reason\":\"protected_configuration\""));
        assertFalse(json.contains("\"nextAction\""));
        assertFalse(json.contains("\"result\""));
    }

    /**
     * Proves that a needs-capability response serialises the capability name, its required fields, the reason and the
     * next action.
     */
    @Test
    void testNeedsCapabilityResponseSerialization() {
        var response = new AgentResponse(
                AgentStatus.NEEDS_CAPABILITY,
                AgentReason.OWNER_REQUIRED,
                AgentNextAction.REQUEST_COORDINATION,
                new AgentCapabilityResult("catalog.product-query",
                        List.of("inputs", "output", "behavior", "acceptanceTest"))
        );

        String json = response.toJson();
        assertTrue(json.contains("\"status\":\"needs_capability\""));
        assertTrue(json.contains("\"reason\":\"owner_required\""));
        assertTrue(json.contains("\"nextAction\":\"request_coordination\""));
        assertTrue(json.contains("\"capability\":\"catalog.product-query\""));
        assertTrue(json.contains(
                "\"requiredFields\":[\"inputs\",\"output\",\"behavior\",\"acceptanceTest\"]"));
    }

    /**
     * Proves that a retry-required response serialises its status, reason and next action and omits the result.
     */
    @Test
    void testRetryRequiredResponseSerialization() {
        var response = new AgentResponse(
                AgentStatus.RETRY_REQUIRED,
                AgentReason.WORKSPACE_NOT_READY,
                AgentNextAction.ENSURE_SESSION,
                null
        );

        String json = response.toJson();
        assertTrue(json.contains("\"status\":\"retry_required\""));
        assertTrue(json.contains("\"reason\":\"workspace_not_ready\""));
        assertTrue(json.contains("\"nextAction\":\"ensure_session\""));
        assertFalse(json.contains("\"result\""));
    }

    /**
     * Proves that the map form of a response omits the keys that are null while keeping the result.
     */
    @Test
    void testToMapOmitsNullKeys() {
        var response = AgentResponse.completed("src/Product.java", null);
        Map<String, Object> map = response.toMap();
        assertEquals("completed", map.get("status"));
        assertFalse(map.containsKey("reason"));
        assertFalse(map.containsKey("nextAction"));
        assertTrue(map.containsKey("result"));
    }

    /**
     * Proves that status, reason and next action are parsed from their wire values and that an unknown status is
     * refused.
     */
    @Test
    void testStatusAndReasonParsing() {
        assertEquals(AgentStatus.READY, AgentStatus.fromValue("ready"));
        assertEquals(AgentReason.POLICY_DENIED, AgentReason.fromValue("policy_denied"));
        assertEquals(AgentNextAction.ENSURE_SESSION, AgentNextAction.fromValue("ensure_session"));

        assertThrows(IllegalArgumentException.class, () -> AgentStatus.fromValue("invalid_status"));
    }

    /**
     * Proves that a mutation result refuses absolute Windows and POSIX paths.
     */
    @Test
    void testRejectsAbsolutePathsInMutationResult() {
        assertThrows(IllegalArgumentException.class,
                () -> new AgentMutationResult("C:\\abs\\path.txt", null, 1));
        assertThrows(IllegalArgumentException.class,
                () -> new AgentMutationResult("/abs/path.txt", null, 1));
    }
}
