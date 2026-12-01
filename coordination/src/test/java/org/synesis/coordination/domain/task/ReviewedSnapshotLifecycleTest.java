package org.synesis.coordination.domain.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.application.WorkIntentService;
import org.synesis.coordination.domain.collaboration.CollaborationCodec;
import org.synesis.coordination.domain.collaboration.LaneGrant;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.ReviewValidationPayload;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.domain.integration.IntegrationAttemptPayload;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.link.identity.NodeIdentity;

/**
 * Focused tests for the reviewed immutable-snapshot continuation lifecycle.
 */
final class ReviewedSnapshotLifecycleTest {

    // region Constants

    /**
     * The participant that owns the lane and its snapshots.
     */
    private static final String OWNER_AGENT = "agt-owner";

    /**
     * The participant that holds the review grants.
     */
    private static final String REVIEWER_AGENT = "agt-reviewer";

    /**
     * ID of the first snapshot, which gets rejected.
     */
    private static final String FIRST_SNAPSHOT = "snap_s1";

    /**
     * ID of the second snapshot, the correction.
     */
    private static final String SECOND_SNAPSHOT = "snap_s2";

    /**
     * ID of the third snapshot, the accepted correction.
     */
    private static final String THIRD_SNAPSHOT = "snap_s3";

    // endregion

    // region Tests

    /**
     * A rejected snapshot is kept and moves the lane to a new revision, and only the accepted correction becomes
     * eligible and gets integrated while the old grant cannot review it.
     */
    @Test
    void rejectionRetainsS1CreatesARevisionAndOnlyAcceptedS2IsEligible(@TempDir Path temp) throws Exception {
        var projectId = UUID.randomUUID();
        var groupId = UUID.randomUUID();
        var laneId = UUID.randomUUID();
        var taskId = UUID.randomUUID();
        var grantOneId = UUID.randomUUID();
        var grantTwoId = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        var intent = new WorkIntent(laneId,
                projectId,
                OWNER_AGENT,
                "codex",
                taskId,
                "implement",
                "acceptance",
                "base",
                List.of(ResourceSelector.pathExact("src/a.py")),
                1,
                groupId,
                WorkIntent.defaultAuthorityLineage(laneId),
                WorkIntent.Status.ANNOUNCED);

        var store = new PredictionEventStore(temp, projectId);
        assertTrue(new WorkIntentService(store, identity).announce(intent).acquired());
        store = new PredictionEventStore(temp, projectId);
        var grantOne = new LaneGrant(grantOneId, groupId, laneId, REVIEWER_AGENT, 1, true);
        appendGrantAndConsume(store, identity, grantOne);

        TaskSnapshotPayload firstPayload = snapshot(taskId,
                FIRST_SNAPSHOT,
                laneId,
                groupId,
                intent.authorityLineageId(),
                1,
                "S1");
        store.append(UUID.randomUUID(),
                PredictionEventType.TASK_SNAPSHOT_CREATED,
                identity.nodeId(),
                firstPayload.encode(),
                identity);
        assertEquals(TaskCompletionState.REVIEW_PENDING, store.taskCompletionProjection().taskState(taskId));

        ReviewValidationPayload rejected = review(grantOne, taskId, FIRST_SNAPSHOT, "REJECTED", "missing test");
        store.append(UUID.randomUUID(),
                PredictionEventType.REVIEW_VALIDATION_RECORDED,
                identity.nodeId(),
                rejected.encode(),
                identity);

        var afterReject = new PredictionEventStore(temp, projectId);
        WorkIntent revision = afterReject.collaborationProjection().intent(laneId).orElseThrow();
        assertEquals(2, revision.version());
        assertEquals(intent.authorityLineageId(), revision.authorityLineageId());
        assertEquals(OWNER_AGENT, revision.participant());
        assertEquals(TaskCompletionState.REVIEW_REJECTED,
                afterReject.taskCompletionProjection().snapshotState(FIRST_SNAPSHOT).orElseThrow());
        assertTrue(afterReject.taskCompletionProjection().eligibleSnapshots().isEmpty());
        assertThrows(Exception.class,
                () -> afterReject.append(UUID.randomUUID(),
                        PredictionEventType.INTEGRATION_ATTEMPT_STARTED,
                        identity.nodeId(),
                        new IntegrationAttemptPayload("att_rejected",
                                projectId,
                                List.of(FIRST_SNAPSHOT),
                                "base",
                                "integration",
                                "started",
                                "").encode(),
                        identity));

        var grantTwo = new LaneGrant(grantTwoId, groupId, laneId, REVIEWER_AGENT, 2, true);
        appendGrantAndConsume(afterReject, identity, grantTwo);
        TaskSnapshotPayload secondPayload = snapshot(taskId,
                SECOND_SNAPSHOT,
                laneId,
                groupId,
                intent.authorityLineageId(),
                2,
                "S2");
        afterReject.append(UUID.randomUUID(),
                PredictionEventType.TASK_SNAPSHOT_CREATED,
                identity.nodeId(),
                secondPayload.encode(),
                identity);
        assertEquals(TaskCompletionState.REVIEW_PENDING,
                afterReject.taskCompletionProjection().snapshotState(SECOND_SNAPSHOT).orElseThrow());

        ReviewValidationPayload accepted = review(grantTwo, taskId, SECOND_SNAPSHOT, "ACCEPTED", "");
        afterReject.append(UUID.randomUUID(),
                PredictionEventType.REVIEW_VALIDATION_RECORDED,
                identity.nodeId(),
                accepted.encode(),
                identity);
        assertEquals(TaskCompletionState.REVIEW_ACCEPTED,
                afterReject.taskCompletionProjection().snapshotState(SECOND_SNAPSHOT).orElseThrow());
        assertEquals(List.of(SECOND_SNAPSHOT),
                afterReject.taskCompletionProjection().eligibleSnapshots().stream().map(TaskSnapshotRecord::snapshotId)
                        .toList());

        afterReject.append(UUID.randomUUID(),
                PredictionEventType.INTEGRATION_ATTEMPT_STARTED,
                identity.nodeId(),
                new IntegrationAttemptPayload("att_accepted",
                        projectId,
                        List.of(SECOND_SNAPSHOT),
                        "base",
                        "integration",
                        "started",
                        "").encode(),
                identity);
        assertEquals(TaskCompletionState.INTEGRATING,
                afterReject.taskCompletionProjection().snapshotState(SECOND_SNAPSHOT).orElseThrow());
        afterReject.append(UUID.randomUUID(),
                PredictionEventType.TASK_INTEGRATED,
                identity.nodeId(),
                secondPayload.encode(),
                identity);
        assertEquals(TaskCompletionState.INTEGRATED,
                afterReject.taskCompletionProjection().snapshotState(SECOND_SNAPSHOT).orElseThrow());

        List<TaskSnapshotRecord> history = afterReject.taskCompletionProjection().allSnapshots();
        assertEquals(2, history.size());
        assertEquals(FIRST_SNAPSHOT, history.getFirst().snapshotId());
        assertEquals("commit-snap_s1", history.getFirst().commitSha());
        assertNotEquals(history.getFirst().snapshotId(), history.getLast().snapshotId());
        assertNotEquals(grantOneId, grantTwoId);
        assertThrows(Exception.class,
                () -> afterReject.append(UUID.randomUUID(),
                        PredictionEventType.REVIEW_VALIDATION_RECORDED,
                        identity.nodeId(),
                        review(grantOne, taskId, SECOND_SNAPSHOT, "ACCEPTED", "").encode(),
                        identity));
    }

    /**
     * Repeated rejections keep every snapshot as its own immutable revision, refuse a duplicate snapshot for the same
     * epoch, and only the last accepted one is eligible.
     */
    @Test
    void repeatedRejectionsRetainEveryImmutableRevision(@TempDir Path temp) throws Exception {
        var projectId = UUID.randomUUID();
        var groupId = UUID.randomUUID();
        var laneId = UUID.randomUUID();
        var taskId = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        var intent = new WorkIntent(laneId,
                projectId,
                OWNER_AGENT,
                "codex",
                taskId,
                "implement",
                "acceptance",
                "base",
                List.of(ResourceSelector.pathExact("src/a.py")),
                1,
                groupId,
                WorkIntent.defaultAuthorityLineage(laneId),
                WorkIntent.Status.ANNOUNCED);

        var store = new PredictionEventStore(temp, projectId);
        assertTrue(new WorkIntentService(store, identity).announce(intent).acquired());
        store = new PredictionEventStore(temp, projectId);
        for (int epoch = 1; epoch <= 3; epoch++) {
            var grant = new LaneGrant(UUID.randomUUID(), groupId, laneId, REVIEWER_AGENT, epoch, true);
            appendGrantAndConsume(store, identity, grant);
            var snapshotId = "snap_s" + epoch;
            store.append(UUID.randomUUID(),
                    PredictionEventType.TASK_SNAPSHOT_CREATED,
                    identity.nodeId(),
                    snapshot(taskId,
                            snapshotId,
                            laneId,
                            groupId,
                            intent.authorityLineageId(),
                            epoch,
                            "S" + epoch).encode(),
                    identity);
            if (epoch == 1) {
                PredictionEventStore duplicateStore = store;
                assertThrows(Exception.class,
                        () -> duplicateStore.append(UUID.randomUUID(),
                                PredictionEventType.TASK_SNAPSHOT_CREATED,
                                identity.nodeId(),
                                snapshot(taskId,
                                        "snap_s1_duplicate",
                                        laneId,
                                        groupId,
                                        intent.authorityLineageId(),
                                        1,
                                        "S1 duplicate").encode(),
                                identity));
            }
            String result = epoch == 3 ? "ACCEPTED" : "REJECTED";
            store.append(UUID.randomUUID(),
                    PredictionEventType.REVIEW_VALIDATION_RECORDED,
                    identity.nodeId(),
                    review(grant, taskId, snapshotId, result, epoch == 3 ? "" : "correction " + epoch).encode(),
                    identity);
            if (epoch < 3) {
                assertEquals(epoch + 1L, store.collaborationProjection().intent(laneId).orElseThrow().version());
            }
        }

        List<TaskSnapshotRecord> history = store.taskCompletionProjection().allSnapshots();
        assertEquals(3, history.size());
        assertEquals(List.of(FIRST_SNAPSHOT, SECOND_SNAPSHOT, THIRD_SNAPSHOT),
                history.stream().map(TaskSnapshotRecord::snapshotId).toList());
        assertEquals(TaskCompletionState.REVIEW_REJECTED,
                store.taskCompletionProjection().snapshotState(FIRST_SNAPSHOT).orElseThrow());
        assertEquals(TaskCompletionState.REVIEW_REJECTED,
                store.taskCompletionProjection().snapshotState(SECOND_SNAPSHOT).orElseThrow());
        assertEquals(TaskCompletionState.REVIEW_ACCEPTED,
                store.taskCompletionProjection().snapshotState(THIRD_SNAPSHOT).orElseThrow());
        assertEquals(List.of(THIRD_SNAPSHOT),
                store.taskCompletionProjection().eligibleSnapshots().stream().map(TaskSnapshotRecord::snapshotId)
                        .toList());
        assertEquals(3, store.workGroupProjection().reviewValidations().size());
        assertNotEquals(history.get(0).commitSha(), history.get(1).commitSha());
        assertNotEquals(history.get(1).commitSha(), history.get(2).commitSha());
    }

    // endregion

    // region Helpers

    /**
     * Issues a review grant and consumes it in the store.
     */
    private static void appendGrantAndConsume(PredictionEventStore store, NodeIdentity identity, LaneGrant grant)
            throws Exception {
        store.append(grant.grantId(),
                PredictionEventType.LANE_GRANT_ISSUED,
                identity.nodeId(),
                CollaborationCodec.encodeLaneGrant(grant),
                identity);
        store.append(grant.grantId(),
                PredictionEventType.LANE_GRANT_CONSUMED,
                identity.nodeId(),
                CollaborationCodec.encodeLaneGrant(grant),
                identity);
    }

    /**
     * Builds a task snapshot payload for a lane at a claim epoch, with a label for its integrity text.
     */
    private static TaskSnapshotPayload snapshot(UUID taskId,
            String snapshotId,
            UUID laneId,
            UUID groupId,
            UUID lineageId,
            long epoch,
            String label) {
        var provenance = new SnapshotProvenance(groupId,
                laneId,
                lineageId,
                OWNER_AGENT,
                "session-owner",
                epoch,
                List.of(),
                List.of(),
                List.of("PATH:src/a.py"),
                "refs/synesis/snapshots/" + snapshotId,
                "integrity-" + label,
                "artifacts-" + label);
        return new TaskSnapshotPayload(taskId,
                snapshotId,
                "node",
                "supervisor",
                "worker",
                "session-owner",
                "base",
                "commit-" + snapshotId,
                List.of("src/a.py"),
                List.of(),
                label,
                provenance,
                true);
    }

    /**
     * Builds a review decision for a grant, snapshot, result and reason.
     */
    private static ReviewValidationPayload review(LaneGrant grant,
            UUID taskId,
            String snapshotId,
            String result,
            String reason) {
        return new ReviewValidationPayload(grant.grantId(),
                grant.workGroupId(),
                grant.targetIntentId(),
                grant.targetParticipant(),
                grant.claimEpoch(),
                taskId,
                snapshotId,
                result,
                reason,
                OWNER_AGENT);
    }

    // endregion
}
