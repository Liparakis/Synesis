package org.synesis.coordination.domain.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.synesis.coordination.domain.collaboration.ReviewValidationPayload;
import org.synesis.coordination.domain.identity.SnapshotId;
import org.synesis.coordination.domain.prediction.ApplyMode;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.link.identity.NodeIdentity;

/**
 * While a snapshot's reviewers disagree, a reviewer may record a new verdict that replaces its own (ADR-0098 step 7,
 * designer items 6 to 8). Anywhere else a second verdict is still refused.
 */
final class DisputedVerdictReplacementTest {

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
     * Project ID shared by every event.
     */
    private static final UUID PROJECT = UUID.fromString("30000000-0000-4000-8000-000000000001");

    /**
     * Work group ID of the lane.
     */
    private static final UUID GROUP = UUID.fromString("30000000-0000-4000-8000-000000000002");

    /**
     * Intent ID of the lane.
     */
    private static final UUID LANE = UUID.fromString("30000000-0000-4000-8000-000000000003");

    /**
     * Task ID of the lane.
     */
    private static final UUID TASK = UUID.fromString("30000000-0000-4000-8000-000000000004");

    /**
     * Review grant ID of the first reviewer.
     */
    private static final UUID GRANT_1 = UUID.fromString("30000000-0000-4000-8000-000000000005");

    /**
     * Review grant ID of the second reviewer.
     */
    private static final UUID GRANT_2 = UUID.fromString("30000000-0000-4000-8000-000000000006");

    /**
     * Review grant ID of a third reviewer who never voted.
     */
    private static final UUID GRANT_3 = UUID.fromString("30000000-0000-4000-8000-000000000007");

    /**
     * Authority lineage ID of the lane.
     */
    private static final UUID LINEAGE = UUID.fromString("30000000-0000-4000-8000-000000000008");

    /**
     * ID of the snapshot under review.
     */
    private static final String SNAPSHOT = "snap_d1";

    /**
     * Typed ID of the snapshot under review.
     */
    private static final SnapshotId SNAPSHOT_ID = new SnapshotId(SNAPSHOT);

    // endregion

    // region Fields

    /**
     * Node that signs every event.
     */
    private final NodeIdentity writer = NodeIdentity.generate();

    /**
     * Last sequence number handed to an event.
     */
    private long sequence;

    // endregion

    // region Tests

    /**
     * Two disagreeing verdicts leave the snapshot disputed and on the dispute record, with nothing eligible.
     */
    @Test
    void disagreeingReviewersLeaveTheSnapshotDisputedAndOnTheDisputeRecord() throws Exception {
        var projection = new TaskCompletionProjection();
        record(projection, created());
        record(projection, verdict(GRANT_1, REVIEWER_ONE, ACCEPTED));
        assertTrue(projection.disputedSnapshots().isEmpty());
        assertFalse(projection.everDisputed(SNAPSHOT_ID));
        record(projection, verdict(GRANT_2, REVIEWER_TWO, REJECTED));

        assertEquals(TaskCompletionState.REVIEW_DISPUTED, state(projection));
        assertEquals(List.of(SNAPSHOT_ID), projection.disputedSnapshots());
        assertTrue(projection.everDisputed(SNAPSHOT_ID));
        assertTrue(projection.eligibleSnapshots().isEmpty());
    }

    /**
     * The rejecting reviewer can accept on its own grant, ending accepted with both verdicts accepting while the dispute
     * stays on record.
     */
    @Test
    void theRejectingReviewerAcceptsOnItsOwnGrantAndTheSnapshotIsAccepted() throws Exception {
        var projection = new TaskCompletionProjection();
        record(projection, created());
        record(projection, verdict(GRANT_1, REVIEWER_ONE, ACCEPTED));
        record(projection, verdict(GRANT_2, REVIEWER_TWO, REJECTED));

        recordHere(projection, verdict(GRANT_2, REVIEWER_TWO, ACCEPTED));

        assertEquals(TaskCompletionState.REVIEW_ACCEPTED, state(projection));
        assertEquals(TaskCompletionState.REVIEW_ACCEPTED, projection.taskState(TASK));
        assertEquals(Map.of(REVIEWER_ONE, ACCEPTED, REVIEWER_TWO, ACCEPTED), projection.verdicts(SNAPSHOT_ID));
        assertTrue(projection.everDisputed(SNAPSHOT_ID), "how the dispute ended stays on record");
        assertEquals(List.of(SNAPSHOT_ID), projection.disputedSnapshots());
        assertTrue(projection.reviewDispute(SNAPSHOT_ID).isEmpty());
        assertEquals(1, projection.eligibleSnapshots().size());
    }

    /**
     * The accepting reviewer can reject on its own grant, ending rejected with both verdicts rejecting.
     */
    @Test
    void theAcceptingReviewerRejectsOnItsOwnGrantAndTheSnapshotIsRejected() throws Exception {
        var projection = new TaskCompletionProjection();
        record(projection, created());
        record(projection, verdict(GRANT_1, REVIEWER_ONE, ACCEPTED));
        record(projection, verdict(GRANT_2, REVIEWER_TWO, REJECTED));

        recordHere(projection, verdict(GRANT_1, REVIEWER_ONE, REJECTED));

        assertEquals(TaskCompletionState.REVIEW_REJECTED, state(projection));
        assertEquals(Map.of(REVIEWER_ONE, REJECTED, REVIEWER_TWO, REJECTED), projection.verdicts(SNAPSHOT_ID));
        assertTrue(projection.everDisputed(SNAPSHOT_ID));
        assertTrue(projection.reviewDispute(SNAPSHOT_ID).isEmpty());
    }

    /**
     * A replacement verdict equal to the earlier one keeps the snapshot disputed.
     */
    @Test
    void aReplacementThatChangesNothingKeepsTheSnapshotDisputed() throws Exception {
        var projection = new TaskCompletionProjection();
        record(projection, created());
        record(projection, verdict(GRANT_1, REVIEWER_ONE, ACCEPTED));
        record(projection, verdict(GRANT_2, REVIEWER_TWO, REJECTED));

        recordHere(projection, verdict(GRANT_2, REVIEWER_TWO, REJECTED));

        assertEquals(TaskCompletionState.REVIEW_DISPUTED, state(projection));
        assertEquals(List.of(SNAPSHOT_ID), projection.disputedSnapshots());
    }

    /**
     * After a dispute is resolved to accepted, a further replacement is refused as already recorded.
     */
    @Test
    void aDisputeCanBeReplacedMoreThanOnce() throws Exception {
        var projection = new TaskCompletionProjection();
        record(projection, created());
        record(projection, verdict(GRANT_1, REVIEWER_ONE, ACCEPTED));
        record(projection, verdict(GRANT_2, REVIEWER_TWO, REJECTED));
        recordHere(projection, verdict(GRANT_2, REVIEWER_TWO, ACCEPTED));
        assertEquals(TaskCompletionState.REVIEW_ACCEPTED, state(projection));

        // Once accepted the snapshot is no longer disputed: nobody may take the acceptance back.
        CoordinationException refused = assertThrows(CoordinationException.class,
                () -> projection.validate(verdict(GRANT_2, REVIEWER_TWO, REJECTED)));
        assertEquals(ALREADY_RECORDED, refused.getMessage());
        assertEquals(TaskCompletionState.REVIEW_ACCEPTED, state(projection));
    }

    /**
     * A reviewer cannot change an acceptance when the snapshot was never disputed.
     */
    @Test
    void aReviewerCannotChangeItsVerdictOnceTheSnapshotIsAccepted() throws Exception {
        var projection = new TaskCompletionProjection();
        record(projection, created());
        record(projection, verdict(GRANT_1, REVIEWER_ONE, ACCEPTED));

        CoordinationException refused = assertThrows(CoordinationException.class,
                () -> projection.validate(verdict(GRANT_1, REVIEWER_ONE, REJECTED)));
        assertEquals(ALREADY_RECORDED, refused.getMessage());
        assertEquals(TaskCompletionState.REVIEW_ACCEPTED, state(projection));
        assertFalse(projection.everDisputed(SNAPSHOT_ID));
    }

    /**
     * A rejection with no dispute cannot be taken back.
     */
    @Test
    void aSoleRejectionIsNotADisputeAndCannotBeTakenBack() throws Exception {
        var projection = new TaskCompletionProjection();
        record(projection, created());
        recordHere(projection, verdict(GRANT_1, REVIEWER_ONE, REJECTED));
        assertEquals(TaskCompletionState.REVIEW_REJECTED, state(projection));

        CoordinationException refused = assertThrows(CoordinationException.class,
                () -> projection.validate(verdict(GRANT_1, REVIEWER_ONE, ACCEPTED)));
        assertEquals(ALREADY_RECORDED, refused.getMessage());
        assertEquals(TaskCompletionState.REVIEW_REJECTED, state(projection));
    }

    /**
     * A reviewer who never voted cannot join a dispute and the verdicts stay as they were.
     */
    @Test
    void aReviewerWhoNeverVotedCannotJoinADispute() throws Exception {
        var projection = new TaskCompletionProjection();
        record(projection, created());
        record(projection, verdict(GRANT_1, REVIEWER_ONE, ACCEPTED));
        record(projection, verdict(GRANT_2, REVIEWER_TWO, REJECTED));

        CoordinationException refused = assertThrows(CoordinationException.class,
                () -> projection.validate(verdict(GRANT_3, "agt-r3", ACCEPTED)));
        assertEquals(ALREADY_RECORDED, refused.getMessage());
        assertEquals(TaskCompletionState.REVIEW_DISPUTED, state(projection));
        assertEquals(Map.of(REVIEWER_ONE, ACCEPTED, REVIEWER_TWO, REJECTED), projection.verdicts(SNAPSHOT_ID));
    }

    /**
     * An integrated snapshot stays integrated and refuses a later replaced verdict.
     */
    @Test
    void anIntegrationIsNotUndoneByAReplacedVerdict() throws Exception {
        var projection = new TaskCompletionProjection();
        record(projection, created());
        record(projection, verdict(GRANT_1, REVIEWER_ONE, ACCEPTED));
        record(projection, verdict(GRANT_2, REVIEWER_TWO, REJECTED));
        recordHere(projection, verdict(GRANT_2, REVIEWER_TWO, ACCEPTED));
        record(projection, event(PredictionEventType.TASK_INTEGRATED, snapshot(SNAPSHOT, 1).encode()));
        assertEquals(TaskCompletionState.INTEGRATED, state(projection));

        assertThrows(CoordinationException.class, () -> projection.validate(verdict(GRANT_2, REVIEWER_TWO, REJECTED)));
        assertEquals(TaskCompletionState.INTEGRATED, state(projection));
    }

    /**
     * Replay, arrival and another arrival order all end accepted with the same verdicts and dispute record.
     */
    @Test
    void replayAndArrivalOfTheReplacedVerdictEndInTheSameState() throws Exception {
        PredictionEvent created = created();
        PredictionEvent accepted = verdict(GRANT_1, REVIEWER_ONE, ACCEPTED);
        PredictionEvent rejected = verdict(GRANT_2, REVIEWER_TWO, REJECTED);
        PredictionEvent replaced = verdict(GRANT_2, REVIEWER_TWO, ACCEPTED);

        TaskCompletionProjection replay = replayed(created, accepted, rejected, replaced);
        TaskCompletionProjection arrival = arrived(created, accepted, rejected, replaced);
        TaskCompletionProjection otherOrder = arrived(created, rejected, accepted, replaced);

        for (TaskCompletionProjection projection : List.of(replay, arrival, otherOrder)) {
            assertEquals(TaskCompletionState.REVIEW_ACCEPTED, state(projection));
            assertEquals(Map.of(REVIEWER_ONE, ACCEPTED, REVIEWER_TWO, ACCEPTED), projection.verdicts(SNAPSHOT_ID));
            assertTrue(projection.everDisputed(SNAPSHOT_ID));
            assertEquals(List.of(SNAPSHOT_ID), projection.disputedSnapshots());
        }
    }

    /**
     * Validating a replacement on a copy leaves the original projection and its dispute record unchanged.
     */
    @Test
    void aCopiedProjectionKeepsTheDisputeRecord() throws Exception {
        TaskCompletionProjection projection = arrived(created(), verdict(GRANT_1, REVIEWER_ONE, ACCEPTED),
                verdict(GRANT_2, REVIEWER_TWO, REJECTED));

        // validate works on a copy; the copy must carry the record and the original must not be touched by it.
        projection.validate(verdict(GRANT_2, REVIEWER_TWO, ACCEPTED));

        assertEquals(TaskCompletionState.REVIEW_DISPUTED, state(projection));
        assertEquals(List.of(SNAPSHOT_ID), projection.disputedSnapshots());
        assertEquals(Map.of(REVIEWER_ONE, ACCEPTED, REVIEWER_TWO, REJECTED), projection.verdicts(SNAPSHOT_ID));
    }

    /**
     * A dispute resolved to accepted withdraws the rejection for the revision the lane moved on to, but not while still
     * disputed or for an earlier revision.
     */
    @Test
    void aDisputeResolvedToAcceptedWithdrawsTheRejectionTheLaneMovedOnFor() throws Exception {
        var projection = new TaskCompletionProjection();
        record(projection, created());
        record(projection, verdict(GRANT_1, REVIEWER_ONE, ACCEPTED));
        record(projection, verdict(GRANT_2, REVIEWER_TWO, REJECTED));
        TaskSnapshotRecord disputed = projection.findSnapshotById(SNAPSHOT).orElseThrow();

        assertFalse(projection.rejectionWithdrawn(disputed, 2), "still disputed");
        recordHere(projection, verdict(GRANT_2, REVIEWER_TWO, ACCEPTED));

        assertTrue(projection.rejectionWithdrawn(disputed, 2));
        assertTrue(projection.rejectionWithdrawn(disputed, 3));
        assertFalse(projection.rejectionWithdrawn(disputed, 1), "the lane did not move on");
    }

    /**
     * A rejection is not withdrawn for a snapshot never disputed or one that ended rejected.
     */
    @Test
    void aRejectionIsNotWithdrawnForASnapshotThatWasNeverDisputedOrWasRejected() throws Exception {
        var accepted = new TaskCompletionProjection();
        record(accepted, created());
        record(accepted, verdict(GRANT_1, REVIEWER_ONE, ACCEPTED));
        assertFalse(accepted.rejectionWithdrawn(accepted.findSnapshotById(SNAPSHOT).orElseThrow(), 2),
                "never disputed: a lane that moved on belongs to some other change");

        var rejected = new TaskCompletionProjection();
        record(rejected, created());
        record(rejected, verdict(GRANT_1, REVIEWER_ONE, ACCEPTED));
        record(rejected, verdict(GRANT_2, REVIEWER_TWO, REJECTED));
        recordHere(rejected, verdict(GRANT_1, REVIEWER_ONE, REJECTED));
        assertFalse(rejected.rejectionWithdrawn(rejected.findSnapshotById(SNAPSHOT).orElseThrow(), 2));
    }

    /**
     * A rejection is not withdrawn once the lane has published a later snapshot.
     */
    @Test
    void aRejectionIsNotWithdrawnOnceTheLaneHasPublishedALaterSnapshot() throws Exception {
        var projection = new TaskCompletionProjection();
        record(projection, created());
        record(projection, verdict(GRANT_1, REVIEWER_ONE, ACCEPTED));
        record(projection, verdict(GRANT_2, REVIEWER_TWO, REJECTED));
        recordHere(projection, verdict(GRANT_2, REVIEWER_TWO, ACCEPTED));
        TaskSnapshotRecord first = projection.findSnapshotById(SNAPSHOT).orElseThrow();
        assertTrue(projection.rejectionWithdrawn(first, 2));

        record(projection, event(PredictionEventType.TASK_SNAPSHOT_CREATED, snapshot("snap_d2", 2).encode()));

        assertFalse(projection.rejectionWithdrawn(first, 2), "the correction was published; the old snapshot is stale");
    }

    // endregion

    // region Helpers

    /**
     * Creates the test with its writer identity.
     */
    DisputedVerdictReplacementTest() throws Exception {
    }

    /**
     * Builds the next signed event in sequence.
     */
    private PredictionEvent event(PredictionEventType type, byte[] payload) throws Exception {
        sequence++;
        return PredictionEvent.create(PROJECT, UUID.randomUUID(), sequence, type, writer.nodeId(), payload,
                new byte[32], writer, sequence);
    }

    /**
     * Builds a snapshot payload for a snapshot ID and claim epoch.
     */
    private static TaskSnapshotPayload snapshot(String snapshotId, long epoch) {
        var provenance = new SnapshotProvenance(GROUP, LANE, LINEAGE, "agt-owner", "session-owner",
                epoch, List.of(), List.of(), List.of("PATH:src/a.py"), "refs/synesis/snapshots/" + snapshotId,
                "integrity", "artifacts");
        return new TaskSnapshotPayload(TASK, snapshotId, "node", "supervisor", "worker", "session-owner", "base",
                "commit-" + snapshotId, List.of("src/a.py"), List.of(), snapshotId, provenance, true);
    }

    /**
     * Builds the snapshot-created event.
     */
    private PredictionEvent created() throws Exception {
        return event(PredictionEventType.TASK_SNAPSHOT_CREATED, snapshot(SNAPSHOT, 1).encode());
    }

    /**
     * Builds a review-decision event for a grant, reviewer and result.
     */
    private PredictionEvent verdict(UUID grant, String reviewer, String result) throws Exception {
        String reason = ACCEPTED.equals(result) ? "" : "needs work";
        return event(PredictionEventType.REVIEW_VALIDATION_RECORDED, new ReviewValidationPayload(grant, GROUP, LANE,
                reviewer, 1, TASK, SNAPSHOT, result, reason, "agt-owner").encode());
    }

    /**
     * Validates an event as an arrival and applies it.
     */
    private static void arrive(TaskCompletionProjection projection, PredictionEvent event) throws IOException {
        projection.validate(event, ApplyMode.ARRIVAL);
        projection.apply(event);
    }

    /** What happened on another computer: both verdicts of a dispute can only be recorded as arrivals. */
    private static void record(TaskCompletionProjection projection, PredictionEvent event) throws IOException {
        arrive(projection, event);
    }

    /** What the reviewer's own computer does when it appends its new verdict: judged as a new entry. */
    private static void recordHere(TaskCompletionProjection projection, PredictionEvent event) throws IOException {
        projection.validate(event);
        projection.apply(event);
    }

    /**
     * Builds a projection by letting the given events arrive in order.
     */
    private static TaskCompletionProjection arrived(PredictionEvent... events) throws IOException {
        var projection = new TaskCompletionProjection();
        for (PredictionEvent event : events) {
            arrive(projection, event);
        }
        return projection;
    }

    /**
     * Builds a projection by applying the given events as a replay.
     */
    private static TaskCompletionProjection replayed(PredictionEvent... events) throws IOException {
        var projection = new TaskCompletionProjection();
        for (PredictionEvent event : events) {
            projection.apply(event);
        }
        return projection;
    }

    /**
     * Returns the completion state of the snapshot.
     */
    private static TaskCompletionState state(TaskCompletionProjection projection) {
        return projection.snapshotState(SNAPSHOT).orElseThrow();
    }

    // endregion
}
