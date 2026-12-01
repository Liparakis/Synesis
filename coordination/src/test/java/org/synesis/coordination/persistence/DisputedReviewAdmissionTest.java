package org.synesis.coordination.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.synesis.coordination.domain.collaboration.CollaborationCodec;
import org.synesis.coordination.domain.collaboration.LaneGrant;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.ReviewValidationPayload;
import org.synesis.coordination.domain.collaboration.WorkGroup;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.domain.identity.ProjectId;
import org.synesis.coordination.domain.identity.SnapshotId;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.domain.task.SnapshotProvenance;
import org.synesis.coordination.domain.task.TaskCompletionState;
import org.synesis.coordination.domain.task.TaskSnapshotPayload;
import org.synesis.link.identity.NodeIdentity;

/**
 * A reviewer may replace its own verdict while the snapshot's reviewers disagree, and only then (ADR-0098 step 7,
 * designer items 6 to 8), through every projection and the admission rules together: two reviewers' verdicts meet on
 * the author's computer as arrivals, and the reviewer's own computer then judges the new verdict as its own entry.
 */
final class DisputedReviewAdmissionTest {

    // region Constants

    /**
     * The accepting review result.
     */
    private static final String ACCEPTED = "ACCEPTED";

    /**
     * The rejecting review result.
     */
    private static final String REJECTED = "REJECTED";

    /**
     * The participant that owns the snapshot.
     */
    private static final String OWNER_AGENT = "agt-owner";

    /**
     * The first reviewing participant.
     */
    private static final String REVIEWER_ONE = "agt-r1";

    /**
     * The second reviewing participant.
     */
    private static final String REVIEWER_TWO = "agt-r2";

    /**
     * The refusal message for a verdict that may not replace an earlier one.
     */
    private static final String ALREADY_RECORDED = "REVIEW_DECISION_ALREADY_RECORDED";

    /**
     * Project ID shared by every entry.
     */
    private static final UUID PROJECT = UUID.fromString("50000000-0000-4000-8000-000000000001");

    /**
     * Work group ID of the lane.
     */
    private static final UUID GROUP = UUID.fromString("50000000-0000-4000-8000-000000000002");

    /**
     * ID of the snapshot under review.
     */
    private static final String SNAPSHOT = "snap_dispute";

    /**
     * Typed ID of the snapshot under review.
     */
    private static final SnapshotId SNAPSHOT_ID = new SnapshotId(SNAPSHOT);

    // endregion

    // region Fields

    /**
     * Node that owns the lane and writes its snapshot.
     */
    private final NodeIdentity author = NodeIdentity.generate();

    /**
     * Node of the first reviewer.
     */
    private final NodeIdentity reviewerOne = NodeIdentity.generate();

    /**
     * Node of the second reviewer.
     */
    private final NodeIdentity reviewerTwo = NodeIdentity.generate();

    /**
     * The projections that judge and apply every entry together.
     */
    private final Projections view = new Projections(new ProjectId(PROJECT));

    /**
     * The announced lane of the author.
     */
    private final WorkIntent lane;

    /**
     * Review grant of the first reviewer.
     */
    private final LaneGrant grantOne;

    /**
     * Review grant of the second reviewer.
     */
    private final LaneGrant grantTwo;

    /**
     * Review grant of a third reviewer who may not join a dispute.
     */
    private final LaneGrant grantThree;

    /**
     * Last sequence number handed to an entry.
     */
    private long sequence;

    // endregion

    // region Tests

    /**
     * Two disagreeing verdicts leave the snapshot disputed and the lane moved on to version 2.
     */
    @Test
    void theRejectionOfADisputeReopensTheLaneOnceAndTheSnapshotIsDisputed() throws Exception {
        dispute();

        assertEquals(TaskCompletionState.REVIEW_DISPUTED, state());
        assertEquals(List.of(SNAPSHOT_ID), view.taskCompletionProjection().disputedSnapshots());
        assertEquals(2, laneVersion(), "the rejection moved the lane on");
    }

    /**
     * The rejecting reviewer can accept on its own grant after the dispute, ending accepted with both verdicts accepting
     * and the rejection withdrawn.
     */
    @Test
    void theRejectingReviewerAcceptsOnItsOwnGrantAfterTheRejectionMovedTheLaneOn() throws Exception {
        dispute();

        write(reviewerTwo, PredictionEventType.REVIEW_VALIDATION_RECORDED, verdict(grantTwo, ACCEPTED));

        assertEquals(TaskCompletionState.REVIEW_ACCEPTED, state());
        assertTrue(view.taskCompletionProjection().everDisputed(SNAPSHOT_ID));
        assertEquals(Map.of(REVIEWER_ONE, ACCEPTED, REVIEWER_TWO, ACCEPTED),
                view.taskCompletionProjection().verdicts(SNAPSHOT_ID));
        assertEquals(ACCEPTED, view.workGroupProjection().reviewValidationForGrant(grantTwo.grantId())
                .orElseThrow().result());
        assertEquals(2, laneVersion());
        assertTrue(view.taskCompletionProjection().rejectionWithdrawn(
                view.taskCompletionProjection().findSnapshotById(SNAPSHOT).orElseThrow(), laneVersion()));
    }

    /**
     * The accepting reviewer can reject during the dispute, ending rejected without reopening the lane again.
     */
    @Test
    void theAcceptingReviewerRejectsWithoutReopeningTheLaneASecondTime() throws Exception {
        dispute();

        write(reviewerOne, PredictionEventType.REVIEW_VALIDATION_RECORDED, verdict(grantOne, REJECTED));

        assertEquals(TaskCompletionState.REVIEW_REJECTED, state());
        assertEquals(2, laneVersion(), "the correction was already under way");
        assertEquals(WorkIntent.Status.ANNOUNCED,
                view.collaborationProjection().intent(lane.intentId()).orElseThrow().status());
    }

    /**
     * A reviewer cannot replace an acceptance when the snapshot is not disputed.
     */
    @Test
    void aReviewerCannotReplaceItsVerdictWhenTheSnapshotIsNotDisputed() throws Exception {
        write(author, PredictionEventType.WORK_GROUP_CREATED,
                CollaborationCodec.encodeWorkGroup(new WorkGroup(GROUP, PROJECT, "goal", "acceptance", 1,
                        WorkGroup.Status.ACTIVE)));
        write(author, PredictionEventType.WORK_INTENT_ANNOUNCED, CollaborationCodec.encodeIntent(lane));
        write(author, PredictionEventType.TASK_SNAPSHOT_CREATED, snapshot());
        grant(reviewerOne, grantOne);
        write(reviewerOne, PredictionEventType.REVIEW_VALIDATION_RECORDED, verdict(grantOne, ACCEPTED));

        assertEquals(ALREADY_RECORDED,
                refusal(reviewerOne, verdict(grantOne, REJECTED)));
        assertEquals(TaskCompletionState.REVIEW_ACCEPTED, state());
        assertEquals(1, laneVersion());
    }

    /**
     * A rejection with no dispute cannot be taken back.
     */
    @Test
    void aSoleRejectionCannotBeTakenBack() throws Exception {
        write(author, PredictionEventType.WORK_GROUP_CREATED,
                CollaborationCodec.encodeWorkGroup(new WorkGroup(GROUP, PROJECT, "goal", "acceptance", 1,
                        WorkGroup.Status.ACTIVE)));
        write(author, PredictionEventType.WORK_INTENT_ANNOUNCED, CollaborationCodec.encodeIntent(lane));
        write(author, PredictionEventType.TASK_SNAPSHOT_CREATED, snapshot());
        grant(reviewerOne, grantOne);
        write(reviewerOne, PredictionEventType.REVIEW_VALIDATION_RECORDED, verdict(grantOne, REJECTED));
        assertEquals(TaskCompletionState.REVIEW_REJECTED, state());

        assertEquals(ALREADY_RECORDED, refusal(reviewerOne, verdict(grantOne, ACCEPTED)));
        assertEquals(TaskCompletionState.REVIEW_REJECTED, state());
    }

    /**
     * A third reviewer cannot vote on a dispute and the verdicts stay as they were.
     */
    @Test
    void aThirdReviewerCannotJoinTheDisputeAndAGrantNeverVotedOnStaysStale() throws Exception {
        dispute();
        grant(reviewerOne, grantThree);

        String refused = refusal(reviewerOne, verdict(grantThree, ACCEPTED));

        assertEquals(ALREADY_RECORDED, refused);
        assertEquals(TaskCompletionState.REVIEW_DISPUTED, state());
        assertEquals(Map.of(REVIEWER_ONE, ACCEPTED, REVIEWER_TWO, REJECTED),
                view.taskCompletionProjection().verdicts(SNAPSHOT_ID));
    }

    /**
     * A verdict written on the grant of another reviewer is refused as a binding mismatch and leaves that grant result.
     */
    @Test
    void aReviewerCannotReplaceTheVerdictOfAnotherReviewersGrant() throws Exception {
        dispute();

        // Reviewer one's node writes a verdict on reviewer two's grant, claiming to be reviewer one.
        var forged = new ReviewValidationPayload(grantTwo.grantId(), GROUP, lane.intentId(),
                REVIEWER_ONE, 1, lane.taskId(), SNAPSHOT, ACCEPTED, "", OWNER_AGENT);
        String refused = refusal(reviewerOne, forged.encode());

        assertEquals("REVIEW_GRANT_BINDING_MISMATCH", refused);
        assertEquals(TaskCompletionState.REVIEW_DISPUTED, state());
        assertEquals(REJECTED, view.workGroupProjection().reviewValidationForGrant(grantTwo.grantId())
                .orElseThrow().result());
    }

    /**
     * A reviewer cannot replace a verdict after the snapshot is integrated.
     */
    @Test
    void aReplacementAfterTheIntegrationIsRefused() throws Exception {
        dispute();
        write(reviewerTwo, PredictionEventType.REVIEW_VALIDATION_RECORDED, verdict(grantTwo, ACCEPTED));
        write(author, PredictionEventType.TASK_INTEGRATED, snapshot());
        assertEquals(TaskCompletionState.INTEGRATED, state());

        assertEquals(ALREADY_RECORDED, refusal(reviewerTwo, verdict(grantTwo, REJECTED)));
        assertEquals(TaskCompletionState.INTEGRATED, state());
    }

    // endregion

    // region Helpers

    /**
     * Creates the lane and the three grants.
     */
    DisputedReviewAdmissionTest() throws Exception {
        var intentId = UUID.randomUUID();
        lane = new WorkIntent(intentId, PROJECT, OWNER_AGENT, "codex", UUID.randomUUID(), "goal", "acceptance", "base",
                List.of(ResourceSelector.pathExact("src/a.py")), 1, GROUP, WorkIntent.defaultAuthorityLineage(intentId),
                WorkIntent.Status.ANNOUNCED);
        grantOne = new LaneGrant(UUID.randomUUID(), GROUP, intentId, REVIEWER_ONE, 1, true, SNAPSHOT);
        grantTwo = new LaneGrant(UUID.randomUUID(), GROUP, intentId, REVIEWER_TWO, 1, true, SNAPSHOT);
        grantThree = new LaneGrant(UUID.randomUUID(), GROUP, intentId, "agt-r3", 1, true, SNAPSHOT);
    }

    /**
     * Builds the next signed entry in sequence.
     */
    private PredictionEvent entry(NodeIdentity signer, PredictionEventType type, byte[] payload) throws Exception {
        sequence++;
        return PredictionEvent.create(PROJECT, UUID.randomUUID(), sequence, type, signer.nodeId(), payload,
                new byte[32], signer, sequence);
    }

    /** What the signer's own computer does: judges the entry as its own, then applies it. */
    private void write(NodeIdentity signer, PredictionEventType type, byte[] payload) throws Exception {
        PredictionEvent event = entry(signer, type, payload);
        view.check(event, sequence);
        view.apply(event, sequence);
    }

    /** What this computer does with another computer's entry. */
    private void arrive(NodeIdentity signer, PredictionEventType type, byte[] payload) throws Exception {
        PredictionEvent event = entry(signer, type, payload);
        Projections.Arrival arrival = view.arrive(event, sequence);
        assertTrue(arrival.applied(), type + " was not applied: " + arrival);
    }

    /**
     * Builds the snapshot payload under review.
     */
    private byte[] snapshot() {
        var provenance = new SnapshotProvenance(GROUP, lane.intentId(), lane.authorityLineageId(),
                OWNER_AGENT, "session-owner", 1, List.of(), List.of(), List.of("PATH:src/a.py"),
                "refs/synesis/snapshots/" + SNAPSHOT, "integrity", "artifacts");
        return new TaskSnapshotPayload(lane.taskId(), SNAPSHOT, "node", "supervisor", "worker", "session-owner",
                "base", "commit-1", List.of("src/a.py"), List.of(), SNAPSHOT, provenance, true).encode();
    }

    /**
     * Builds a review decision for a grant with a result.
     */
    private byte[] verdict(LaneGrant grant, String result) {
        String reason = ACCEPTED.equals(result) ? "" : "needs work";
        return new ReviewValidationPayload(grant.grantId(), GROUP, lane.intentId(), grant.targetParticipant(), 1,
                lane.taskId(), SNAPSHOT, result, reason, OWNER_AGENT).encode();
    }

    /**
     * Lets a grant be issued by the author and consumed by its reviewer.
     */
    private void grant(NodeIdentity reviewer, LaneGrant grant) throws Exception {
        arrive(author, PredictionEventType.LANE_GRANT_ISSUED, CollaborationCodec.encodeLaneGrant(grant));
        arrive(reviewer, PredictionEventType.LANE_GRANT_CONSUMED, CollaborationCodec.encodeLaneGrant(grant));
    }

    /** The author's lane and snapshot, the two grants, and the two verdicts that disagree. */
    private void dispute() throws Exception {
        write(author, PredictionEventType.WORK_GROUP_CREATED,
                CollaborationCodec.encodeWorkGroup(new WorkGroup(GROUP, PROJECT, "goal", "acceptance", 1,
                        WorkGroup.Status.ACTIVE)));
        write(author, PredictionEventType.WORK_INTENT_ANNOUNCED, CollaborationCodec.encodeIntent(lane));
        write(author, PredictionEventType.TASK_SNAPSHOT_CREATED, snapshot());
        grant(reviewerOne, grantOne);
        grant(reviewerTwo, grantTwo);
        arrive(reviewerOne, PredictionEventType.REVIEW_VALIDATION_RECORDED, verdict(grantOne, ACCEPTED));
        arrive(reviewerTwo, PredictionEventType.REVIEW_VALIDATION_RECORDED, verdict(grantTwo, REJECTED));
    }

    /**
     * Returns the completion state of the snapshot.
     */
    private TaskCompletionState state() {
        return view.taskCompletionProjection().snapshotState(SNAPSHOT).orElseThrow();
    }

    /**
     * Returns the version of the lane.
     */
    private long laneVersion() {
        return view.collaborationProjection().intent(lane.intentId()).orElseThrow().version();
    }

    /**
     * Writes a verdict as the own entry of the signer and returns the refusal message.
     */
    private String refusal(NodeIdentity signer, byte[] payload) {
        return assertThrows(IOException.class, () -> write(signer, PredictionEventType.REVIEW_VALIDATION_RECORDED,
                payload)).getMessage();
    }

    // endregion
}
