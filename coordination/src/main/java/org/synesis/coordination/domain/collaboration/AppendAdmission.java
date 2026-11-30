package org.synesis.coordination.domain.collaboration;

import java.io.IOException;
import java.util.Optional;
import java.util.UUID;
import org.synesis.coordination.domain.identity.LaneGrantId;
import org.synesis.coordination.domain.identity.SnapshotId;
import org.synesis.coordination.domain.integration.ImplementationEventPayload;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.domain.task.CompletionPreparedPayload;
import org.synesis.coordination.domain.task.SnapshotProvenance;
import org.synesis.coordination.domain.task.TaskCompletionState;
import org.synesis.coordination.domain.task.TaskSnapshotPayload;
import org.synesis.coordination.domain.task.TaskSnapshotRecord;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.exception.MissingReferenceException;

/**
 * The rules that decide who may claim, act, review, finish or cancel, checked against the projections before an
 * event is written.
 *
 * <p>These rules sit here and not in the services because the service that runs them is not always the one that
 * decides. A member computer runs the services on its copy of the leader's log and proposes the entry; the leader
 * accepts it only if its projections accept it (ADR-0098). A service on one computer can also be working from state
 * that moved since it looked, when it appends without the project append lock. A rule in the projection holds on
 * every entry, wherever it came from. The services keep the same checks as an early answer with a better context;
 * they call the same functions, so there is one rule, not two.</p>
 *
 * <p>The rules are checked at append time only. They are not part of replay: a log that holds an entry from before
 * a rule existed still replays, because replay never asks whether an entry would be admitted today.</p>
 *
 * <p>What is not here is what the log cannot say: who the caller of a tool is (a session binding, not an event
 * field), whether a Git commit or a worktree is what the caller claims, and the shape of an input. Those stay in
 * the services.</p>
 */
public final class AppendAdmission {

    // region Constants

    /**
     * Refusal of a completion or snapshot whose lane is no longer the caller's at the epoch it names.
     */
    private static final String CLAIM_EVIDENCE_STALE = "SNAPSHOT_COMPLETION_EVIDENCE_STALE";

    // region Constructors

    /**
     * Holds only static checks.
     */
    private AppendAdmission() {
    }

    // region Public methods

    /**
     * Refuses the event when it breaks a rule that guards authority.
     *
     * @param event signed event about to be written; the projections have not applied it
     * @param view  projections as they stand before the event
     * @throws IOException with the refusal code when the event is not admitted
     */
    public static void check(PredictionEvent event, ProjectionView view) throws IOException {
        ParticipantAttribution.require(event, view);
        byte[] payload = event.payload();
        switch (event.type()) {
            case WORK_INTENT_ANNOUNCED -> announced(CollaborationCodec.decodeIntent(payload), view);
            case WORK_INTENT_RELEASED -> {
                if (CollaborationCodec.isNoChangeCompletion(payload)) {
                    finishedWithoutChange(CollaborationCodec.decodeNoChangeCompletion(payload), view);
                }
            }
            case COORDINATION_REQUESTED -> requested(CollaborationCodec.decodeRequest(payload), view);
            case COORDINATION_RESPONDED -> responded(CollaborationCodec.decodeResponse(payload), view);
            case LANE_GRANT_ISSUED -> issued(CollaborationCodec.decodeLaneGrant(payload), view);
            case LANE_GRANT_CONSUMED -> consumed(CollaborationCodec.decodeLaneGrant(payload), view);
            case LANE_CONTINUATION_ACCEPTED -> continued(CollaborationCodec.decodeContinuation(payload), view, event.actorNodeId());
            case WORK_GROUP_STATUS_CHANGED -> groupStatusChanged(CollaborationCodec.decodeWorkGroup(payload));
            case REVIEW_VALIDATION_RECORDED -> reviewed(ReviewValidationPayload.decode(payload), view);
            case COMPLETION_PREPARED -> prepared(CompletionPreparedPayload.decode(payload), view);
            case TASK_SNAPSHOT_CREATED -> snapshotted(TaskSnapshotPayload.decode(payload), view);
            case TASK_CANCELLATION_REQUESTED, TASK_CANCELLED -> cancelled(event, view);
            case WORK_TRASHED -> trashed(org.synesis.coordination.domain.trash.TrashEntries.WorkTrashed.decode(payload), view, event.actorNodeId());
            case CAPABILITY_IMPLEMENTATION_PUBLISHED ->
                    published(ImplementationEventPayload.decode(payload), view);
            default -> {
            }
        }
    }

    /**
     * Refuses a grant that no longer points at something its holder can still act on: the lane it names has a
     * successor, or the review snapshot it names is not waiting for this review any more.
     *
     * @param view  projections
     * @param grant the grant as the log holds it
     * @throws IOException with {@code LANE_GRANT_TARGET_STALE} or {@code REVIEW_SNAPSHOT_MISMATCH}
     */
    public static void requireGrantTargetCurrent(ProjectionView view, LaneGrant grant) throws IOException {
        if (grant.snapshotId() == null) {
            if (view.collaborationProjection().successorIntent(grant.targetIntent()).isPresent()) {
                throw new CoordinationException("LANE_GRANT_TARGET_STALE");
            }

            return;
        }

        var snapshotId = grant.snapshot()
                .orElseThrow(() -> new CoordinationException("REVIEW_SNAPSHOT_NOT_FOUND"));
        var snapshot = view.taskCompletionProjection().findSnapshotById(snapshotId)
                .orElseThrow(() -> new CoordinationException("REVIEW_SNAPSHOT_NOT_FOUND"));
        if (!snapshot.reviewRequired() || !snapshot.provenance().workGroupIdentity().equals(grant.group())
                || !snapshot.provenance().laneIdentity().equals(grant.targetIntent()) || !snapshot.provenance()
                .claimEpochIdentity().equals(grant.epoch()) || snapshot.provenance().participantIdentity()
                .equals(grant.targetParticipantIdentity())
                || view.taskCompletionProjection().snapshotState(snapshot.snapshotIdentity())
                .orElse(TaskCompletionState.ACTIVE) != TaskCompletionState.REVIEW_PENDING
                || view.workGroupProjection().reviewValidationForSnapshot(snapshot.snapshotIdentity()).isPresent()) {
            throw new CoordinationException("REVIEW_SNAPSHOT_MISMATCH");
        }
    }

    /**
     * Revalidates a continuation against its source lane: owner, claim epoch, recovery hold and snapshot, work
     * group, grant, and that the successor is not the other side of a review.
     *
     * <p>A takeover (ADR-0098 step 7, designer item 11) needs no recovery hold: its source is another computer's
     * lane, which no session here can fence. It is lawful when another computer introduced the source's owner and its
     * reference names a snapshot of that lane or the lane's base. Whether that computer was away and this one stalled
     * is judged by the taker's computer before it asks; nothing in the log can show it.</p>
     *
     * @param view         projections
     * @param continuation the proposed continuation
     * @param requireGrant whether the grant must already be on the log
     * @param writer       the node that writes the continuation
     * @throws IOException with the refusal code
     */
    public static void requireLawfulContinuation(ProjectionView view, LaneContinuation continuation,
            boolean requireGrant, String writer) throws IOException {
        var collaboration = view.collaborationProjection();
        var source = collaboration.intent(continuation.sourceIntent())
                .orElseThrow(() -> new CoordinationException("CONTINUATION_SOURCE_NOT_FOUND"));
        if (!source.participantIdentity().equals(continuation.sourceOwner())) {
            throw new CoordinationException("CONTINUATION_SOURCE_MISMATCH");
        }

        if (!source.claimEpoch().equals(continuation.claimEpoch())) {
            throw new CoordinationException("CLAIM_EPOCH_STALE");
        }

        if (continuation.takeover()) {
            requireTakeoverSource(view, continuation, source, writer);
        } else {
            boolean recoveryHeld = collaboration.participantState(continuation.sourceOwner())
                    .filter(state -> state == Participant.State.RECOVERY_HELD).isPresent();
            if (!recoveryHeld) {
                throw new CoordinationException("RECOVERY_NOT_HELD");
            }

            if (collaboration.recoverySnapshotReference(continuation.sourceOwner())
                    .filter(continuation.recoverySnapshot()::equals).isEmpty()) {
                throw new CoordinationException("RECOVERY_SNAPSHOT_MISMATCH");
            }
        }
        var group = view.workGroupProjection().group(source.group())
                .orElseThrow(() -> new CoordinationException("WORK_GROUP_NOT_FOUND"));
        if (group.status() != WorkGroup.Status.ACTIVE) {
            throw new CoordinationException("WORK_GROUP_NOT_ACTIVE");
        }

        var grant = view.workGroupProjection().grants().stream()
                .filter(candidate -> candidate.identity().equals(continuation.grant())).findFirst().orElse(null);
        if (grant == null && requireGrant) {
            throw new CoordinationException("LANE_GRANT_NOT_FOUND");
        }

        if (grant != null && (!grant.singleUse() || !grant.epoch().equals(continuation.claimEpoch())
                || !grant.targetParticipantIdentity().equals(continuation.targetOwner()) || !grant.targetIntent()
                .equals(continuation.targetIntent().identity()) || !grant.group().equals(source.group()))) {
            throw new CoordinationException("LANE_GRANT_TARGET_MISMATCH");
        }

        requireRoleIsolation(collaboration, source, continuation);
        requireNoOpenReviewOf(view.workGroupProjection(), source, continuation);
    }

    /**
     * Judges an entry that arrived from another computer's log (ADR-0098 step 4). Its writer judged every rule
     * above against its own view, so only the rules an honest build never breaks are judged again, the ones that
     * make an entry count for nothing (ADR-0100 rows 3 and 5): an entry acting for another node's participant, an
     * integration entry included (ADR-0098 step 5), a self-review, and work trashed by a computer whose lane it was not
     * (ADR-0098 step 7).
     *
     * @param event signed entry of another computer's log
     * @param view  projections as they stand before the entry
     * @throws IOException with the code of the rule broken, or a
     *                     {@link org.synesis.coordination.exception.MissingReferenceException} when the snapshot a
     *                     review names has not arrived
     */
    public static void checkArrival(PredictionEvent event, ProjectionView view) throws IOException {
        ParticipantAttribution.require(event, view);
        if (event.type() == PredictionEventType.REVIEW_VALIDATION_RECORDED) {
            var review = ReviewValidationPayload.decode(event.payload());
            var snapshot = view.taskCompletionProjection().findSnapshotById(review.snapshotIdentity())
                    .orElseThrow(() -> new MissingReferenceException("REVIEW_SNAPSHOT_NOT_FOUND"));
            if (snapshot.provenance().participant().equals(review.targetParticipant())
                    || review.sourceParticipant().equals(review.targetParticipant())) {
                throw new CoordinationException("REVIEW_SELF_APPROVAL_FORBIDDEN");
            }
        }
        if (event.type() == PredictionEventType.WORK_TRASHED) {
            // Only the lane's own computer holds its worktree: an entry from another counts for nothing, the first
            // one to arrive would otherwise stand (ADR-0098 step 7). One naming a lane not arrived yet waits.
            var trashed = org.synesis.coordination.domain.trash.TrashEntries.WorkTrashed.decode(event.payload());
            if (view.collaborationProjection().lane(trashed.laneId()).isEmpty()) {
                throw new MissingReferenceException("TRASH_LANE_NOT_FOUND");
            }

            trashed(trashed, view, event.actorNodeId());
        }
    }

    // region Private helpers

    /**
     * Refuses a takeover whose source is this computer's own lane, or whose reference names neither a snapshot of
     * that lane nor its base, or that carries actor scopes no session here could have given.
     */
    private static void requireTakeoverSource(ProjectionView view, LaneContinuation continuation, WorkIntent source,
            String writer) throws IOException {
        var introducer = view.collaborationProjection().introducingNode(continuation.sourceOwner()).orElse(null);
        if (introducer == null || introducer.equals(writer)) {
            throw new CoordinationException("TAKEOVER_SOURCE_NOT_ANOTHER_COMPUTERS");
        }

        if (continuation.sourceActorScope() != null || continuation.targetActorScope() != null) {
            throw new CoordinationException("TAKEOVER_ACTOR_SCOPE_INVALID");
        }

        var reference = continuation.recoverySnapshot().value();
        boolean namesLane = reference.startsWith(LaneContinuation.TAKEOVER_FROM_BASE)
                ? reference.substring(LaneContinuation.TAKEOVER_FROM_BASE.length()).equals(source.baseCommit())
                : view.taskCompletionProjection().findSnapshotById(reference.substring(LaneContinuation.TAKEOVER_FROM_SNAPSHOT.length()))
                        .filter(snapshot -> snapshot.provenance().authorityLineageId().equals(source.authorityLineageId())).isPresent();
        if (!namesLane) {
            throw new CoordinationException("TAKEOVER_REFERENCE_INVALID");
        }
    }

    /**
     * Refuses a successor that holds an undecided review grant on the source lane. Since a producer
     * may review without a reviewer lane (ADR-0089, amended 2026-10-17), role isolation alone let
     * such a reviewer take over the lane it was reviewing and then accept that lane's snapshot:
     * the owner deciding on its own lane.
     */
    private static void requireNoOpenReviewOf(WorkGroupProjection workGroups, WorkIntent source,
            LaneContinuation continuation) throws IOException {
        boolean reviewing = workGroups.grants().stream()
                .filter(grant -> grant.targetIntent().equals(source.identity()))
                .filter(grant -> grant.targetParticipantIdentity().equals(continuation.targetOwner()))
                .filter(grant -> !workGroups.continuationGrant(grant.identity()) && !workGroups.grantSuperseded(grant.identity()))
                .anyMatch(grant -> workGroups.reviewValidationForGrant(grant.identity()).isEmpty());
        if (reviewing) {
            throw new CoordinationException("REVIEW_SELF_NOT_ALLOWED");
        }
    }

    /**
     * Admits a lane only into an active work group, and a producer's lane only where it may review.
     *
     * @param intent the announced lane
     * @param view   the projections before the entry
     * @throws IOException with the rule it breaks
     */
    private static void announced(WorkIntent intent, ProjectionView view) throws IOException {
        var group = view.workGroupProjection().group(intent.group()).orElse(null);
        if (group != null && group.status() != WorkGroup.Status.ACTIVE) {
            throw new CoordinationException("WORK_GROUP_NOT_ACTIVE");
        }

        ReviewAdmissionRules.requireProducerToReview(view, intent);
    }

    /**
     * Admits a lane's finish without a change only for its current lane and group; a repeat is left to the collaboration projection.
     *
     * @param completion the completion
     * @param view       the projections before the entry
     * @throws IOException with the rule it breaks
     */
    private static void finishedWithoutChange(NoChangeCompletion completion, ProjectionView view)
            throws IOException {
        // A repeat of a recorded completion is a replay; the collaboration projection compares it.
        if (view.collaborationProjection().noChangeCompletion(completion.intentIdentity()).isPresent()) {
            return;
        }

        var intent = LaneCompletionRules.validateNoChangeIntent(view, completion);
        LaneCompletionRules.validateNoChangeGroup(view, intent, completion);
    }

    /**
     * Admits a review request that is lawful, and a handoff offered by the lane's owner to an active participant.
     *
     * @param request the request
     * @param view    the projections before the entry
     * @throws IOException with the rule it breaks
     */
    private static void requested(CoordinationRequest request, ProjectionView view) throws IOException {
        if (request.kind() != CoordinationRequest.Kind.REVIEW && request.kind() != CoordinationRequest.Kind.HANDOFF) {
            return;
        }

        var target = view.collaborationProjection().intent(request.conflictingIntent())
                .orElseThrow(() -> new CoordinationException("INTENT_NOT_FOUND"));
        if (request.kind() == CoordinationRequest.Kind.REVIEW) {
            ReviewAdmissionRules.validateNewReviewRequest(view, request, target);
            return;
        }

        // A handoff is offered by the lane's owner to a participant that is active.
        target.requireOwnedBy(request.requesterIdentity());
        var collaboration = view.collaborationProjection();
        boolean activeTarget = collaboration.participants().stream()
                .anyMatch(participant -> participant.identity().equals(request.targetIdentity())
                        && participant.state() == Participant.State.ACTIVE) || collaboration.activeIntents().stream()
                .anyMatch(candidate -> candidate.participantIdentity().equals(request.targetIdentity()));
        if (!activeTarget) {
            throw new CoordinationException("HANDOFF_TARGET_NOT_ACTIVE");
        }
    }

    /**
     * Admits an answer to a review request only when the review may be approved as answered.
     *
     * @param response the answer
     * @param view     the projections before the entry
     * @throws IOException with the rule it breaks
     */
    private static void responded(CoordinationResponsePayload response, ProjectionView view) throws IOException {
        var request = view.collaborationProjection().requests().stream()
                .filter(candidate -> candidate.identity().equals(response.request())).findFirst().orElse(null);
        if (request != null) {
            ReviewAdmissionRules.validateReviewApproval(view, request, response.status());
        }
    }

    /**
     * A grant a review request produced is issued only to the lane's current owner, for a review that is still
     * lawful. Other grants have no request behind them and nothing to check beyond the work group.
     */
    private static void issued(LaneGrant grant, ProjectionView view) throws IOException {
        Optional<CoordinationRequest> reviewRequest = view.collaborationProjection().requests().stream()
                .filter(request -> request.kind() == CoordinationRequest.Kind.REVIEW)
                .filter(request -> LaneGrant.reviewGrantId(request.requestId()).equals(grant.grantId()))
                .findFirst();
        if (reviewRequest.isEmpty()) {
            return;
        }

        var request = reviewRequest.orElseThrow();
        var intent = view.collaborationProjection().intent(request.conflictingIntent())
                .orElseThrow(() -> new CoordinationException("INTENT_NOT_FOUND"));
        if (view.collaborationProjection().successorIntent(intent.identity()).isPresent()) {
            throw new CoordinationException("REVIEW_TARGET_STALE");
        }

        ReviewAdmissionRules.validateReviewRequest(view, request, intent);
        if (!request.targetIdentity().equals(intent.participantIdentity())) {
            throw new CoordinationException("REVIEW_TARGET_PARTICIPANT_MISMATCH");
        }
    }

    /**
     * Admits the use of a grant that is in the log, unused, and still aimed at a current lane.
     *
     * @param eventGrant the grant as the entry names it
     * @param view       the projections before the entry
     * @throws IOException with the rule it breaks
     */
    private static void consumed(LaneGrant eventGrant, ProjectionView view) throws IOException {
        var id = eventGrant.identity();
        // The grant is read from the log, not trusted from the entry.
        var grant = view.workGroupProjection().grants().stream()
                .filter(candidate -> candidate.identity().equals(id)).findFirst()
                .orElseThrow(() -> new CoordinationException("LANE_GRANT_NOT_FOUND"));
        if (!view.workGroupProjection().grantAvailable(id)) {
            throw new CoordinationException("LANE_GRANT_REPLAYED");
        }

        requireGrantTargetCurrent(view, grant);
    }

    /**
     * Admits a lawful continuation to an announced lane of another participant.
     *
     * @param continuation the continuation
     * @param view         the projections before the entry
     * @param writer       the node that writes the entry
     * @throws IOException with the rule it breaks
     */
    private static void continued(LaneContinuation continuation, ProjectionView view, String writer) throws IOException {
        requireLawfulContinuation(view, continuation, false, writer);
        var target = continuation.targetIntent();
        var source = view.collaborationProjection().intent(continuation.sourceIntent()).orElseThrow();
        if (target.status() != WorkIntent.Status.ANNOUNCED
                || target.participantIdentity().equals(source.participantIdentity())) {
            throw new CoordinationException("CONTINUATION_TARGET_INVALID");
        }
    }

    /**
     * Work is trashed by the computer whose agent's lane it was (ADR-0098 step 7, designer item 13), which holds its
     * worktree: another computer has only what reached it.
     */
    private static void trashed(org.synesis.coordination.domain.trash.TrashEntries.WorkTrashed trashed, ProjectionView view, String writer)
            throws IOException {
        var lane = view.collaborationProjection().lane(trashed.laneId())
                .orElseThrow(() -> new CoordinationException("TRASH_LANE_NOT_FOUND"));
        if (!view.collaborationProjection().introducingNode(lane.participantIdentity()).map(writer::equals).orElse(false)) {
            throw new CoordinationException("TRASH_LANE_NOT_THIS_COMPUTERS");
        }
    }

    /**
     * Refuses a status change back to active.
     *
     * @param update the group as changed
     * @throws IOException {@code GROUP_STATUS_INVALID} for an active status
     */
    private static void groupStatusChanged(WorkGroup update) throws IOException {
        if (update.status() == WorkGroup.Status.ACTIVE) {
            throw new CoordinationException("GROUP_STATUS_INVALID");
        }
    }

    /**
     * Admits a verdict by a reviewer who is not the producer, on the producer's snapshot, under a grant that still stands.
     *
     * @param review the verdict
     * @param view   the projections before the entry
     * @throws IOException with the rule it breaks
     */
    private static void reviewed(ReviewValidationPayload review, ProjectionView view) throws IOException {
        var snapshot = view.taskCompletionProjection().findSnapshotById(review.snapshotIdentity())
                .orElseThrow(() -> new CoordinationException("REVIEW_SNAPSHOT_NOT_FOUND"));
        var producer = snapshot.provenance().participant();
        if (producer.equals(review.targetParticipant()) || review.sourceParticipant()
                .equals(review.targetParticipant())) {
            throw new CoordinationException("REVIEW_SELF_APPROVAL_FORBIDDEN");
        }

        if (!producer.equals(review.sourceParticipant())) {
            throw new CoordinationException("REVIEW_SNAPSHOT_MISMATCH");
        }

        // Another computer released the review while this reviewer's computer was away (ADR-0098 step 7). A verdict
        // written before the release arrived stands beside the new reviewer's; one written after is refused.
        if (view.workGroupProjection().grantRevoked(new LaneGrantId(review.grantId()))) {
            throw new CoordinationException("REVIEW_GRANT_REVOKED");
        }

        // A lane that has moved on is not the one the review was granted for; a reviewer replacing its own verdict
        // speaks of the snapshot it was granted, whatever a rejection did to the lane since (ADR-0098 step 7).
        var replacing = view.workGroupProjection().reviewValidationForGrant(review.grantId()).isPresent()
                && view.taskCompletionProjection().snapshotState(review.snapshotIdentity()).orElse(null) == TaskCompletionState.REVIEW_DISPUTED;
        var lane = view.collaborationProjection().intent(review.targetIntentId()).orElse(null);
        if (!replacing && lane != null && (lane.status() != WorkIntent.Status.ANNOUNCED || lane.version() != review.claimEpoch()
                || !lane.taskId().equals(snapshot.taskId()) || !lane.participant().equals(producer)
                || !lane.authorityLineageId().equals(snapshot.provenance().authorityLineageId()))) {
            throw new CoordinationException("REVIEW_GRANT_STALE");
        }
    }

    /**
     * Admits a prepared completion only for the caller's current lane.
     *
     * @param prepared the prepared completion
     * @param view     the projections before the entry
     * @throws IOException with the rule it breaks
     */
    private static void prepared(CompletionPreparedPayload prepared, ProjectionView view) throws IOException {
        requireCurrentLane(view, prepared.laneIdentity().value(), prepared.claimEpoch(), prepared.taskId());
    }

    /**
     * Admits a snapshot only for the caller's current lane, under its participant, lineage and group.
     *
     * @param snapshot the snapshot
     * @param view     the projections before the entry
     * @throws IOException with the rule it breaks
     */
    private static void snapshotted(TaskSnapshotPayload snapshot, ProjectionView view) throws IOException {
        var provenance = snapshot.provenance();
        var lane = requireCurrentLane(view, provenance.laneId(), provenance.claimEpoch(), snapshot.taskId());
        if (lane != null && (!lane.participant().equals(provenance.participant())
                || !lane.authorityLineageId().equals(provenance.authorityLineageId())
                || !lane.workGroupId().equals(provenance.workGroupId()))) {
            throw new CoordinationException(CLAIM_EVIDENCE_STALE);
        }
    }

    /**
     * Finishing needs a lane that is still the caller's at the epoch it names. A project that never announced a
     * lane uses its task as the lane, and has nothing to check.
     */
    private static WorkIntent requireCurrentLane(ProjectionView view, UUID laneId, long claimEpoch,
            UUID taskId) throws IOException {
        if (!view.collaborationProjection().activated()) {
            return null;
        }

        var lane = view.collaborationProjection().intent(laneId).orElse(null);
        if (lane == null || lane.version() != claimEpoch || !lane.taskId().equals(taskId)) {
            throw new CoordinationException(CLAIM_EVIDENCE_STALE);
        }

        return lane;
    }

    /**
     * Refuses to cancel an integrated task.
     *
     * @param event the cancellation
     * @param view  the projections before the entry
     * @throws IOException {@code task_not_cancellable} for an integrated task
     */
    private static void cancelled(PredictionEvent event, ProjectionView view) throws IOException {
        if (view.taskCompletionProjection().taskState(event.predictionId()) == TaskCompletionState.INTEGRATED) {
            throw new CoordinationException("task_not_cancellable");
        }
    }

    /**
     * Admits a published implementation only from an active lane of its authority lineage that claims files.
     *
     * @param payload the publication
     * @param view    the projections before the entry
     * @throws IOException {@code CAPABILITY_PUBLISHER_STALE} otherwise
     */
    private static void published(ImplementationEventPayload payload, ProjectionView view) throws IOException {
        if (!view.collaborationProjection().activated()) {
            return;
        }

        boolean publisherActive = view.collaborationProjection().activeIntents().stream()
                .anyMatch(lane -> lane.authorityLineageId().equals(payload.authorityLineageId())
                        && !lane.selectors().isEmpty());
        if (!publisherActive) {
            throw new CoordinationException("CAPABILITY_PUBLISHER_STALE");
        }
    }

    /**
     * Refuses a continuation that would let one participant hold both the producer's and the reviewer's lane of a group.
     *
     * @param collaboration the lanes before the entry
     * @param source        the lane continued
     * @param continuation  the continuation
     * @throws IOException with the rule it breaks
     */
    private static void requireRoleIsolation(CollaborationProjection collaboration, WorkIntent source,
            LaneContinuation continuation) throws IOException {
        if (source.role() != WorkIntent.Role.PRODUCER && source.role() != WorkIntent.Role.REVIEWER) {
            return;
        }

        WorkIntent.Role oppositeRole =
                source.role() == WorkIntent.Role.PRODUCER ? WorkIntent.Role.REVIEWER : WorkIntent.Role.PRODUCER;
        boolean conflicts = collaboration.activeIntents().stream()
                .filter(intent -> intent.group().equals(source.group())).filter(intent -> intent.role() == oppositeRole)
                .anyMatch(intent -> intent.participantIdentity().equals(continuation.targetOwner()));
        if (conflicts) {
            throw new CoordinationException("REVIEW_SELF_NOT_ALLOWED");
        }
    }
}
