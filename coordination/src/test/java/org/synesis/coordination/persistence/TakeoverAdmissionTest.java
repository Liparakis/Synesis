package org.synesis.coordination.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.synesis.coordination.domain.capability.CapabilityActorScope;
import org.synesis.coordination.domain.collaboration.CollaborationCodec;
import org.synesis.coordination.domain.collaboration.LaneContinuation;
import org.synesis.coordination.domain.collaboration.LaneGrant;
import org.synesis.coordination.domain.collaboration.Participant;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.ReviewAdmissionRules;
import org.synesis.coordination.domain.collaboration.ReviewValidationPayload;
import org.synesis.coordination.domain.collaboration.WorkGroup;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.domain.identity.LaneGrantId;
import org.synesis.coordination.domain.identity.ProjectId;
import org.synesis.coordination.domain.collaboration.CoordinationRequest;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.domain.task.SnapshotProvenance;
import org.synesis.coordination.domain.task.TaskCompletionState;
import org.synesis.coordination.domain.task.TaskSnapshotPayload;
import org.synesis.link.identity.NodeIdentity;

/**
 * A takeover of another computer's lane is admitted from a snapshot or the base of that lane with no recovery hold, is
 * refused for the taker's own computer's lane or with a reference or actor scope that cannot be right, and ends the
 * source lane wherever it arrives; a review grant revoked by a stalled computer cannot take a verdict (ADR-0098 step
 * 7, designer items 2, 9 to 11 and 17).
 */
final class TakeoverAdmissionTest {

    // region Constants

    /**
     * The participant that owns the lane that gets taken over.
     */
    private static final String OWNER_AGENT = "agt-owner";

    /**
     * The participant that takes the lane over.
     */
    private static final String TAKER_AGENT = "agt-taker";

    /**
     * A second participant that also takes the lane over.
     */
    private static final String SECOND_AGENT = "agt-second";

    /**
     * The accepting review result.
     */
    private static final String ACCEPTED = "ACCEPTED";

    /**
     * Project ID shared by every entry.
     */
    private static final UUID PROJECT = UUID.fromString("60000000-0000-4000-8000-000000000001");

    /**
     * Work group ID of the lane.
     */
    private static final UUID GROUP = UUID.fromString("60000000-0000-4000-8000-000000000002");

    /**
     * ID of the snapshot the lane published.
     */
    private static final String SNAPSHOT = "snap_takeover";

    /**
     * The base commit of the lane.
     */
    private static final String BASE = "base-commit";

    // endregion

    // region Fields

    /**
     * Node of the computer that owns the lane and is away.
     */
    private final NodeIdentity away = NodeIdentity.generate();

    /**
     * Node of the computer that takes the lane over.
     */
    private final NodeIdentity taker = NodeIdentity.generate();

    /**
     * Node of the reviewer.
     */
    private final NodeIdentity reviewer = NodeIdentity.generate();

    /**
     * The projections that judge and apply every entry together.
     */
    private final Projections view = new Projections(new ProjectId(PROJECT));

    /**
     * The lane of the away computer.
     */
    private final WorkIntent lane;

    /**
     * Last sequence number handed to an entry.
     */
    private long sequence;

    // endregion

    // region Tests

    /**
     * A takeover from the last snapshot is admitted, ends the source lane, detaches its owner and activates the taker.
     */
    @Test
    void aTakeoverFromTheLastSnapshotIsAdmittedWithNoRecoveryHold() throws Exception {
        awayWorksOnALane(false);
        assertEquals(Participant.State.ACTIVE, view.collaborationProjection().participantState(OWNER_AGENT).orElseThrow());

        LaneContinuation continuation = takeover(LaneContinuation.TAKEOVER_FROM_SNAPSHOT + SNAPSHOT);
        assertTrue(continuation.takeover());
        write(taker, PredictionEventType.LANE_CONTINUATION_ACCEPTED, CollaborationCodec.encodeContinuation(continuation));

        assertEquals(continuation.targetIntent().intentId(),
                view.collaborationProjection().successorIntent(lane.intentId()).orElseThrow());
        assertTrue(view.collaborationProjection().intent(lane.intentId()).isEmpty(), "the source lane ended");
        assertTrue(view.collaborationProjection().intent(continuation.targetIntent().intentId()).isPresent());
        assertEquals(Participant.State.DETACHED, view.collaborationProjection().participantState(OWNER_AGENT).orElseThrow());
        assertEquals(Participant.State.ACTIVE, view.collaborationProjection().participantState(TAKER_AGENT).orElseThrow());
        assertTrue(view.collaborationProjection().lane(lane.intentId()).isPresent(), "an ended lane is still named");
    }

    /**
     * A takeover from the lane base is admitted.
     */
    @Test
    void aTakeoverFromTheLanesBaseIsAdmitted() throws Exception {
        awayWorksOnALane(false);

        write(taker, PredictionEventType.LANE_CONTINUATION_ACCEPTED,
                CollaborationCodec.encodeContinuation(takeover(LaneContinuation.TAKEOVER_FROM_BASE + BASE)));

        assertTrue(view.collaborationProjection().successorIntent(lane.intentId()).isPresent());
    }

    /**
     * A takeover written by the computer that owns the lane is refused and the lane stays.
     */
    @Test
    void aTakeoverIsRefusedForTheTakersOwnComputersLane() throws Exception {
        awayWorksOnALane(false);

        assertEquals("TAKEOVER_SOURCE_NOT_ANOTHER_COMPUTERS",
                refusal(away, takeover(LaneContinuation.TAKEOVER_FROM_SNAPSHOT + SNAPSHOT)));

        assertTrue(view.collaborationProjection().intent(lane.intentId()).isPresent());
        assertTrue(view.collaborationProjection().successorIntent(lane.intentId()).isEmpty());
    }

    /**
     * A takeover whose reference names an unknown snapshot or another base is refused.
     */
    @Test
    void aTakeoverWhoseReferenceNamesNeitherASnapshotOfTheLaneNorItsBaseIsRefused() throws Exception {
        awayWorksOnALane(false);

        assertEquals("TAKEOVER_REFERENCE_INVALID", refusal(taker, takeover(LaneContinuation.TAKEOVER_FROM_SNAPSHOT + "snap_unknown")));
        assertEquals("TAKEOVER_REFERENCE_INVALID", refusal(taker, takeover(LaneContinuation.TAKEOVER_FROM_BASE + "other-base")));
        assertTrue(view.collaborationProjection().successorIntent(lane.intentId()).isEmpty());
    }

    /**
     * A takeover that carries actor scopes is refused.
     */
    @Test
    void aTakeoverCarryingActorScopesIsRefused() throws Exception {
        awayWorksOnALane(false);
        var scope = new CapabilityActorScope("n", "sup", "wrk", "ses");

        assertEquals("TAKEOVER_ACTOR_SCOPE_INVALID",
                refusal(taker, takeover(LaneContinuation.TAKEOVER_FROM_SNAPSHOT + SNAPSHOT, scope, scope)));
    }

    /**
     * A recovery continuation of a lane with no recovery hold is refused.
     */
    @Test
    void aRecoveryContinuationOfALaneNobodyHoldsIsStillRefused() throws Exception {
        awayWorksOnALane(false);

        assertEquals("RECOVERY_NOT_HELD", refusal(taker, takeover("/some/recovery#hash")));
    }

    /**
     * A takeover arriving from another computer ends the source lane, detaches its owner and names the successor.
     */
    @Test
    void aTakeoverStandsOnEveryComputerItArrivesOnAndDetachesTheSourceOwner() throws Exception {
        awayWorksOnALane(true);
        LaneContinuation continuation = takeover(LaneContinuation.TAKEOVER_FROM_SNAPSHOT + SNAPSHOT);

        arrive(taker, PredictionEventType.LANE_CONTINUATION_ACCEPTED, CollaborationCodec.encodeContinuation(continuation));

        assertTrue(view.collaborationProjection().intent(lane.intentId()).isEmpty());
        assertEquals(Participant.State.DETACHED, view.collaborationProjection().participantState(OWNER_AGENT).orElseThrow());
        assertEquals(continuation.targetIntent().intentId(),
                view.collaborationProjection().successorIntent(lane.intentId()).orElseThrow());
    }

    /**
     * A second takeover of an already taken lane arrives beside the first and both successors stand.
     */
    @Test
    void aTakeoverOfAnAlreadyTakenLaneArrivesBesideTheFirstWithoutEndingItTwice() throws Exception {
        awayWorksOnALane(true);
        arrive(taker, PredictionEventType.LANE_CONTINUATION_ACCEPTED,
                CollaborationCodec.encodeContinuation(takeover(LaneContinuation.TAKEOVER_FROM_SNAPSHOT + SNAPSHOT)));
        var second = NodeIdentity.generate();
        var targetId = UUID.randomUUID();
        var other = new WorkIntent(targetId, PROJECT, SECOND_AGENT, "codex", lane.taskId(), lane.goal(),
                lane.acceptance(), "b", lane.selectors(), 2, GROUP, lane.authorityLineageId(), WorkIntent.Status.ANNOUNCED,
                lane.role(), lane.reviewTargetSelectors(), lane.knownDependencies());
        var again = new LaneContinuation(UUID.randomUUID(), lane.intentId(), other, OWNER_AGENT, SECOND_AGENT, 1,
                LaneContinuation.TAKEOVER_FROM_BASE + BASE);

        arrive(second, PredictionEventType.LANE_CONTINUATION_ACCEPTED, CollaborationCodec.encodeContinuation(again));

        assertTrue(view.collaborationProjection().intent(targetId).isPresent(), "both successors stand");
    }

    /**
     * Designer item 18 case 5: two computers apart took one lane over; the lane's pending review request went to the
     * taker whose continuation arrived first. It follows the lower node's taker now, in either order.
     */
    @Test
    void theReviewRequestOfALaneTakenTwiceFollowsTheLowerNodesTakerInEitherOrder() throws Exception {
        var second = NodeIdentity.generate();
        byte[] group = CollaborationCodec.encodeWorkGroup(new WorkGroup(GROUP, PROJECT, "goal", "acceptance", 1, WorkGroup.Status.ACTIVE));
        var review = new CoordinationRequest(UUID.randomUUID(), PROJECT, "agt-rev", OWNER_AGENT, lane.intentId(),
                CoordinationRequest.Kind.REVIEW, "please review", CoordinationRequest.Status.PENDING);
        LaneContinuation byTaker = takeover(LaneContinuation.TAKEOVER_FROM_SNAPSHOT + SNAPSHOT);
        var other = new WorkIntent(UUID.randomUUID(), PROJECT, SECOND_AGENT, "codex", lane.taskId(), lane.goal(),
                lane.acceptance(), "b", lane.selectors(), 2, GROUP, lane.authorityLineageId(), WorkIntent.Status.ANNOUNCED,
                lane.role(), lane.reviewTargetSelectors(), lane.knownDependencies());
        var bySecond = new LaneContinuation(UUID.randomUUID(), lane.intentId(), other, OWNER_AGENT, SECOND_AGENT, 1,
                LaneContinuation.TAKEOVER_FROM_BASE + BASE);
        List<PredictionEvent> before = List.of(entry(away, PredictionEventType.WORK_GROUP_CREATED, group),
                entry(away, PredictionEventType.WORK_INTENT_ANNOUNCED, CollaborationCodec.encodeIntent(lane)),
                entry(away, PredictionEventType.TASK_SNAPSHOT_CREATED, snapshot()),
                entry(away, PredictionEventType.COORDINATION_REQUESTED, CollaborationCodec.encodeRequest(review)));
        PredictionEvent first = entry(taker, PredictionEventType.LANE_CONTINUATION_ACCEPTED, CollaborationCodec.encodeContinuation(byTaker));
        PredictionEvent later = entry(second, PredictionEventType.LANE_CONTINUATION_ACCEPTED, CollaborationCodec.encodeContinuation(bySecond));
        String expected = taker.nodeId().compareTo(second.nodeId()) < 0 ? TAKER_AGENT : SECOND_AGENT;

        for (List<PredictionEvent> takeovers : List.of(List.of(first, later), List.of(later, first))) {
            var computer = new Projections(new ProjectId(PROJECT));
            long position = 0;
            for (PredictionEvent event : java.util.stream.Stream.concat(before.stream(), takeovers.stream()).toList()) {
                assertTrue(computer.arrive(event, ++position).applied(), event.type() + " was not applied");
            }
            CoordinationRequest followed = computer.collaborationProjection().requests().stream()
                    .filter(request -> request.requestId().equals(review.requestId())).findFirst().orElseThrow();
            assertEquals(expected, followed.target(), "the request follows the lower node's taker: " + takeovers);
        }
    }

    /**
     * A revoked review grant no longer holds the review, takes no verdict and leaves the snapshot pending.
     */
    @Test
    void aRevokedReviewGrantNoLongerHoldsTheReviewAndTakesNoVerdict() throws Exception {
        awayWorksOnALane(false);
        LaneGrant grant = reviewGrant();
        assertTrue(ReviewAdmissionRules.holdsReview(view, grant));

        arrive(taker, PredictionEventType.LANE_REVOKED, CollaborationCodec.encodeLaneGrant(grant));

        assertTrue(view.workGroupProjection().grantRevoked(new LaneGrantId(grant.grantId())));
        assertFalse(ReviewAdmissionRules.holdsReview(view, grant));
        assertEquals("REVIEW_GRANT_REVOKED", assertThrows(IOException.class,
                () -> write(reviewer, PredictionEventType.REVIEW_VALIDATION_RECORDED, verdict(grant, ACCEPTED))).getMessage());
        assertEquals(TaskCompletionState.REVIEW_PENDING,
                view.taskCompletionProjection().snapshotState(SNAPSHOT).orElseThrow());
    }

    /**
     * A new reviewer with a new grant is admitted after a revocation and its verdict is accepted.
     */
    @Test
    void aNewReviewerIsAdmittedAfterTheRevocationAndItsVerdictStands() throws Exception {
        awayWorksOnALane(false);
        LaneGrant grant = reviewGrant();
        arrive(taker, PredictionEventType.LANE_REVOKED, CollaborationCodec.encodeLaneGrant(grant));
        var newReviewer = NodeIdentity.generate();
        var replacement = new LaneGrant(UUID.randomUUID(), GROUP, lane.intentId(), "agt-rev2", 1, true, SNAPSHOT);
        arrive(taker, PredictionEventType.LANE_GRANT_ISSUED, CollaborationCodec.encodeLaneGrant(replacement));
        arrive(newReviewer, PredictionEventType.LANE_GRANT_CONSUMED, CollaborationCodec.encodeLaneGrant(replacement));

        write(newReviewer, PredictionEventType.REVIEW_VALIDATION_RECORDED, verdict(replacement, ACCEPTED));

        assertTrue(ReviewAdmissionRules.holdsReview(view, replacement));
        assertEquals(TaskCompletionState.REVIEW_ACCEPTED, view.taskCompletionProjection().snapshotState(SNAPSHOT).orElseThrow());
    }

    /**
     * A verdict written before a revocation arrives stays on its grant and the snapshot stays accepted.
     */
    @Test
    void aVerdictThatWasWrittenBeforeTheRevocationArrivedStandsOnItsGrant() throws Exception {
        awayWorksOnALane(false);
        LaneGrant grant = reviewGrant();
        write(reviewer, PredictionEventType.REVIEW_VALIDATION_RECORDED, verdict(grant, ACCEPTED));

        arrive(taker, PredictionEventType.LANE_REVOKED, CollaborationCodec.encodeLaneGrant(grant));

        assertEquals(ACCEPTED, view.workGroupProjection().reviewValidationForGrant(grant.grantId()).orElseThrow().result());
        assertEquals(TaskCompletionState.REVIEW_ACCEPTED, view.taskCompletionProjection().snapshotState(SNAPSHOT).orElseThrow());
    }

    // endregion

    // region Helpers

    /**
     * Creates the lane of the away computer.
     */
    TakeoverAdmissionTest() throws Exception {
        var intentId = UUID.randomUUID();
        lane = new WorkIntent(intentId, PROJECT, OWNER_AGENT, "codex", UUID.randomUUID(), "goal", "acceptance", BASE,
                List.of(ResourceSelector.pathExact("src/a.py")), 1, GROUP, WorkIntent.defaultAuthorityLineage(intentId),
                WorkIntent.Status.ANNOUNCED);
    }

    /**
     * Builds the next signed entry in sequence.
     */
    private PredictionEvent entry(NodeIdentity signer, PredictionEventType type, byte[] payload) throws Exception {
        sequence++;
        return PredictionEvent.create(PROJECT, UUID.randomUUID(), sequence, type, signer.nodeId(), payload,
                new byte[32], signer, sequence);
    }

    /**
     * Judges an entry as the own entry of the signer, then applies it.
     */
    private void write(NodeIdentity signer, PredictionEventType type, byte[] payload) throws Exception {
        PredictionEvent event = entry(signer, type, payload);
        view.check(event, sequence);
        view.apply(event, sequence);
    }

    /**
     * Lets an entry of another computer arrive and asserts that it was applied.
     */
    private void arrive(NodeIdentity signer, PredictionEventType type, byte[] payload) throws Exception {
        PredictionEvent event = entry(signer, type, payload);
        Projections.Arrival arrival = view.arrive(event, sequence);
        assertTrue(arrival.applied(), type + " was not applied: " + arrival);
    }

    /**
     * Gives the away computer a group, a lane and a snapshot, written by it or arriving from it.
     */
    private void awayWorksOnALane(boolean arriving) throws Exception {
        byte[] group = CollaborationCodec.encodeWorkGroup(new WorkGroup(GROUP, PROJECT, "goal", "acceptance", 1,
                WorkGroup.Status.ACTIVE));
        if (arriving) {
            arrive(away, PredictionEventType.WORK_GROUP_CREATED, group);
            arrive(away, PredictionEventType.WORK_INTENT_ANNOUNCED, CollaborationCodec.encodeIntent(lane));
            arrive(away, PredictionEventType.TASK_SNAPSHOT_CREATED, snapshot());
        } else {
            write(away, PredictionEventType.WORK_GROUP_CREATED, group);
            write(away, PredictionEventType.WORK_INTENT_ANNOUNCED, CollaborationCodec.encodeIntent(lane));
            write(away, PredictionEventType.TASK_SNAPSHOT_CREATED, snapshot());
        }
    }

    /**
     * Builds the snapshot payload the lane published.
     */
    private byte[] snapshot() {
        var provenance = new SnapshotProvenance(GROUP, lane.intentId(), lane.authorityLineageId(),
                OWNER_AGENT, "session-owner", 1, List.of(), List.of(), List.of("PATH:src/a.py"),
                "refs/synesis/snapshots/" + SNAPSHOT, "integrity", "artifacts");
        return new TaskSnapshotPayload(lane.taskId(), SNAPSHOT, "node", "supervisor", "worker", "session-owner",
                BASE, "commit-1", List.of("src/a.py"), List.of(), SNAPSHOT, provenance, true).encode();
    }

    /**
     * Builds a takeover continuation of the lane with a reference and optional actor scopes.
     */
    private LaneContinuation takeover(String reference, CapabilityActorScope source, CapabilityActorScope target) {
        var targetId = UUID.nameUUIDFromBytes(("takeover:" + lane.intentId()).getBytes());
        var successor = new WorkIntent(targetId, PROJECT, TAKER_AGENT, "codex", lane.taskId(), lane.goal(),
                lane.acceptance(), "taker-base", lane.selectors(), lane.version() + 1, GROUP, lane.authorityLineageId(),
                WorkIntent.Status.ANNOUNCED, lane.role(), lane.reviewTargetSelectors(), lane.knownDependencies());
        return new LaneContinuation(UUID.nameUUIDFromBytes(("grant:" + targetId).getBytes()), lane.intentId(), successor,
                OWNER_AGENT, TAKER_AGENT, lane.version(), reference, source, target);
    }

    /**
     * Builds a takeover continuation without actor scopes.
     */
    private LaneContinuation takeover(String reference) {
        return takeover(reference, null, null);
    }

    /**
     * Writes a continuation as the own entry of a writer and returns the refusal message.
     */
    private String refusal(NodeIdentity writer, LaneContinuation continuation) {
        return assertThrows(IOException.class, () -> write(writer, PredictionEventType.LANE_CONTINUATION_ACCEPTED,
                CollaborationCodec.encodeContinuation(continuation))).getMessage();
    }

    /**
     * Issues a review grant from the away computer and lets the reviewer consume it.
     */
    private LaneGrant reviewGrant() throws Exception {
        var grant = new LaneGrant(UUID.randomUUID(), GROUP, lane.intentId(), "agt-rev", 1, true, SNAPSHOT);
        arrive(away, PredictionEventType.LANE_GRANT_ISSUED, CollaborationCodec.encodeLaneGrant(grant));
        arrive(reviewer, PredictionEventType.LANE_GRANT_CONSUMED, CollaborationCodec.encodeLaneGrant(grant));
        return grant;
    }

    /**
     * Builds a review decision for a grant with a result.
     */
    private byte[] verdict(LaneGrant grant, String result) {
        return new ReviewValidationPayload(grant.grantId(), GROUP, lane.intentId(), grant.targetParticipant(), 1,
                lane.taskId(), SNAPSHOT, result, ACCEPTED.equals(result) ? "" : "needs work", OWNER_AGENT).encode();
    }

    // endregion
}
