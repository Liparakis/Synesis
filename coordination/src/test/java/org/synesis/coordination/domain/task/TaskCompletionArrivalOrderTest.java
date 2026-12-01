package org.synesis.coordination.domain.task;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.synesis.coordination.domain.collaboration.ReviewValidationPayload;
import org.synesis.coordination.domain.identity.SnapshotId;
import org.synesis.coordination.domain.integration.ValidationRefusalPayload;
import org.synesis.coordination.domain.prediction.ApplyMode;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.exception.MissingReferenceException;
import org.synesis.link.identity.NodeIdentity;

/**
 * Entries written on two computers meet in either order and the task completion projection ends in one state.
 */
final class TaskCompletionArrivalOrderTest {

    // region Constants

    /**
     * The participant that owns the snapshot.
     */
    private static final String OWNER = "agt-owner";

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
     * Project ID shared by every event.
     */
    private static final UUID PROJECT = UUID.fromString("20000000-0000-4000-8000-000000000001");

    /**
     * Work group ID of the lane.
     */
    private static final UUID GROUP = UUID.fromString("20000000-0000-4000-8000-000000000002");

    /**
     * Intent ID of the lane.
     */
    private static final UUID LANE = UUID.fromString("20000000-0000-4000-8000-000000000003");

    /**
     * Task ID of the lane.
     */
    private static final UUID TASK = UUID.fromString("20000000-0000-4000-8000-000000000004");

    /**
     * Review grant ID of the first reviewer.
     */
    private static final UUID GRANT_1 = UUID.fromString("20000000-0000-4000-8000-000000000005");

    /**
     * Review grant ID of the second reviewer.
     */
    private static final UUID GRANT_2 = UUID.fromString("20000000-0000-4000-8000-000000000006");

    /**
     * Authority lineage ID of the lane.
     */
    private static final UUID LINEAGE = UUID.fromString("20000000-0000-4000-8000-000000000007");

    /**
     * ID of the snapshot under review.
     */
    private static final String SNAPSHOT = "snap_s1";

    // endregion

    // region Fields

    /**
     * Node that writes the snapshot and integration events.
     */
    private final NodeIdentity writer = NodeIdentity.generate();

    /**
     * Node that signs the first reviewer's verdict.
     */
    private final NodeIdentity reviewerOne = NodeIdentity.generate();

    /**
     * Node that signs the second reviewer's verdict.
     */
    private final NodeIdentity reviewerTwo = NodeIdentity.generate();

    /**
     * Last sequence number handed to an event.
     */
    private long sequence;

    // endregion

    // region Tests

    /**
     * One acceptance and one rejection leave the snapshot disputed, with the dispute listing both verdicts, in either
     * order.
     */
    @Test
    void twoReviewersWhoDisagreeEndDisputedInEitherOrder() throws Exception {
        PredictionEvent created = snapshotEvent();
        PredictionEvent accepted = verdict(reviewerOne, GRANT_1, REVIEWER_ONE, ACCEPTED);
        PredictionEvent rejected = verdict(reviewerTwo, GRANT_2, REVIEWER_TWO, REJECTED);

        TaskCompletionProjection firstOrder = with(created, accepted, rejected);
        TaskCompletionProjection secondOrder = with(created, rejected, accepted);

        for (TaskCompletionProjection projection : List.of(firstOrder, secondOrder)) {
            assertEquals(TaskCompletionState.REVIEW_DISPUTED, state(projection).orElseThrow());
            assertEquals(TaskCompletionState.REVIEW_DISPUTED, projection.taskState(TASK));
            assertEquals(Map.of(REVIEWER_ONE, ACCEPTED, REVIEWER_TWO, REJECTED),
                    projection.reviewDispute(new SnapshotId(SNAPSHOT)));
            assertTrue(projection.eligibleSnapshots().isEmpty());
        }
    }

    /**
     * Two acceptances leave the snapshot accepted with no dispute in either order.
     */
    @Test
    void twoAcceptancesEndAcceptedAndHaveNoDispute() throws Exception {
        PredictionEvent created = snapshotEvent();
        PredictionEvent first = verdict(reviewerOne, GRANT_1, REVIEWER_ONE, ACCEPTED);
        PredictionEvent second = verdict(reviewerTwo, GRANT_2, REVIEWER_TWO, ACCEPTED);

        TaskCompletionProjection firstOrder = with(created, first, second);
        TaskCompletionProjection secondOrder = with(created, second, first);

        for (TaskCompletionProjection projection : List.of(firstOrder, secondOrder)) {
            assertEquals(TaskCompletionState.REVIEW_ACCEPTED, state(projection).orElseThrow());
            assertTrue(projection.reviewDispute(new SnapshotId(SNAPSHOT)).isEmpty());
        }
    }

    /**
     * A verdict arriving before its snapshot is held back on arrival and ignored on replay, then applies after the
     * snapshot arrives.
     */
    @Test
    void aVerdictBeforeItsSnapshotIsHeldBackOnArrivalAndSilentOnReplay() throws Exception {
        PredictionEvent created = snapshotEvent();
        PredictionEvent accepted = verdict(reviewerOne, GRANT_1, REVIEWER_ONE, ACCEPTED);
        var projection = new TaskCompletionProjection();

        MissingReferenceException held = assertThrows(MissingReferenceException.class,
                () -> projection.validate(accepted, ApplyMode.ARRIVAL));
        assertTrue(held instanceof CoordinationException);
        assertTrue(state(projection).isEmpty());
        assertDoesNotThrow(() -> projection.apply(accepted));
        assertTrue(state(projection).isEmpty());
        assertTrue(projection.reviewDispute(new SnapshotId(SNAPSHOT)).isEmpty());

        var afterHold = new TaskCompletionProjection();
        assertThrows(MissingReferenceException.class, () -> afterHold.validate(accepted, ApplyMode.ARRIVAL));
        assertTrue(state(afterHold).isEmpty());
        arrive(afterHold, created);
        arrive(afterHold, accepted);
        assertEquals(state(with(created, accepted)), state(afterHold));
        assertEquals(TaskCompletionState.REVIEW_ACCEPTED, state(afterHold).orElseThrow());
    }

    /**
     * An integrated snapshot stays integrated whether a rejecting verdict arrives before or after the integration.
     */
    @Test
    void anIntegrationOutranksALateRejectedVerdictInEitherOrder() throws Exception {
        PredictionEvent created = snapshotEvent();
        PredictionEvent accepted = verdict(reviewerOne, GRANT_1, REVIEWER_ONE, ACCEPTED);
        PredictionEvent integrated = event(writer, PredictionEventType.TASK_INTEGRATED, snapshot().encode());
        PredictionEvent rejected = verdict(reviewerTwo, GRANT_2, REVIEWER_TWO, REJECTED);

        TaskCompletionProjection firstOrder = with(created, accepted, integrated, rejected);
        TaskCompletionProjection secondOrder = with(created, accepted, rejected, integrated);

        for (TaskCompletionProjection projection : List.of(firstOrder, secondOrder)) {
            assertEquals(TaskCompletionState.INTEGRATED, state(projection).orElseThrow());
            assertEquals(TaskCompletionState.INTEGRATED, projection.taskState(TASK));
        }
    }

    /**
     * A validation refusal wins over a second accepting verdict in either order and is recorded.
     */
    @Test
    void aValidationRefusalOutranksASecondVerdictInEitherOrder() throws Exception {
        PredictionEvent created = snapshotEvent();
        PredictionEvent first = verdict(reviewerOne, GRANT_1, REVIEWER_ONE, ACCEPTED);
        PredictionEvent second = verdict(reviewerTwo, GRANT_2, REVIEWER_TWO, ACCEPTED);
        PredictionEvent refused = event(writer, PredictionEventType.INTEGRATION_VALIDATION_REFUSED,
                new ValidationRefusalPayload("att_1", SNAPSHOT, TASK, GROUP, LINEAGE, 1, LANE, 1, OWNER,
                        "integration", "[\"git\"]", ".", "non_zero_exit", 1, "FAIL").encode());

        TaskCompletionProjection firstOrder = with(created, first, refused, second);
        TaskCompletionProjection secondOrder = with(created, first, second, refused);

        for (TaskCompletionProjection projection : List.of(firstOrder, secondOrder)) {
            assertEquals(TaskCompletionState.VALIDATION_REFUSED, state(projection).orElseThrow());
            assertTrue(projection.validationRefusal(SNAPSHOT).isPresent());
        }
    }

    /**
     * Plain validation of a second verdict after an acceptance is refused as already recorded.
     */
    @Test
    void checkingASecondVerdictAfterAnAcceptanceStillRefuses() throws Exception {
        PredictionEvent created = snapshotEvent();
        PredictionEvent accepted = verdict(reviewerOne, GRANT_1, REVIEWER_ONE, ACCEPTED);
        PredictionEvent second = verdict(reviewerTwo, GRANT_2, REVIEWER_TWO, REJECTED);
        TaskCompletionProjection projection = with(created, accepted);

        CoordinationException refused = assertThrows(CoordinationException.class, () -> projection.validate(second));
        assertEquals("REVIEW_DECISION_ALREADY_RECORDED", refused.getMessage());
        assertEquals(TaskCompletionState.REVIEW_ACCEPTED, state(projection).orElseThrow());
        assertTrue(projection.reviewDispute(new SnapshotId(SNAPSHOT)).isEmpty());
    }

    // endregion

    // region Helpers

    /**
     * Creates the test with its three node identities.
     */
    TaskCompletionArrivalOrderTest() throws Exception {
    }

    /**
     * Builds the next signed event in sequence.
     */
    private PredictionEvent event(NodeIdentity signer, PredictionEventType type, byte[] payload) throws Exception {
        sequence++;
        return PredictionEvent.create(PROJECT, UUID.randomUUID(), sequence, type, signer.nodeId(), payload,
                new byte[32], signer, sequence);
    }

    /**
     * Builds the snapshot payload under review.
     */
    private static TaskSnapshotPayload snapshot() {
        var provenance = new SnapshotProvenance(GROUP, LANE, LINEAGE, OWNER,
                "session-owner", 1, List.of(), List.of(), List.of("PATH:src/a.py"),
                "refs/synesis/snapshots/" + SNAPSHOT, "integrity", "artifacts");
        return new TaskSnapshotPayload(TASK, SNAPSHOT, "node", "supervisor", "worker", "session-owner", "base",
                "commit-1", List.of("src/a.py"), List.of(), SNAPSHOT, provenance, true);
    }

    /**
     * Builds the snapshot-created event.
     */
    private PredictionEvent snapshotEvent() throws Exception {
        return event(writer, PredictionEventType.TASK_SNAPSHOT_CREATED, snapshot().encode());
    }

    /**
     * Builds a review-validation event with a result, giving a reason unless it is accepted.
     */
    private PredictionEvent verdict(NodeIdentity signer, UUID grant, String reviewer, String result)
            throws Exception {
        String reason = ACCEPTED.equals(result) ? "" : "needs work";
        return event(signer, PredictionEventType.REVIEW_VALIDATION_RECORDED,
                new ReviewValidationPayload(grant, GROUP, LANE, reviewer, 1, TASK, SNAPSHOT, result, reason,
                        OWNER).encode());
    }

    /**
     * Validates an event as an arrival and applies it.
     */
    private static void arrive(TaskCompletionProjection projection, PredictionEvent event) throws IOException {
        projection.validate(event, ApplyMode.ARRIVAL);
        projection.apply(event);
    }

    /**
     * Builds a projection by letting the given events arrive in order.
     */
    private static TaskCompletionProjection with(PredictionEvent... events) throws IOException {
        var projection = new TaskCompletionProjection();
        for (PredictionEvent event : events) {
            arrive(projection, event);
        }
        return projection;
    }

    /**
     * Returns the completion state of the snapshot.
     */
    private static Optional<TaskCompletionState> state(TaskCompletionProjection projection) {
        return projection.snapshotState(SNAPSHOT);
    }

    // endregion
}
