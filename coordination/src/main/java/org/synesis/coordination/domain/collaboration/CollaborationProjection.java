package org.synesis.coordination.domain.collaboration;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.synesis.coordination.domain.identity.ParticipantId;
import org.synesis.coordination.domain.identity.ProviderSessionId;
import org.synesis.coordination.domain.identity.RequestId;
import org.synesis.coordination.domain.identity.SnapshotReference;
import org.synesis.coordination.domain.identity.WorkGroupId;
import org.synesis.coordination.domain.identity.WorkIntentId;
import org.synesis.coordination.domain.integration.ValidationRefusalPayload;
import org.synesis.coordination.domain.prediction.ApplyMode;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.domain.task.CompletionUnwoundPayload;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.exception.CoordinationNullException;
import org.synesis.coordination.exception.MissingReferenceException;

/**
 * Deterministic projection of active work intents and resource claims.
 */
public final class CollaborationProjection {

    /**
     * Every lane, by its identity, as it stands now.
     */
    private final Map<WorkIntentId, WorkIntent> intents = new LinkedHashMap<>();

    /**
     * Every lane that was released, completed, continued, cancelled or dropped, by id. An entry of another computer
     * about such a lane applies with no effect; only a lane never seen holds an entry back (ADR-0098 step 4,
     * designer item 11).
     */
    private final Set<WorkIntentId> endedIntents = new LinkedHashSet<>();

    /** Every lane that ended, as it stood when it ended: what the trash names (ADR-0098 step 7). */
    private final Map<WorkIntentId, WorkIntent> pastIntents = new LinkedHashMap<>();

    /** The review grants a verdict was recorded on, so a second verdict on one is known as a replacement. */
    private final Set<UUID> reviewedGrants = new LinkedHashSet<>();

    /** Each lane that has ended, by lineage, as it was then. Kept only to say who a past lane was. */
    private final Map<UUID, WorkIntent> endedLanes = new LinkedHashMap<>();

    /**
     * The coordination requests between lanes.
     */
    private final CoordinationRequests requests;

    /**
     * Each lane's finish without a change.
     */
    private final Map<WorkIntentId, NoChangeCompletion> noChangeCompletions = new LinkedHashMap<>();

    /**
     * The provider sessions that ended, and the participants they ended.
     */
    private final ProviderSessionFences sessionFences;

    /**
     * Every participant, by its identity, as it stands now.
     */
    private final Map<ParticipantId, Participant> participantHistory = new LinkedHashMap<>();

    /**
     * When each participant last became suspended, as the writer of that entry recorded it; read only while the participant is still
     * suspended or held for recovery, see {@link #heldSince}.
     */
    private final Map<ParticipantId, Long> suspendedAt = new LinkedHashMap<>();

    /** The node that signed the entry that first put each participant on the log; see {@link #introducingNode}. */
    private final Map<ParticipantId, String> introducedBy = new LinkedHashMap<>();

    /**
     * The lane each continued lane was continued in.
     */
    private final Map<WorkIntentId, WorkIntentId> successorIntents = new LinkedHashMap<>();

    /** The node whose taker an ended lane's review requests follow, by the ended lane (designer item 18 case 5). */
    private final Map<WorkIntentId, String> reviewTakerNodes = new LinkedHashMap<>();

    /**
     * The work groups any lane was announced in.
     */
    private final Set<WorkGroupId> groupsWithLanes = new LinkedHashSet<>();

    /**
     * Whether any lane was announced; a project without one uses its tasks as its lanes.
     */
    private boolean activated;

    /**
     * Sequence of the newest applied event other than a heartbeat. A completion envelope stays
     * fresh across heartbeats, which record liveness only, and goes stale on anything else.
     */
    private long lastStateChangeSequence;

    /**
     * How this projection judges the events applied to it.
     */
    private final ApplyMode mode;

    /**
     * Creates an empty collaboration projection.
     */
    public CollaborationProjection() {
        requests = new CoordinationRequests();
        sessionFences = new ProviderSessionFences();
        mode = ApplyMode.REPLAY;
    }

    /**
     * Copies a projection to judge one event on.
     *
     * @param source the projection to copy
     * @param mode   how the copy judges events
     */
    private CollaborationProjection(CollaborationProjection source, ApplyMode mode) {
        this.mode = mode;
        intents.putAll(source.intents);
        endedIntents.addAll(source.endedIntents);
        pastIntents.putAll(source.pastIntents);
        endedLanes.putAll(source.endedLanes);
        requests = new CoordinationRequests(source.requests);
        noChangeCompletions.putAll(source.noChangeCompletions);
        sessionFences = new ProviderSessionFences(source.sessionFences);
        participantHistory.putAll(source.participantHistory);
        suspendedAt.putAll(source.suspendedAt);
        introducedBy.putAll(source.introducedBy);
        successorIntents.putAll(source.successorIntents);
        reviewTakerNodes.putAll(source.reviewTakerNodes);
        reviewedGrants.addAll(source.reviewedGrants);
        groupsWithLanes.addAll(source.groupsWithLanes);
        activated = source.activated;
        lastStateChangeSequence = source.lastStateChangeSequence;
    }

    /**
     * Records that an arriving entry which would have opened a lane counted for nothing here (ADR-0098 step 4,
     * designer item 11): the lane it names is ended, so later entries of its log about that lane apply with no
     * effect instead of waiting for ever for a lane that will never be seen.
     *
     * @param event the entry that counted for nothing
     */
    public synchronized void countedForNothing(PredictionEvent event) {
        try {
            WorkIntent opened = switch (event.type()) {
                case WORK_INTENT_ANNOUNCED -> CollaborationCodec.decodeIntent(event.payload());
                case REPAIR_LANE_CREATED -> RepairLanePayload.decode(event.payload()).targetIntent();
                case LANE_CONTINUATION_ACCEPTED -> CollaborationCodec.decodeContinuation(event.payload()).targetIntent();
                default -> null;
            };
            if (opened != null && !intents.containsKey(opened.identity())) {
                endedIntents.add(opened.identity());
            }
        } catch (IOException unreadable) {
            // An entry that cannot be read names no lane.
        }
    }

    /**
     * Ends every lane of a removed computer's agents: its open work ends with its membership, the same on every
     * computer, so its claims are freed everywhere (ADR-0098 step 6, owner's answer 8).
     *
     * @param node the removed computer
     */
    public synchronized void endLanesOf(String node) {
        intents.values().stream().filter(intent -> introducingNode(intent.participantIdentity()).map(node::equals).orElse(false))
                .map(WorkIntent::identity).toList().forEach(this::endLane);
    }

    /**
     * Applies one collaboration event.
     *
     * @param event event
     * @throws IOException malformed transition
     */
    public synchronized void apply(PredictionEvent event) throws IOException {
        apply(event, event.sequence());
    }

    /**
     * Applies an event at a local revision, its position in this computer's applied order (ADR-0098 step 4). The
     * revision, not the entry's sequence in its own log, is what the fences of this projection compare with.
     *
     * @param event    event to apply
     * @param revision the event's local revision
     * @throws IOException when the event is malformed or refused
     */
    public synchronized void apply(PredictionEvent event, long revision) throws IOException {
        CoordinationNullException.requireNonNull(event, "event");
        switch (event.type()) {
            case WORK_INTENT_ANNOUNCED -> {
                activated = true;
                announce(CollaborationCodec.decodeIntent(event.payload()));
            }
            case WORK_INTENT_SCOPE_EXTENDED -> extendScope(WorkIntentScopeExtension.decode(event.payload()));
            case WORK_INTENT_RELEASED -> {
                if (CollaborationCodec.isNoChangeCompletion(event.payload())) {
                    complete(CollaborationCodec.decodeNoChangeCompletion(event.payload()), revision);
                } else {
                    release(new WorkIntentId(CollaborationCodec.decodeRelease(event.payload())));
                }
            }
            case COORDINATION_REQUESTED -> request(CollaborationCodec.decodeRequest(event.payload()));
            case COORDINATION_RESPONDED -> requests.respond(CollaborationCodec.decodeResponse(event.payload()),
                    event.actorNodeId(), mode.checking());
            case PARTICIPANT_HEARTBEAT ->
                    heartbeat(new ParticipantId(CollaborationCodec.decodeHeartbeat(event.payload())),
                            event.createdAtEpochMillis());
            case CLAIM_HANDOFF_ACCEPTED -> handoff(CollaborationCodec.decodeHandoff(event.payload()));
            case REPAIR_LANE_CREATED -> repair(RepairLanePayload.decode(event.payload()));
            case MEMBER_REMOVED -> endLanesOf(org.synesis.coordination.domain.membership.MembershipEntries.MemberRemoved
                    .decode(event.payload()).nodeId());
            case COMPLETION_UNWOUND -> unwind(CompletionUnwoundPayload.decode(event.payload()));
            case PARTICIPANT_ABANDONED, PARTICIPANT_SUSPENDED ->
                    suspended(new ParticipantId(CollaborationCodec.decodeHeartbeat(event.payload())), event.createdAtEpochMillis());
            case RECOVERY_SNAPSHOT_HELD -> recoveryHeld(CollaborationCodec.decodeRecovery(event.payload()));
            case PARTICIPANT_REVOKED -> revoked(new ParticipantId(CollaborationCodec.decodeHeartbeat(event.payload())));
            case INBOX_ITEM_ACKNOWLEDGED ->
                    requests.acknowledge(new RequestId(CollaborationCodec.decodeUuidText(event.payload())));
            case PARTICIPANT_CANCELLED ->
                    cancelled(new ParticipantId(CollaborationCodec.decodeHeartbeat(event.payload())));
            case LANE_CONTINUATION_ACCEPTED -> continued(CollaborationCodec.decodeContinuation(event.payload()), event.actorNodeId());
            case PARTICIPANT_DETACHED ->
                    detached(new ParticipantId(CollaborationCodec.decodeHeartbeat(event.payload())));
            case REVIEW_VALIDATION_RECORDED -> review(ReviewValidationPayload.decode(event.payload()));
            case INTEGRATION_VALIDATION_REFUSED -> validationRefused(ValidationRefusalPayload.decode(event.payload()));
            case PROVIDER_SESSION_TERMINALIZED ->
                    sessionFences.terminalize(ProviderSessionTerminalPayload.decode(event.payload()),
                            revision, mode.checking());
            default -> {
            }
        }
        recordIntroducer(event);
        if (!event.type().recordsNoStateChange()) {
            lastStateChangeSequence = revision;
        }
    }

    /**
     * Returns the node that signed the entry that introduced a participant.
     *
     * @param handle participant handle as an entry names it
     * @return the introducing node; empty when the participant was never introduced on this log
     */
    public synchronized Optional<String> introducingNode(ParticipantId handle) {
        return Optional.ofNullable(introducedBy.get(handle))
                .or(() -> participantKey(handle).map(introducedBy::get));
    }

    /**
     * Validates one collaboration event without mutation.
     *
     * @param event event
     * @throws IOException invalid transition
     */
    public synchronized void validate(PredictionEvent event) throws IOException {
        validate(event, ApplyMode.CHECK);
    }

    /**
     * Applies an event to a copy of this projection, judged as {@code mode} says (ADR-0100, "Every rule an arriving
     * entry can reach").
     *
     * @param event event to judge
     * @param mode  how the event is judged
     * @throws IOException when the event is refused, or names something not seen yet
     */
    public synchronized void validate(PredictionEvent event, ApplyMode mode) throws IOException {
        validate(event, mode, event.sequence());
    }

    /**
     * Applies an event at a local revision to a copy of this projection, judged as {@code mode} says.
     *
     * @param event    event to judge
     * @param mode     how the event is judged
     * @param revision the local revision the event takes
     * @throws IOException when the event is refused, or names something not seen yet
     */
    public synchronized void validate(PredictionEvent event, ApplyMode mode, long revision) throws IOException {
        new CollaborationProjection(this, mode).apply(event, revision);
    }

    /**
     * Returns an intent by identifier.
     *
     * @param id intent ID
     * @return intent
     */
    public synchronized Optional<WorkIntent> intent(UUID id) {
        return intent(new WorkIntentId(CoordinationNullException.requireNonNull(id, "intent ID")));
    }

    /**
     * Returns an intent by its typed work-intent identity.
     *
     * @param identity intent identity
     * @return intent when known
     */
    public synchronized Optional<WorkIntent> intent(WorkIntentId identity) {
        return Optional.ofNullable(intents.get(CoordinationNullException.requireNonNull(identity, "intent ID")));
    }

    /**
     * Returns a lane whether it is open or ended, as it stood when it ended: the lane a trash entry names, which a
     * takeover or a release has ended (ADR-0098 step 7).
     *
     * @param id intent ID
     * @return the lane, or empty when no such lane was ever on the log
     */
    public synchronized Optional<WorkIntent> lane(UUID id) {
        var identity = new WorkIntentId(CoordinationNullException.requireNonNull(id, "intent ID"));
        return Optional.ofNullable(intents.getOrDefault(identity, pastIntents.get(identity)));
    }

    /**
     * Returns the lanes another computer's agent took over (ADR-0098 step 7): each lane whose successor's owner a
     * different node put on the log than the lane's own, paired with that successor, whether either is open or ended.
     *
     * @return the lane and its successor, in the order the lanes ended
     */
    public synchronized List<Map.Entry<WorkIntent, WorkIntent>> takenOver() {
        var taken = new java.util.ArrayList<Map.Entry<WorkIntent, WorkIntent>>();
        successorIntents.forEach((sourceId, successorId) -> {
            var source = intents.getOrDefault(sourceId, pastIntents.get(sourceId));
            var successor = intents.getOrDefault(successorId, pastIntents.get(successorId));
            if (source != null && successor != null) {
                var own = introducedBy.get(source.participantIdentity());
                var taker = introducedBy.get(successor.participantIdentity());
                if (own != null && taker != null && !own.equals(taker)) {
                    taken.add(Map.entry(source, successor));
                }
            }
        });
        return List.copyOf(taken);
    }

    /**
     * Resolves the immediate successor of a historical intent, when one exists.
     *
     * @param sourceIntentId predecessor intent
     * @return successor intent ID
     */
    public synchronized Optional<UUID> successorIntent(UUID sourceIntentId) {
        return successorIntent(new WorkIntentId(CoordinationNullException.requireNonNull(sourceIntentId,
                "source intent ID"))).map(WorkIntentId::value);
    }

    /**
     * Returns the durable successor using the predecessor's typed identity.
     *
     * @param sourceIntentId predecessor intent identity
     * @return successor identity when present
     */
    public synchronized Optional<WorkIntentId> successorIntent(WorkIntentId sourceIntentId) {
        return Optional.ofNullable(successorIntents.get(CoordinationNullException.requireNonNull(sourceIntentId,
                "source intent ID")));
    }

    /**
     * Resolves the immediate predecessor of a historical successor intent, when one exists.
     *
     * @param successorIntentId successor intent
     * @return predecessor intent ID
     */
    public synchronized Optional<UUID> predecessorIntent(UUID successorIntentId) {
        return predecessorIntent(new WorkIntentId(CoordinationNullException.requireNonNull(successorIntentId,
                "successor intent ID"))).map(WorkIntentId::value);
    }

    /**
     * Resolves the immediate predecessor using a typed successor identity.
     *
     * @param successorIntentId successor intent identity
     * @return predecessor identity when present
     */
    public synchronized Optional<WorkIntentId> predecessorIntent(WorkIntentId successorIntentId) {
        var successor = CoordinationNullException.requireNonNull(successorIntentId, "successor intent ID");
        return successorIntents.entrySet().stream().filter(entry -> entry.getValue().equals(successor))
                .map(Map.Entry::getKey).findFirst();
    }

    /**
     * Returns whether any lane was ever announced into a work group. A group can be created ahead
     * of its lanes, and one that never receives a lane holds no work.
     *
     * @param group work-group identity
     * @return whether a lane was announced into the group
     */
    public synchronized boolean groupHasHadLane(WorkGroupId group) {
        return groupsWithLanes.contains(CoordinationNullException.requireNonNull(group, "work group ID"));
    }

    /**
     * Returns all active intents.
     *
     * @return immutable intents
     */
    public synchronized List<WorkIntent> activeIntents() {
        return List.copyOf(intents.values());
    }

    /**
     * Returns a lane that has ended, as it was when it ended. It says who a past lane was, for
     * whoever reads what that lane said or did; nothing a lane may do is derived from it.
     *
     * @param lineageId authority lineage of the lane
     * @return its last intent, or empty when no lane of that lineage has ended
     */
    public synchronized Optional<WorkIntent> endedLane(UUID lineageId) {
        return Optional.ofNullable(endedLanes.get(lineageId));
    }

    /**
     * Returns active participant projections without connection or worktree details.
     *
     * @return participant projections
     */
    public synchronized List<Participant> participants() {
        return List.copyOf(participantHistory.values());
    }

    /**
     * Returns when each participant that is suspended or held for recovery now became suspended, so a person can tell a lane nobody
     * continued from one that is only slow. It is an observation of the log and decides nothing.
     *
     * @return epoch milliseconds by {@link Participant#id()}; a participant suspended before this was recorded, or never, is absent
     */
    public synchronized Map<String, Long> heldSince() {
        var held = new LinkedHashMap<String, Long>();
        participantHistory.forEach((identity, participant) -> {
            var since = suspendedAt.get(identity);
            if (since != null && (participant.state() == Participant.State.SUSPENDED || participant.state() == Participant.State.RECOVERY_HELD)) {
                held.put(participant.id(), since);
            }
        });
        return held;
    }

    /**
     * Returns whether this project has durable collaboration enforcement enabled.
     *
     * @return true after the first intent event
     */
    public synchronized boolean activated() {
        return activated;
    }

    /**
     * Returns all durable coordination requests.
     *
     * @return requests
     */
    public synchronized List<CoordinationRequest> requests() {
        return requests.all();
    }

    /**
     * Returns durable no-change completion evidence for an intent, when present.
     *
     * @param intentId intent identifier
     * @return completion evidence, if the intent was explicitly completed
     */
    public synchronized Optional<NoChangeCompletion> noChangeCompletion(UUID intentId) {
        return noChangeCompletion(new WorkIntentId(CoordinationNullException.requireNonNull(intentId, "intent ID")));
    }

    /**
     * Returns durable no-change evidence for its typed work-intent identity.
     *
     * @param intentId intent identity
     * @return completion evidence when present
     */
    public synchronized Optional<NoChangeCompletion> noChangeCompletion(WorkIntentId intentId) {
        return Optional.ofNullable(noChangeCompletions.get(CoordinationNullException.requireNonNull(intentId,
                "intent ID")));
    }

    /**
     * Returns all durable no-change completion evidence.
     *
     * @return immutable completion evidence
     */
    public synchronized List<NoChangeCompletion> noChangeCompletions() {
        return List.copyOf(noChangeCompletions.values());
    }

    /**
     * Returns whether an exact provider session has an irreversible terminal fence.
     *
     * @param sessionId exact provider session identity
     * @return true when terminalized
     */
    public synchronized boolean isSessionTerminal(String sessionId) {
        return isSessionTerminal(new ProviderSessionId(CoordinationNullException.requireNonNull(sessionId,
                "session ID")));
    }

    /**
     * Returns whether an exact typed provider session has an irreversible terminal fence.
     *
     * @param sessionId provider session identity
     * @return true when terminalized
     */
    public synchronized boolean isSessionTerminal(ProviderSessionId sessionId) {
        return sessionFences.isSessionTerminal(sessionId);
    }

    /**
     * Returns whether a typed participant incarnation is already fenced by a terminal session.
     *
     * @param participant participant identity
     * @return true when fenced
     */
    public synchronized boolean isParticipantTerminal(ParticipantId participant) {
        return sessionFences.isParticipantTerminal(participant);
    }

    /**
     * Returns whether an inbox item has been acknowledged.
     *
     * @param itemId server-issued item identifier
     * @return true when acknowledged
     */
    public synchronized boolean inboxAcknowledged(UUID itemId) {
        return inboxAcknowledged(new RequestId(CoordinationNullException.requireNonNull(itemId, "item ID")));
    }

    /**
     * Returns whether a typed server-issued inbox item has been acknowledged.
     *
     * @param itemId inbox item identity
     * @return true when acknowledged
     */
    public synchronized boolean inboxAcknowledged(RequestId itemId) {
        return requests.isAcknowledged(CoordinationNullException.requireNonNull(itemId, "item ID"));
    }

    /**
     * Resolves the internal key for an opaque typed participant handle.
     *
     * @param handle participant identity
     * @return internal participant key, when present
     */
    public synchronized Optional<ParticipantId> participantKey(ParticipantId handle) {
        var identity = CoordinationNullException.requireNonNull(handle, "participant handle");
        return participantHistory.entrySet().stream()
                .filter(entry -> entry.getKey().equals(identity) || entry.getValue().identity().equals(identity))
                .map(Map.Entry::getKey).findFirst();
    }

    /**
     * Returns the internal recovery reference for a participant.
     *
     * @param handle participant handle
     * @return opaque snapshot reference when held
     */
    public synchronized Optional<String> recoverySnapshotReference(String handle) {
        return handle == null ? Optional.empty()
                : recoverySnapshotReference(new ParticipantId(handle)).map(SnapshotReference::value);
    }

    /**
     * Returns a typed recovery snapshot reference for a participant.
     *
     * @param handle participant identity
     * @return snapshot reference when held
     */
    public synchronized Optional<SnapshotReference> recoverySnapshotReference(ParticipantId handle) {
        return participantKey(CoordinationNullException.requireNonNull(handle, "participant handle")).map(
                participantHistory::get).flatMap(Participant::recoverySnapshotIdentity);
    }

    /**
     * Returns a participant lifecycle state by opaque handle or projection key.
     *
     * @param handle participant handle
     * @return lifecycle state when present
     */
    public synchronized Optional<Participant.State> participantState(String handle) {
        return handle == null ? Optional.empty() : participantState(new ParticipantId(handle));
    }

    /**
     * Returns a lifecycle state by typed participant identity.
     *
     * @param handle participant identity
     * @return lifecycle state when present
     */
    public synchronized Optional<Participant.State> participantState(ParticipantId handle) {
        return participantKey(CoordinationNullException.requireNonNull(handle, "participant handle")).map(
                participantHistory::get).map(Participant::state);
    }

    /**
     * Finds claims overlapping any requested selector.
     *
     * @param selectors selectors
     * @return conflicts
     */
    public synchronized List<ClaimConflict> conflicts(List<ResourceSelector> selectors) {
        return conflicts(selectors, null);
    }

    /**
     * Finds conflicts while excluding only the exact intent being amended.
     *
     * @param selectors requested selectors
     * @param excludedIntent exact active intent whose claims are being extended, or {@code null}
     * @return conflicts owned by other intents
     */
    public synchronized List<ClaimConflict> conflicts(List<ResourceSelector> selectors, WorkIntentId excludedIntent) {
        var result = new ArrayList<ClaimConflict>();
        for (var intent : intents.values()) {
            if (intent.identity().equals(excludedIntent)) {
                continue;
            }

            for (var existing : intent.selectors()) {
                for (var requested : selectors) {
                    if (existing.overlaps(requested)) {
                        result.add(new ClaimConflict(intent, existing));
                    }
                }
            }
        }
        return List.copyOf(result);
    }

    /**
     * Rejects mutations from a participant incarnation already fenced as revoked.
     *
     * @throws IOException when payload validation or durable I/O fails
     */
    private static void rejectRevoked(Participant participant) throws IOException {
        if (participant.state() == Participant.State.REVOKED) {
            throw new CoordinationException("SESSION_EPOCH_FENCED");
        }
    }

    /**
     * Whether a participant in {@code current} stays as it is rather than move to {@code next}: an ended participant stays
     * ended, and of two ends the higher rank stands (ADR-0098 step 4, designer item 18 case 1). Its own computer and a taker
     * apart may both write about one participant, so without this the state was whichever entry arrived last, and a
     * suspension arriving after a clean detach made an ended participant recoverable again.
     */
    private static boolean staysEnded(Participant current, Participant.State next) {
        int rank = endRank(current.state());
        return rank > 0 && endRank(next) <= rank;
    }

    /** The rank of an end, highest first: revoked, cancelled, completed, detached; zero for a state that is not an end. */
    private static int endRank(Participant.State state) {
        return switch (state) {
            case REVOKED -> 4;
            case CANCELLED -> 3;
            case COMPLETED -> 2;
            case DETACHED -> 1;
            case ACTIVE, SUSPENDED, RECOVERY_HELD -> 0;
        };
    }

    /**
     * Returns the active lane an entry names. On this computer's own append a lane that is not active refuses the
     * entry with {@code code}, as before. Off it, a lane that ended here gives {@code null}, and the entry has no
     * effect on it: a late entry of a computer that was away about a lane already taken over or released. A lane
     * never seen holds the entry back until it arrives.
     *
     * @throws IOException with {@code code}, or a {@link MissingReferenceException} with it
     */
    private WorkIntent laneNamed(WorkIntentId id, String code) throws IOException {
        var lane = intents.get(id);
        if (lane != null) {
            return lane;
        }

        if (mode.checking()) {
            throw new CoordinationException(code);
        }

        if (endedIntents.contains(id)) {
            return null;
        }

        throw new MissingReferenceException(code);
    }

    /** Removes a lane from the active ones and remembers that it ended. */
    private WorkIntent endLane(WorkIntentId id) {
        var ended = intents.remove(id);
        endedIntents.add(id);
        if (ended != null) {
            pastIntents.put(id, ended);
        }
        return ended;
    }

    /**
     * Returns whether any selector pair overlaps.
     */
    private static boolean selectorsOverlap(List<ResourceSelector> left, List<ResourceSelector> right) {
        return left.stream().anyMatch(existing -> right.stream().anyMatch(existing::overlaps));
    }

    /**
     * Checks that the authorized successor preserves the source lane's immutable contract.
     *
     * @param source       recovery-held source lane
     * @param target       proposed successor lane
     * @param continuation source and target identity binding
     * @throws IOException when the successor does not preserve the lane contract
     */
    private static void validateContinuationTarget(WorkIntent source, WorkIntent target, LaneContinuation continuation)
            throws IOException {
        var sameLaneContract = target.participantIdentity().equals(continuation.targetOwner()) && target.project()
                .equals(source.project()) && target.task().equals(source.task()) && target.goal().equals(source.goal())
                && target.acceptance().equals(source.acceptance()) && target.group().equals(source.group())
                && target.lineage().equals(source.lineage())
                && target.intentVersion().value() == source.intentVersion().value() + 1L
                && target.role() == source.role() && target.reviewTargetSelectors()
                .equals(source.reviewTargetSelectors()) && target.knownDependencies().equals(source.knownDependencies())
                && target.selectors().equals(source.selectors());
        if (!sameLaneContract) {
            throw new CoordinationException("CONTINUATION_TARGET_INVALID");
        }
    }

    /**
     * Remembers which node signed the entry that first put a participant on the log: an announcement, a repair
     * lane or a continuation. Later entries acting for that participant must come from the same node
     * ({@link AppendAdmission}).
     */
    private void recordIntroducer(PredictionEvent event) throws IOException {
        WorkIntent introduced = switch (event.type()) {
            case WORK_INTENT_ANNOUNCED -> CollaborationCodec.decodeIntent(event.payload());
            case REPAIR_LANE_CREATED -> RepairLanePayload.decode(event.payload()).targetIntent();
            case LANE_CONTINUATION_ACCEPTED -> CollaborationCodec.decodeContinuation(event.payload()).targetIntent();
            default -> null;
        };
        if (introduced != null) {
            introducedBy.putIfAbsent(introduced.participantIdentity(), event.actorNodeId());
        }
    }

    /**
     * Applies a fenced scope amendment without changing lane identity or authority lineage.
     *
     * @param extension exact amended intent and source epoch
     * @throws IOException when the source is stale or the amendment would weaken ownership
     */
    private void extendScope(WorkIntentScopeExtension extension) throws IOException {
        var amended = extension.intent();
        var current = laneNamed(amended.identity(), "INTENT_NOT_FOUND");
        if (current == null) {
            return;
        }

        if (mode.checking()) {
            requireLawfulExtension(extension, current);
        }
        intents.put(amended.identity(), amended);
        refreshParticipant(amended.participantIdentity(), Participant.State.ACTIVE, amended);
    }

    /**
     * The extension rules, judged on the writer's own computer against its own view (ADR-0100, "Every rule an
     * arriving entry can reach"). Off it, an extension that overlaps another computer's lane stands beside it.
     */
    private void requireLawfulExtension(WorkIntentScopeExtension extension, WorkIntent current) throws IOException {
        var amended = extension.intent();
        if (current.version() != extension.expectedClaimEpoch()) {
            throw new CoordinationException("CLAIM_EPOCH_STALE");
        }

        var owner = participantHistory.get(current.participantIdentity());
        if (owner == null || owner.state() != Participant.State.ACTIVE) {
            throw new CoordinationException("INTENT_NOT_ACTIVE");
        }

        if (!sameLaneIdentity(current, amended) || amended.version() != current.version() + 1
                || !amended.selectors().containsAll(current.selectors())
                || !amended.knownDependencies().containsAll(current.knownDependencies())) {
            throw new CoordinationException("SCOPE_EXTENSION_INVALID");
        }

        if (amended.selectors().equals(current.selectors())
                && amended.knownDependencies().equals(current.knownDependencies())
                && amended.goal().equals(current.goal()) && amended.acceptance().equals(current.acceptance())) {
            throw new CoordinationException("SCOPE_EXTENSION_NO_CHANGE");
        }

        if (!conflicts(amended.selectors(), current.identity()).isEmpty()) {
            throw new CoordinationException("OVERLAPPING_CLAIM");
        }
    }

    /**
     * Tells whether an amendment keeps everything that names the lane.
     *
     * @param current the lane as it stands
     * @param amended the lane as amended
     * @return true when project, task, participant, provider and the rest of the lane's identity are unchanged
     */
    private static boolean sameLaneIdentity(WorkIntent current, WorkIntent amended) {
        return amended.project().equals(current.project()) && amended.task().equals(current.task())
                && amended.participantIdentity().equals(current.participantIdentity())
                && amended.providerIdentity().equals(current.providerIdentity())
                && amended.group().equals(current.group()) && amended.lineage().equals(current.lineage())
                && amended.baseCommitIdentity().equals(current.baseCommitIdentity())
                && amended.status() == current.status() && amended.role() == current.role()
                && amended.reviewTargetSelectors().equals(current.reviewTargetSelectors());
    }

    /**
     * Adds an intent after checking participant lifecycle, duplicate identity, and claim conflicts.
     *
     * @throws IOException when payload validation or durable I/O fails
     */
    private void announce(WorkIntent intent) throws IOException {
        if (mode.checking() && isParticipantTerminal(intent.participantIdentity())) {
            throw new CoordinationException("SESSION_TERMINAL");
        }

        var existing = participantHistory.get(intent.participantIdentity());
        if (existing != null && existing.state() == Participant.State.REVOKED) {
            throw new CoordinationException("SESSION_EPOCH_FENCED");
        }

        // A claim is a lock where it can be checked: on this computer's own append. Two claims made on two
        // computers apart both stand, and conflicts() reports the overlap to both agents (ADR-0100 row 1).
        if (intents.containsKey(intent.identity()) || mode.checking() && !conflicts(intent.selectors()).isEmpty()) {
            throw new CoordinationException("OVERLAPPING_CLAIM");
        }

        intents.put(intent.identity(), intent);
        groupsWithLanes.add(intent.group());
        refreshParticipant(intent.participantIdentity(), Participant.State.ACTIVE, intent);
    }

    /**
     * Applies the release lifecycle transition after validating its authority.
     *
     * @param id exact work-intent identity released by the event
     * @throws IOException when payload validation or durable I/O fails
     */
    private void release(WorkIntentId id) throws IOException {
        if (laneNamed(CoordinationNullException.requireNonNull(id, "intent ID"), "INTENT_NOT_FOUND") == null) {
            return;
        }

        var released = endLane(id);
        endedLanes.put(released.authorityLineageId(), released);
        refreshParticipant(released.participantIdentity(), Participant.State.COMPLETED, null);
    }

    /**
     * Recomputes active claims while retaining prior activity and recovery evidence.
     */
    private void refreshParticipant(ParticipantId participant, Participant.State emptyState, WorkIntent preferred) {
        var previous = participantHistory.get(participant);
        List<WorkIntent> owned = intents.values().stream()
                .filter(intent -> intent.participantIdentity().equals(participant)).toList();
        if (owned.isEmpty()) {
            if (previous != null) {
                participantHistory.put(participant, previous.withState(emptyState).withClaims(List.of()));
            }
            return;
        }

        WorkIntent primary =
                preferred != null && preferred.participantIdentity().equals(participant) ? preferred : owned.getLast();
        List<ResourceSelector> claims = owned.stream().flatMap(intent -> intent.selectors().stream()).distinct()
                .toList();
        String opaqueId = previous == null ? participant.value().startsWith("agt_") ? participant.value()
                : "agt_" + participant.value() : previous.id();
        participantHistory.put(participant,
                new Participant(opaqueId,
                        primary.provider(),
                        primary.goal(),
                        Participant.State.ACTIVE,
                        previous == null ? 0L : previous.lastVerifiedActivity(),
                        claims,
                        previous == null ? null : previous.recoverySnapshotReference()));
    }

    /**
     * Replaces an active source intent with its validated repair successor.
     *
     * @throws IOException when payload validation or durable I/O fails
     */
    private void repair(RepairLanePayload payload) throws IOException {
        var sourceIdentity = payload.sourceIntentIdentity();
        var source = laneNamed(sourceIdentity, "REPAIR_SOURCE_NOT_FOUND");
        var target = payload.targetIntent();
        if (source == null) {
            // The source ended here before its repair arrived; the repair lane still stands.
            announce(target);
            return;
        }

        if (target.status() != WorkIntent.Status.ANNOUNCED) {
            throw new CoordinationException("REPAIR_TARGET_NOT_ANNOUNCED");
        }

        if (!source.project().equals(target.project()) || !source.group().equals(target.group())) {
            throw new CoordinationException("REPAIR_WORK_GROUP_MISMATCH");
        }

        if (!source.lineage().equals(target.lineage())) {
            throw new CoordinationException("REPAIR_AUTHORITY_LINEAGE_MISMATCH");
        }

        if (source.identity().equals(target.identity()) || source.participantIdentity()
                .equals(target.participantIdentity())) {
            throw new CoordinationException("REPAIR_TARGET_MUST_BE_DISTINCT");
        }

        if (mode.checking()) {
            requireLawfulRepairScope(payload, source, target);
        }

        // The event is validated against this projection before it is written.
        // Removing the source and announcing the target in this one projection
        // transition guarantees that no replayed state exposes an unowned gap.
        release(sourceIdentity);
        announce(target);
    }

    /** The scope and epoch rules of a repair lane, judged on the writer's own computer against its own view. */
    private void requireLawfulRepairScope(RepairLanePayload payload, WorkIntent source, WorkIntent target)
            throws IOException {
        if (!source.selectors().equals(target.selectors())) {
            throw new CoordinationException("REPAIR_SCOPE_MISMATCH");
        }

        if (payload.snapshotIdentity().isPresent()) {
            if (payload.expectedControlHeadIdentity().isEmpty() || payload.sourceClaimEpochIdentity()
                    .filter(source.claimEpoch()::equals).isEmpty() || payload.targetClaimEpochIdentity()
                    .filter(target.claimEpoch()::equals).isEmpty()
                    || target.intentVersion().value() != source.intentVersion().value() + 1L) {
                throw new CoordinationException("REPAIR_EPOCH_MISMATCH");
            }
        }
        if (intents.values().stream()
                .anyMatch(intent -> !intent.identity().equals(source.identity()) && intent.participantIdentity()
                        .equals(target.participantIdentity()))) {
            throw new CoordinationException("REPAIR_TARGET_ALREADY_ACTIVE");
        }
    }

    /**
     * Restores the prepared replacement intent after completion is unwound.
     *
     * @throws IOException when payload validation or durable I/O fails
     */
    private void unwind(CompletionUnwoundPayload payload) throws IOException {
        var replacement = payload.replacementIntent();
        var current = intents.get(replacement.identity());
        if (!mode.checking() && current == null) {
            // The replacement is the writer's own lane: missing here means another computer's entry ended it,
            // and an unwinding does not bring it back.
            return;
        }

        if (mode.checking() && (current == null || current.status() != WorkIntent.Status.ANNOUNCED)) {
            throw new CoordinationException("UNWIND_SOURCE_NOT_ACTIVE");
        }

        if (mode.checking() && (!current.participant().equals(replacement.participant())
                || replacement.version() <= current.version() || !current.selectors().equals(replacement.selectors()))) {
            throw new CoordinationException("UNWIND_EPOCH_OR_SCOPE_MISMATCH");
        }

        intents.put(replacement.identity(), replacement);
        var previous = participantHistory.get(replacement.participantIdentity());
        if (previous != null) {
            participantHistory.put(replacement.participantIdentity(),
                    previous.withGoal(replacement.goal()).withState(Participant.State.ACTIVE)
                            .withClaims(replacement.selectors()));
        }
    }

    /**
     * Records a unique coordination request whose referenced intent exists.
     *
     * @throws IOException when payload validation or durable I/O fails
     */
    private void request(CoordinationRequest request) throws IOException {
        if (mode.checking() && (isParticipantTerminal(request.requesterIdentity())
                || isParticipantTerminal(request.targetIdentity()))) {
            throw new CoordinationException("SESSION_TERMINAL");
        }

        requests.requireAbsent(request);
        // A request about a lane that ended here still stands: it is the requester's fact, and it reads no lane.
        laneNamed(request.conflictingIntent(), "INTENT_NOT_FOUND");
        requests.add(request);
    }

    /**
     * Records review validation for the grant and immutable snapshot named by the payload.
     *
     * @throws IOException when payload validation or durable I/O fails
     */
    private void review(ReviewValidationPayload validation) throws IOException {
        var replacement = !reviewedGrants.add(validation.grantId());
        if (!"REJECTED".equals(validation.result())) {
            return;
        }

        var target = new WorkIntentId(validation.targetIntentId());
        var current = intents.get(target);
        // Keep historical review records replayable when an older event log
        // already terminalized its lane before recording the decision. New
        // reviewed completion rejects this condition at the service boundary;
        // an active exact lane is the only state that creates a continuation.
        if (current == null) {
            if (mode == ApplyMode.ARRIVAL && !endedIntents.contains(target)) {
                throw new MissingReferenceException("REVIEW_TARGET_STALE");
            }

            return;
        }

        if (replacement && current.version() > validation.claimEpoch()) {
            // A reviewer replacing its verdict with a rejection, after a rejection reopened the lane (ADR-0098 step 7):
            // the correction is under way. Only a replacement: two reviewers' rejections reopen it twice, as logs
            // written before replacements existed replay.
            return;
        }

        if (mode.checking()) {
            requireLaneAsRefused(current, validation.workGroupId(), validation.sourceParticipant(),
                    validation.taskId(), validation.claimEpoch(), "REVIEW_TARGET_STALE");
        }
        reopenForCorrection(current, false);
    }

    /**
     * Reopens the lane named by a refusal of the project's validation command at integration.
     *
     * <p>Unlike a historical review record, a refusal is never taken for a lane that is gone: it is
     * recorded under the project lock for the lane as it stands, so a missing or changed lane means
     * the refusal is stale and the append fails. The lane that published the refused snapshot is
     * advanced to the next version, as a review rejection advances it. A lane that continued it
     * already stands at a later version with no snapshot of its own, so it is left as it is.</p>
     *
     * <p>The command refuses whenever an attempt runs, which may be while the lane's holder is
     * suspended or held for recovery. Such a holder stays fenced: a refusal is no proof that its
     * session is alive, and a continuation is admitted only for a holder still held for recovery.</p>
     *
     * @throws IOException when payload validation or durable I/O fails
     */
    private void validationRefused(ValidationRefusalPayload refusal) throws IOException {
        var current = laneNamed(new WorkIntentId(refusal.targetIntentId()), "VALIDATION_REFUSAL_TARGET_STALE");
        if (current == null) {
            return;
        }

        if (mode.checking()) {
            requireLaneAsRefused(current, refusal.workGroupId(), refusal.participant(), refusal.taskId(),
                    refusal.targetIntentVersion(), "VALIDATION_REFUSAL_TARGET_STALE");
        }
        if (refusal.targetIntentVersion() == refusal.claimEpoch()) {
            reopenForCorrection(current, true);
        }
    }

    /**
     * Rejects a refusal decided against a lane that has changed since: another group, holder, task
     * or version, or a lane no longer announced.
     *
     * @throws CoordinationException with {@code staleCode} when the lane is not the one the refusal names
     */
    private static void requireLaneAsRefused(WorkIntent current, UUID workGroupId, String holder, UUID taskId,
            long version, String staleCode) throws CoordinationException {
        if (!current.workGroupId().equals(workGroupId) || !current.participant().equals(holder)
                || !current.taskId().equals(taskId) || current.version() != version
                || current.status() != WorkIntent.Status.ANNOUNCED) {
            throw new CoordinationException(staleCode);
        }
    }

    /**
     * Gives a lane whose snapshot was refused its next version, so that it may change its files
     * and publish again. This is the one way a refused snapshot is answered, whoever refused it.
     *
     * @param keepFence whether a holder that is suspended or held for recovery stays so; otherwise
     *                  the holder becomes active, as a review rejection has always left it
     * @throws IOException when payload validation or durable I/O fails
     */
    private void reopenForCorrection(WorkIntent current, boolean keepFence) throws IOException {
        var correction = current.nextVersion();
        intents.put(correction.identity(), correction);
        var participant = participantHistory.get(current.participantIdentity());
        if (participant == null) {
            throw new CoordinationException("PARTICIPANT_NOT_FOUND");
        }

        var fenced = participant.state() == Participant.State.SUSPENDED
                || participant.state() == Participant.State.RECOVERY_HELD;
        participantHistory.put(current.participantIdentity(),
                participant.withGoal(correction.goal())
                        .withState(keepFence && fenced ? participant.state() : Participant.State.ACTIVE)
                        .withClaims(correction.selectors()));
    }

    /**
     * Refreshes verified participant activity without changing ownership or claims.
     *
     * @throws IOException when payload validation or durable I/O fails
     */
    private void heartbeat(ParticipantId participant, long timestamp) throws IOException {
        if (isParticipantTerminal(participant)) {
            throw new CoordinationException("SESSION_TERMINAL");
        }

        var current = participantHistory.get(participant);
        if (current == null) {
            throw new CoordinationException("PARTICIPANT_NOT_FOUND");
        }

        if (current.state() == Participant.State.REVOKED || current.state() == Participant.State.COMPLETED
                || current.state() == Participant.State.CANCELLED || current.state() == Participant.State.DETACHED) {
            throw new CoordinationException("SESSION_EPOCH_FENCED");
        }

        participantHistory.put(participant,
                current.withState(Participant.State.ACTIVE).withLastVerifiedActivity(timestamp)
                        .withoutRecoveryReference());
    }

    /**
     * Transfers an intent to the participant named by the accepted handoff payload.
     *
     * @throws IOException when payload validation or durable I/O fails
     */
    private void handoff(ClaimHandoff handoff) throws IOException {
        var current = laneNamed(handoff.intent(), "INTENT_NOT_FOUND");
        if (current == null) {
            return;
        }

        if (mode.checking() && current.version() != handoff.expectedVersion()) {
            throw new CoordinationException("CLAIM_EPOCH_STALE");
        }

        var target = participantHistory.get(handoff.targetParticipant());
        if (target == null && !mode.checking()) {
            throw new MissingReferenceException("HANDOFF_TARGET_NOT_ACTIVE");
        }

        if (target == null || mode.checking() && target.state() != Participant.State.ACTIVE) {
            throw new CoordinationException("HANDOFF_TARGET_NOT_ACTIVE");
        }

        var transferred = current.nextVersion().withParticipant(handoff.target());
        intents.put(current.identity(), transferred);
        var previous = participantHistory.get(current.participantIdentity());
        if (previous != null) {
            participantHistory.put(current.participantIdentity(),
                    previous.withState(Participant.State.COMPLETED).withClaims(List.of())
                            .withoutRecoveryReference());
        }
        participantHistory.put(handoff.targetParticipant(),
                target.withState(Participant.State.ACTIVE).withClaims(transferred.selectors())
                        .withoutRecoveryReference());
    }

    /**
     * Fences the suspended participant while retaining its durable ownership history.
     *
     * @param participant the participant the entry names
     * @param timestamp   when the entry's writer recorded it, kept for {@link #heldSince}
     * @throws IOException when payload validation or durable I/O fails
     */
    private void suspended(ParticipantId participant, long timestamp) throws IOException {
        var current = participantHistory.get(participant);
        if (current == null) {
            throw new MissingReferenceException("PARTICIPANT_NOT_FOUND");
        }

        rejectRevoked(current);
        if (staysEnded(current, Participant.State.SUSPENDED)) {
            return;
        }

        participantHistory.put(participant, current.withState(Participant.State.SUSPENDED));
        suspendedAt.put(participant, timestamp);
    }

    /**
     * Attaches verified recovery evidence to the participant's existing durable state.
     *
     * @throws IOException when payload validation or durable I/O fails
     */
    private void recoveryHeld(RecoveryEvidence recovery) throws IOException {
        var participantId = recovery.participantId();
        var current = participantHistory.get(participantId);
        if (current == null) {
            throw new MissingReferenceException("PARTICIPANT_NOT_FOUND");
        }

        if (current.state() != Participant.State.SUSPENDED && current.state() != Participant.State.RECOVERY_HELD) {
            if (mode.checking()) {
                throw new CoordinationException("RECOVERY_NOT_SUSPENDED");
            }

            // Another computer's entry moved the participant on (a takeover detached it): the hold is history.
            return;
        }

        participantHistory.put(participantId,
                current.withState(Participant.State.RECOVERY_HELD)
                        .withRecoverySnapshotReference(recovery.snapshot().value()));
    }

    /**
     * Applies the source-to-successor transition and updates its dependent coordination state.
     *
     * @param continuation proposed successor continuation
     * @throws IOException when payload validation or durable I/O fails
     */
    private void continued(LaneContinuation continuation, String takerNode) throws IOException {
        if (isParticipantTerminal(continuation.targetOwner())) {
            throw new CoordinationException("SESSION_TERMINAL");
        }

        var target = continuation.targetIntent();
        var source = laneNamed(continuation.sourceIntent(), "CONTINUATION_SOURCE_NOT_FOUND");
        if (source != null && mode.checking()) {
            // A takeover's source is another computer's lane, held by nobody here; AppendAdmission judged it.
            if (!continuation.takeover()) {
                requireRecoverySource(continuation, source);
            }
            validateContinuationTarget(source, target, continuation);
            validateContinuationClaimOverlap(source, target);
        }
        if (intents.containsKey(target.identity())) {
            throw new CoordinationException("CONTINUATION_TARGET_EXISTS");
        }

        if (source == null) {
            // Two takers of one lane, on computers apart: both successors stand and meet at main (ADR-0100 row 8).
            intents.put(target.identity(), target);
            refreshParticipant(continuation.targetOwner(), Participant.State.ACTIVE, target);
            // The old lane's review requests went to the taker whose continuation arrived first; they follow the lower
            // node's taker instead, so every computer sends them to the same one (designer item 18 case 5).
            var ended = continuation.sourceIntent();
            var followed = reviewTakerNodes.get(ended);
            WorkIntent first = followed == null ? null : intents.get(successorIntents.get(ended));
            if (first != null && takerNode.compareTo(followed) < 0) {
                requests.retargetReviews(first, first.participantIdentity(), target, continuation.targetOwner());
                successorIntents.put(ended, target.identity());
                reviewTakerNodes.put(ended, takerNode);
            }
            return;
        }

        endLane(source.identity());
        intents.put(target.identity(), target);
        successorIntents.put(source.identity(), target.identity());
        reviewTakerNodes.put(source.identity(), takerNode);
        requests.retargetReviews(source, target, continuation);
        refreshParticipant(continuation.sourceOwner(), Participant.State.DETACHED, null);
        refreshParticipant(continuation.targetOwner(), Participant.State.ACTIVE, target);
    }

    /**
     * Validates the exact recovery-held source lane for a continuation, on the taker's own computer.
     *
     * @param continuation proposed successor transition
     * @param source       the active lane the continuation names
     * @throws IOException when the source is not its owner's, stale, or not recovery-held
     */
    private void requireRecoverySource(LaneContinuation continuation, WorkIntent source) throws IOException {
        if (!source.participantIdentity().equals(continuation.sourceOwner())) {
            throw new CoordinationException("CONTINUATION_SOURCE_NOT_FOUND");
        }

        if (!source.claimEpoch().equals(continuation.claimEpoch())) {
            throw new CoordinationException("CLAIM_EPOCH_STALE");
        }

        var sourceParticipant = participantHistory.get(continuation.sourceOwner());
        if (sourceParticipant == null || sourceParticipant.state() != Participant.State.RECOVERY_HELD) {
            throw new CoordinationException("RECOVERY_NOT_HELD");
        }
    }

    /**
     * Rejects a successor whose selectors overlap another active claim by the same participant.
     *
     * @param source recovery-held source lane
     * @param target proposed successor lane
     * @throws IOException when another active claim overlaps the successor scope
     */
    private void validateContinuationClaimOverlap(WorkIntent source, WorkIntent target) throws IOException {
        var overlaps = intents.values().stream().filter(intent -> !intent.identity().equals(source.identity()))
                .filter(intent -> intent.participantIdentity().equals(target.participantIdentity()))
                .anyMatch(intent -> selectorsOverlap(intent.selectors(), target.selectors()));
        if (overlaps) {
            throw new CoordinationException("OVERLAPPING_CLAIM");
        }
    }

    /**
     * Applies the revoked lifecycle transition after validating its authority.
     *
     * @throws IOException when payload validation or durable I/O fails
     */
    private void revoked(ParticipantId participant) throws IOException {
        var current = participantHistory.get(participant);
        if (current == null) {
            throw new CoordinationException("PARTICIPANT_NOT_FOUND");
        }

        participantHistory.put(participant, current.withState(Participant.State.REVOKED).withClaims(List.of()));
        dropIntentsOf(participant);
    }

    /**
     * Removes every intent the participant owns.
     */
    private void dropIntentsOf(ParticipantId participant) {
        intents.values().stream().filter(intent -> intent.participantIdentity().equals(participant)).forEach(intent -> {
            endedLanes.put(intent.authorityLineageId(), intent);
            endedIntents.add(intent.identity());
            pastIntents.put(intent.identity(), intent);
        });
        intents.entrySet().removeIf(entry -> entry.getValue().participantIdentity().equals(participant));
    }

    /**
     * Marks the participant cancelled and removes its active intents.
     *
     * @throws IOException when payload validation or durable I/O fails
     */
    private void cancelled(ParticipantId participant) throws IOException {
        var current = participantHistory.get(participant);
        if (current == null) {
            throw new MissingReferenceException("PARTICIPANT_NOT_FOUND");
        }

        rejectRevoked(current);
        if (!staysEnded(current, Participant.State.CANCELLED)) {
            participantHistory.put(participant, current.withState(Participant.State.CANCELLED).withClaims(List.of()));
        }
        dropIntentsOf(participant);
    }

    /**
     * Records clean detachment and removes the participant's active intents.
     *
     * @throws IOException when payload validation or durable I/O fails
     */
    private void detached(ParticipantId participant) throws IOException {
        var current = participantHistory.get(participant);
        if (current == null) {
            throw new MissingReferenceException("PARTICIPANT_NOT_FOUND");
        }

        rejectRevoked(current);
        if (!staysEnded(current, Participant.State.DETACHED)) {
            participantHistory.put(participant, current.withState(Participant.State.DETACHED).withClaims(List.of()));
        }
        dropIntentsOf(participant);
    }

    /**
     * Applies the complete lifecycle transition after validating its authority.
     *
     * @throws IOException when payload validation or durable I/O fails
     */
    private void complete(NoChangeCompletion completion, long eventSequence) throws IOException {
        var previous = noChangeCompletions.get(completion.intentIdentity());
        if (previous != null) {
            if (mode.checking() && !previous.equals(completion)) {
                throw new CoordinationException("NO_CHANGE_COMPLETION_CONFLICT");
            }

            return;
        }

        // Logs written before heartbeats were tolerated always satisfy this with equality at
        // eventSequence - 1, so they replay unchanged.
        if (mode.checking() && (completion.expectedRevision() >= eventSequence
                || completion.expectedRevision() < lastStateChangeSequence)) {
            throw new CoordinationException("COMPLETION_REVISION_STALE");
        }

        var current = laneNamed(completion.intentIdentity(), "INTENT_NOT_FOUND");
        if (current == null) {
            return;
        }

        if (mode.checking() && (!current.workGroupId().equals(completion.workGroupId()) || !current.participant()
                .equals(completion.participant()) || !current.provider().equals(completion.provider())
                || !current.authorityLineageId().equals(completion.authorityLineageId())
                || current.version() != completion.claimEpoch() || !current.baseCommit()
                .equals(completion.workspaceCommit()))) {
            throw new CoordinationException("NO_CHANGE_COMPLETION_BINDING_MISMATCH");
        }

        endLane(completion.intentIdentity());
        endedLanes.put(current.authorityLineageId(), current);
        noChangeCompletions.put(completion.intentIdentity(), completion);
        refreshParticipant(current.participantIdentity(), Participant.State.COMPLETED, null);
    }
}
