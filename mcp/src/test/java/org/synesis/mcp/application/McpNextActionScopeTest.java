package org.synesis.mcp.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.synesis.workspace.agent.AgentNextAction;
import org.synesis.workspace.agent.AgentResponse;
import org.synesis.workspace.agent.AgentStatus;

/**
 * Proves a {@code get_next_action} answer lists only the caller's own lanes, grants, snapshots, agent and work groups, and keeps every
 * other field as it was.
 */
final class McpNextActionScopeTest {

    /**
     * The caller's participant.
     */
    private static final String CALLER = "agt_me";

    /**
     * Another agent of the project.
     */
    private static final String OTHER = "agt_other";

    /**
     * Each project-wide list keeps the caller's entries and those its grants point to, and drops the rest.
     */
    @Test
    void theProjectWideListsKeepOnlyTheCallersEntries() {
        var scoped = (Map<?, ?>) McpNextActionScope.scoped(answer(CALLER)).result();

        assertEquals(List.of(Map.of("participant", CALLER, "workGroupId", "wg-mine")), scoped.get("intents"));
        assertEquals(List.of(Map.of("id", CALLER)), scoped.get("participants"));
        assertEquals(List.of(Map.of("reviewerParticipant", CALLER, "targetParticipant", OTHER, "snapshotId", "snap-to-review", "workGroupId", "wg-review")), scoped.get("grants"));
        assertEquals(List.of(Map.of("participant", CALLER, "snapshotId", "snap-mine", "workGroupId", "wg-mine"),
                Map.of("participant", OTHER, "snapshotId", "snap-to-review", "workGroupId", "wg-review")), scoped.get("snapshots"));
        assertEquals(List.of(Map.of("workGroupId", "wg-mine"), Map.of("workGroupId", "wg-review")), scoped.get("groups"));
        assertEquals("keep me", scoped.get("instruction"));
        assertEquals(CALLER, scoped.get("currentParticipant"));
    }

    /**
     * A reviewer keeps the snapshot of the lane it was granted to review when the grant names only that lane, and keeps it after
     * the review, when the snapshot's decision names the grant.
     */
    @Test
    void aReviewerKeepsTheSnapshotOfTheLaneItReviewsWhenTheGrantNamesOnlyTheLane() {
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("currentParticipant", CALLER);
        result.put("grants", List.of(Map.of("grantId", "grant-1", "reviewerParticipant", CALLER, "targetParticipant", CALLER, "reviewedIntentId", "lane-reviewed", "workGroupId", "wg")));
        result.put("snapshots", List.of(Map.of("participant", OTHER, "snapshotId", "snap-reviewed", "laneId", "lane-reviewed", "workGroupId", "wg"),
                Map.of("participant", OTHER, "snapshotId", "snap-decided", "laneId", "lane-later", "workGroupId", "wg", "reviewDecision", Map.of("grantId", "grant-1")),
                Map.of("participant", OTHER, "snapshotId", "snap-unrelated", "laneId", "lane-other", "workGroupId", "wg")));

        var scoped = (Map<?, ?>) McpNextActionScope.scoped(new AgentResponse(AgentStatus.READY, null, AgentNextAction.WAIT, result)).result();

        assertEquals(List.of("snap-reviewed", "snap-decided"), ((List<?>) scoped.get("snapshots")).stream().map(snapshot -> ((Map<?, ?>) snapshot).get("snapshotId")).toList());
    }

    /**
     * An answer that names no caller is sent whole, since nothing says whose entries to keep.
     */
    @Test
    void anAnswerWithoutACallerIsSentWhole() {
        var answer = answer("");

        assertSame(answer, McpNextActionScope.scoped(answer));
    }

    /**
     * Builds an answer of a project with entries of the caller, of another agent, and of a snapshot the caller was granted to review.
     *
     * @param caller the caller's participant, or empty for none
     * @return the answer
     */
    private static AgentResponse answer(String caller) {
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("currentParticipant", caller);
        result.put("instruction", "keep me");
        result.put("intents", List.of(Map.of("participant", CALLER, "workGroupId", "wg-mine"), Map.of("participant", OTHER, "workGroupId", "wg-other")));
        result.put("participants", List.of(Map.of("id", CALLER), Map.of("id", OTHER)));
        result.put("grants", List.of(Map.of("reviewerParticipant", CALLER, "targetParticipant", OTHER, "snapshotId", "snap-to-review", "workGroupId", "wg-review"),
                Map.of("reviewerParticipant", OTHER, "targetParticipant", "agt_third", "snapshotId", "snap-unrelated", "workGroupId", "wg-other")));
        result.put("snapshots", List.of(Map.of("participant", CALLER, "snapshotId", "snap-mine", "workGroupId", "wg-mine"),
                Map.of("participant", OTHER, "snapshotId", "snap-to-review", "workGroupId", "wg-review"),
                Map.of("participant", OTHER, "snapshotId", "snap-unrelated", "workGroupId", "wg-other")));
        result.put("groups", List.of(Map.of("workGroupId", "wg-mine"), Map.of("workGroupId", "wg-review"), Map.of("workGroupId", "wg-other")));
        return new AgentResponse(AgentStatus.READY, null, AgentNextAction.WAIT, result);
    }
}
