package org.synesis.coordination.domain.collaboration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.synesis.coordination.domain.prediction.ApplyMode;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.exception.MissingReferenceException;
import org.synesis.link.identity.NodeIdentity;

/**
 * Lane and request entries written on two computers meet in either order and end in one state.
 */
final class CollaborationArrivalOrderTest {

    // region Constants

    /**
     * The first participant that announces lanes.
     */
    private static final String AGENT_A = "agt-a";

    /**
     * The second participant that announces lanes.
     */
    private static final String AGENT_B = "agt-b";

    /**
     * The participant whose lane receives requests.
     */
    private static final String OWNER_AGENT = "agt-owner";

    /**
     * A path a lane claims.
     */
    private static final String A_PATH = "src/a.py";

    /**
     * Project ID shared by every event.
     */
    private static final UUID PROJECT = UUID.fromString("50000000-0000-4000-8000-000000000001");

    /**
     * Work group ID of every lane.
     */
    private static final UUID GROUP = UUID.fromString("50000000-0000-4000-8000-000000000002");

    /**
     * A path that two lanes both claim.
     */
    private static final String SHARED_PATH = "src/shared.py";

    // endregion

    // region Fields

    /**
     * First of the two writing nodes.
     */
    private final NodeIdentity nodeA = NodeIdentity.generate();

    /**
     * Second of the two writing nodes.
     */
    private final NodeIdentity nodeB = NodeIdentity.generate();

    /**
     * Last sequence number handed to an event.
     */
    private long sequence;

    // endregion

    // region Tests

    /**
     * Two lanes claiming one path both stand, and the overlap is reported for both in either arrival order.
     */
    @Test
    void twoOverlappingAnnouncementsBothStandAndTheOverlapIsReportedInEitherOrder() throws Exception {
        WorkIntent first = intent(AGENT_A, SHARED_PATH);
        WorkIntent second = intent(AGENT_B, SHARED_PATH);
        PredictionEvent byA = announced(nodeA, first);
        PredictionEvent byB = announced(nodeB, second);

        CollaborationProjection firstOrder = with(byA, byB);
        CollaborationProjection secondOrder = with(byB, byA);

        for (CollaborationProjection projection : List.of(firstOrder, secondOrder)) {
            assertEquals(Set.of(first, second), Set.copyOf(projection.activeIntents()));
            List<ClaimConflict> overlaps = projection.conflicts(List.of(ResourceSelector.pathExact(SHARED_PATH)));
            assertEquals(Set.of(AGENT_A, AGENT_B),
                    Set.copyOf(overlaps.stream().map(ClaimConflict::participant).toList()));
            assertFalse(projection.conflicts(first.selectors(), first.identity()).isEmpty());
            assertFalse(projection.conflicts(second.selectors(), second.identity()).isEmpty());
        }
    }

    /**
     * Plain validation of an overlapping second announcement is refused with the overlap code and the first lane stays.
     */
    @Test
    void checkingTheSecondOverlappingAnnouncementStillRefuses() throws Exception {
        WorkIntent first = intent(AGENT_A, SHARED_PATH);
        PredictionEvent second = announced(nodeB, intent(AGENT_B, SHARED_PATH));
        CollaborationProjection projection = with(announced(nodeA, first));

        CoordinationException refused = assertThrows(CoordinationException.class, () -> projection.validate(second));
        assertEquals("OVERLAPPING_CLAIM", refused.getMessage());
        assertEquals(List.of(first), projection.activeIntents());
    }

    /**
     * A release arriving before its lane is held back as not found, then applies after the lane arrives.
     */
    @Test
    void aReleaseOfALaneNeverSeenIsHeldBackUntilTheLaneArrives() throws Exception {
        WorkIntent lane = intent(AGENT_A, A_PATH);
        PredictionEvent announce = announced(nodeA, lane);
        PredictionEvent release = released(nodeA, lane);
        var projection = new CollaborationProjection();

        MissingReferenceException held = assertThrows(MissingReferenceException.class,
                () -> projection.validate(release, ApplyMode.ARRIVAL));
        assertEquals("INTENT_NOT_FOUND", held.getMessage());
        assertTrue(projection.activeIntents().isEmpty());

        arrive(projection, announce);
        arrive(projection, release);
        assertTrue(projection.activeIntents().isEmpty());
    }

    /**
     * A second release of an ended lane is accepted on arrival and changes nothing.
     */
    @Test
    void aReleaseOfALaneAlreadyEndedHasNoEffectAndDoesNotThrow() throws Exception {
        WorkIntent ended = intent(AGENT_A, A_PATH);
        WorkIntent other = intent(AGENT_B, "src/b.py");
        CollaborationProjection projection = with(announced(nodeA, ended), announced(nodeB, other),
                released(nodeA, ended));
        Set<WorkIntent> before = Set.copyOf(projection.activeIntents());

        PredictionEvent again = released(nodeB, ended);
        projection.validate(again, ApplyMode.ARRIVAL);
        projection.apply(again);

        assertEquals(before, Set.copyOf(projection.activeIntents()));
        assertEquals(Set.of(other), before);
    }

    /**
     * Plain validation of a release of an already ended lane is refused as not found.
     */
    @Test
    void checkingAReleaseOfALaneAlreadyEndedStillRefuses() throws Exception {
        WorkIntent ended = intent(AGENT_A, A_PATH);
        CollaborationProjection projection = with(announced(nodeA, ended), released(nodeA, ended));
        PredictionEvent again = released(nodeA, ended);

        CoordinationException refused = assertThrows(CoordinationException.class, () -> projection.validate(again));
        assertEquals("INTENT_NOT_FOUND", refused.getMessage());
    }

    /**
     * An answer arriving before its request is held back, then applies after the request arrives.
     */
    @Test
    void anAnswerBeforeItsRequestIsHeldBackUntilTheRequestArrives() throws Exception {
        WorkIntent lane = intent(OWNER_AGENT, A_PATH);
        CoordinationRequest request = request(lane);
        PredictionEvent announce = announced(nodeA, lane);
        PredictionEvent ask = requested(nodeB, request);
        PredictionEvent answer = responded(nodeA, request, CoordinationRequest.Status.ACCEPTED);
        CollaborationProjection projection = with(announce);

        MissingReferenceException held = assertThrows(MissingReferenceException.class,
                () -> projection.validate(answer, ApplyMode.ARRIVAL));
        assertEquals("REQUEST_NOT_FOUND", held.getMessage());
        assertTrue(projection.requests().isEmpty());

        arrive(projection, ask);
        arrive(projection, answer);
        assertEquals(CoordinationRequest.Status.ACCEPTED, projection.requests().getFirst().status());
        assertEquals(with(announce, ask, answer).requests(), projection.requests());
    }

    /**
     * A request about a lane that has not arrived is held back and recorded nowhere.
     */
    @Test
    void aRequestAboutALaneNotSeenYetIsHeldBack() throws Exception {
        WorkIntent lane = intent(OWNER_AGENT, A_PATH);
        PredictionEvent ask = requested(nodeB, request(lane));
        var projection = new CollaborationProjection();

        assertThrows(MissingReferenceException.class, () -> projection.validate(ask, ApplyMode.ARRIVAL));
        assertTrue(projection.requests().isEmpty());
    }

    /**
     * Two different answers to one request resolve to the status from the lower node in either order, and plain
     * validation of the other is refused as resolved.
     */
    @Test
    void twoDifferentAnswersToOneRequestTakeTheLowerNodesStatusInEitherOrder() throws Exception {
        WorkIntent lane = intent(OWNER_AGENT, A_PATH);
        CoordinationRequest request = request(lane);
        PredictionEvent announce = announced(nodeA, lane);
        PredictionEvent ask = requested(nodeB, request);
        PredictionEvent fromLower = responded(lower(), request, CoordinationRequest.Status.REJECTED);
        PredictionEvent fromHigher = responded(higher(), request, CoordinationRequest.Status.ACCEPTED);

        CollaborationProjection firstOrder = with(announce, ask, fromLower, fromHigher);
        CollaborationProjection secondOrder = with(announce, ask, fromHigher, fromLower);

        for (CollaborationProjection projection : List.of(firstOrder, secondOrder)) {
            assertEquals(1, projection.requests().size());
            assertEquals(CoordinationRequest.Status.REJECTED, projection.requests().getFirst().status());
        }
        assertEquals(firstOrder.requests(), secondOrder.requests());

        CollaborationProjection own = with(announce, ask, fromLower);
        CoordinationException refused = assertThrows(CoordinationException.class, () -> own.validate(fromHigher));
        assertEquals("REQUEST_ALREADY_RESOLVED", refused.getMessage());
    }

    /**
     * Designer item 18 case 1: the agent's own computer detached it cleanly while a taker apart suspended it. The state
     * was whichever arrived last, and the suspension made an ended participant recoverable again; an end stands now.
     */
    @Test
    void aSuspensionArrivingAfterACleanDetachLeavesTheParticipantDetachedInEitherOrder() throws Exception {
        WorkIntent lane = intent(AGENT_A, SHARED_PATH);
        PredictionEvent announce = announced(nodeA, lane);
        PredictionEvent detach = lifecycle(nodeA, PredictionEventType.PARTICIPANT_DETACHED, lane);
        PredictionEvent suspend = lifecycle(nodeB, PredictionEventType.PARTICIPANT_SUSPENDED, lane);

        for (CollaborationProjection projection : List.of(with(announce, detach, suspend), with(announce, suspend, detach))) {
            assertEquals(java.util.Optional.of(Participant.State.DETACHED), projection.participantState(new org.synesis.coordination.domain.identity.ParticipantId(AGENT_A)));
            assertTrue(projection.activeIntents().isEmpty());
        }
    }

    /** Designer item 18 case 1: of two ends, the higher rank stands (revoked, cancelled, completed, detached). */
    @Test
    void ofACancelAndADetachTheCancelStandsInEitherOrder() throws Exception {
        WorkIntent lane = intent(AGENT_A, SHARED_PATH);
        PredictionEvent announce = announced(nodeA, lane);
        PredictionEvent detach = lifecycle(nodeA, PredictionEventType.PARTICIPANT_DETACHED, lane);
        PredictionEvent cancel = lifecycle(nodeB, PredictionEventType.PARTICIPANT_CANCELLED, lane);

        for (CollaborationProjection projection : List.of(with(announce, detach, cancel), with(announce, cancel, detach))) {
            assertEquals(java.util.Optional.of(Participant.State.CANCELLED), projection.participantState(new org.synesis.coordination.domain.identity.ParticipantId(AGENT_A)));
        }
    }

    // endregion

    // region Helpers

    /**
     * Creates the test with its two node identities.
     */
    CollaborationArrivalOrderTest() throws Exception {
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
     * Builds an announced lane for a participant and a path.
     */
    private static WorkIntent intent(String participant, String path) {
        var lane = UUID.nameUUIDFromBytes(("lane:" + participant + ":" + path).getBytes(StandardCharsets.UTF_8));
        return new WorkIntent(lane, PROJECT, participant, "codex",
                UUID.nameUUIDFromBytes(("task:" + participant).getBytes(StandardCharsets.UTF_8)), "goal",
                "acceptance", "base", List.of(ResourceSelector.pathExact(path)), 1, GROUP,
                WorkIntent.defaultAuthorityLineage(lane), WorkIntent.Status.ANNOUNCED);
    }

    /**
     * Builds a lane-announced event.
     */
    private PredictionEvent announced(NodeIdentity signer, WorkIntent intent) throws Exception {
        return event(signer, PredictionEventType.WORK_INTENT_ANNOUNCED, CollaborationCodec.encodeIntent(intent));
    }

    /**
     * Builds a lane-released event.
     */
    private PredictionEvent released(NodeIdentity signer, WorkIntent intent) throws Exception {
        return event(signer, PredictionEventType.WORK_INTENT_RELEASED,
                CollaborationCodec.encodeRelease(intent.intentId()));
    }

    /**
     * Builds a pending contract request aimed at a lane.
     */
    private static CoordinationRequest request(WorkIntent target) {
        return new CoordinationRequest(UUID.nameUUIDFromBytes("request".getBytes(StandardCharsets.UTF_8)), PROJECT,
                "agt-peer", target.participant(), target.intentId(), CoordinationRequest.Kind.CONTRACT, "please",
                CoordinationRequest.Status.PENDING);
    }

    /**
     * Builds a request-raised event.
     */
    private PredictionEvent requested(NodeIdentity signer, CoordinationRequest request) throws Exception {
        return event(signer, PredictionEventType.COORDINATION_REQUESTED, CollaborationCodec.encodeRequest(request));
    }

    /**
     * Builds a request-answered event with a status.
     */
    private PredictionEvent responded(NodeIdentity signer, CoordinationRequest request,
            CoordinationRequest.Status status) throws Exception {
        return event(signer, PredictionEventType.COORDINATION_RESPONDED,
                CollaborationCodec.encodeResponse(request.identity(), status, "answer " + status));
    }

    /**
     * Validates an event as an arrival and applies it.
     */
    private static void arrive(CollaborationProjection projection, PredictionEvent event) throws IOException {
        projection.validate(event, ApplyMode.ARRIVAL);
        projection.apply(event);
    }

    /**
     * Builds a projection by letting the given events arrive in order.
     */
    private static CollaborationProjection with(PredictionEvent... events) throws IOException {
        var projection = new CollaborationProjection();
        for (PredictionEvent event : events) {
            arrive(projection, event);
        }
        return projection;
    }

    /**
     * Returns the node with the lower ID.
     */
    private NodeIdentity lower() {
        return nodeA.nodeId().compareTo(nodeB.nodeId()) <= 0 ? nodeA : nodeB;
    }

    /**
     * Returns the node with the higher ID.
     */
    private NodeIdentity higher() {
        return lower() == nodeA ? nodeB : nodeA;
    }

    /**
     * Builds a participant lifecycle event for the participant of a lane.
     */
    private PredictionEvent lifecycle(NodeIdentity signer, PredictionEventType type, WorkIntent intent) throws Exception {
        return event(signer, type, CollaborationCodec.encodeHeartbeat(intent.participant()));
    }

    // endregion
}
