package org.synesis.coordination.domain.collaboration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.synesis.coordination.domain.identity.ParticipantId;
import org.synesis.coordination.domain.identity.SnapshotReference;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.link.identity.NodeIdentity;

/**
 * Verifies that terminal participant fences survive projection replay and heartbeat.
 */
final class CollaborationProjectionTest {

    /**
     * The refusal message for an event aimed at a participant that is past its session epoch.
     */
    private static final String FENCED = "SESSION_EPOCH_FENCED";

    /**
     * Project ID shared by every event.
     */
    private static final UUID PROJECT = UUID.fromString("10000000-0000-4000-8000-000000000001");

    /**
     * Work group ID of every lane.
     */
    private static final UUID WORK_GROUP = UUID.fromString("10000000-0000-4000-8000-000000000002");

    /**
     * Authority lineage ID of every lane.
     */
    private static final UUID AUTHORITY = UUID.fromString("10000000-0000-4000-8000-000000000003");

    /**
     * A revoked participant refuses heartbeats, re-announcements and every terminal lifecycle event as fenced, and an
     * unrelated participant is untouched.
     */
    @Test
    void revokedParticipantRejectsHeartbeatAndReannounceWithoutChangingUnrelatedState() throws Exception {
        var identity = NodeIdentity.generate();
        var projection = new CollaborationProjection();
        WorkIntent abandoned = intent("agt_abandoned", "src/abandoned.py");
        WorkIntent unrelated = intent("agt_unrelated", "src/unrelated.py");

        projection.apply(event(identity,
                1,
                PredictionEventType.WORK_INTENT_ANNOUNCED,
                CollaborationCodec.encodeIntent(abandoned)));
        projection.apply(event(identity,
                2,
                PredictionEventType.WORK_INTENT_ANNOUNCED,
                CollaborationCodec.encodeIntent(unrelated)));
        projection.apply(event(identity,
                3,
                PredictionEventType.PARTICIPANT_REVOKED,
                CollaborationCodec.encodeHeartbeat(abandoned.participant())));

        assertEquals(Participant.State.REVOKED, projection.participantState(abandoned.participant()).orElseThrow());
        assertTrue(projection.activeIntents().stream()
                .noneMatch(candidate -> candidate.participant().equals(abandoned.participant())));
        Participant unrelatedBefore = projection.participants().stream()
                .filter(candidate -> candidate.id().equals(unrelated.participant())).findFirst().orElseThrow();

        PredictionEvent heartbeat = event(identity,
                4,
                PredictionEventType.PARTICIPANT_HEARTBEAT,
                CollaborationCodec.encodeHeartbeat(abandoned.participant()));
        assertThrows(IOException.class, () -> projection.validate(heartbeat));
        assertThrows(IOException.class, () -> projection.apply(heartbeat));
        assertEquals(Participant.State.REVOKED, projection.participantState(abandoned.participant()).orElseThrow());

        WorkIntent replacement = intent(abandoned.participant(), "src/replacement.py");
        assertThrows(IOException.class,
                () -> projection.apply(event(identity,
                        5,
                        PredictionEventType.WORK_INTENT_ANNOUNCED,
                        CollaborationCodec.encodeIntent(replacement))));
        assertEquals(Participant.State.REVOKED, projection.participantState(abandoned.participant()).orElseThrow());

        for (PredictionEventType lifecycle : List.of(PredictionEventType.PARTICIPANT_ABANDONED,
                PredictionEventType.PARTICIPANT_SUSPENDED,
                PredictionEventType.PARTICIPANT_CANCELLED,
                PredictionEventType.PARTICIPANT_DETACHED)) {
            PredictionEvent terminalLifecycle = event(identity,
                    6 + lifecycle.ordinal(),
                    lifecycle,
                    CollaborationCodec.encodeHeartbeat(abandoned.participant()));
            assertEquals(FENCED,
                    assertThrows(IOException.class, () -> projection.validate(terminalLifecycle)).getMessage());
            assertEquals(FENCED,
                    assertThrows(IOException.class, () -> projection.apply(terminalLifecycle)).getMessage());
            assertEquals(Participant.State.REVOKED, projection.participantState(abandoned.participant()).orElseThrow());
        }

        assertEquals(unrelatedBefore,
                projection.participants().stream().filter(candidate -> candidate.id().equals(unrelated.participant()))
                        .findFirst().orElseThrow());
        assertTrue(projection.activeIntents().stream()
                .allMatch(candidate -> candidate.participant().equals(unrelated.participant())));
    }

    /**
     * A heartbeat of an active participant keeps it active with its claims and records the heartbeat as its last
     * verified activity.
     */
    @Test
    void activeParticipantHeartbeatStillRefreshesActivityAndClaims() throws Exception {
        var identity = NodeIdentity.generate();
        var projection = new CollaborationProjection();
        WorkIntent active = intent("agt_active", "src/active.py");

        projection.apply(event(identity,
                1,
                PredictionEventType.WORK_INTENT_ANNOUNCED,
                CollaborationCodec.encodeIntent(active)));
        projection.apply(event(identity,
                2,
                PredictionEventType.PARTICIPANT_HEARTBEAT,
                CollaborationCodec.encodeHeartbeat(active.participant())));

        Participant participant = projection.participants().stream()
                .filter(candidate -> candidate.id().equals(active.participant())).findFirst().orElseThrow();
        assertEquals(Participant.State.ACTIVE, participant.state());
        assertEquals(active.selectors(), participant.claims());
        assertEquals(2L, participant.lastVerifiedActivity());
    }

    /**
     * A recovery snapshot reference survives a repeated suspension but is cleared by a heartbeat that reactivates the
     * participant.
     */
    @Test
    void recoveryReferenceSurvivesLifecycleTransitionsButNotHeartbeat() throws Exception {
        var identity = NodeIdentity.generate();
        var projection = new CollaborationProjection();
        WorkIntent held = intent("agt_held", "src/held.py");

        projection.apply(event(identity,
                1,
                PredictionEventType.WORK_INTENT_ANNOUNCED,
                CollaborationCodec.encodeIntent(held)));
        projection.apply(event(identity,
                2,
                PredictionEventType.PARTICIPANT_SUSPENDED,
                CollaborationCodec.encodeHeartbeat(held.participant())));
        projection.apply(event(identity,
                3,
                PredictionEventType.RECOVERY_SNAPSHOT_HELD,
                CollaborationCodec.encodeRecovery(new RecoveryEvidence(new ParticipantId(held.participant()),
                        new SnapshotReference("snap-held")))));
        projection.apply(event(identity,
                4,
                PredictionEventType.PARTICIPANT_SUSPENDED,
                CollaborationCodec.encodeHeartbeat(held.participant())));

        assertEquals(Optional.of("snap-held"), projection.recoverySnapshotReference(held.participant()));

        projection.apply(event(identity,
                5,
                PredictionEventType.PARTICIPANT_HEARTBEAT,
                CollaborationCodec.encodeHeartbeat(held.participant())));

        assertEquals(Optional.empty(), projection.recoverySnapshotReference(held.participant()));
        assertEquals(Participant.State.ACTIVE, projection.participantState(held.participant()).orElseThrow());
    }

    /**
     * A late heartbeat for a participant whose lane was released is refused as fenced and leaves it completed.
     */
    @Test
    void completedParticipantCannotBeRevivedByLateHeartbeat() throws Exception {
        var identity = NodeIdentity.generate();
        var projection = new CollaborationProjection();
        WorkIntent completed = intent("agt_completed", "src/completed.py");

        projection.apply(event(identity,
                1,
                PredictionEventType.WORK_INTENT_ANNOUNCED,
                CollaborationCodec.encodeIntent(completed)));
        projection.apply(event(identity,
                2,
                PredictionEventType.WORK_INTENT_RELEASED,
                CollaborationCodec.encodeRelease(completed.intentId())));

        PredictionEvent lateHeartbeat = event(identity,
                3,
                PredictionEventType.PARTICIPANT_HEARTBEAT,
                CollaborationCodec.encodeHeartbeat(completed.participant()));
        assertEquals(FENCED,
                assertThrows(IOException.class, () -> projection.validate(lateHeartbeat)).getMessage());
        assertEquals(FENCED,
                assertThrows(IOException.class, () -> projection.apply(lateHeartbeat)).getMessage());
        assertEquals(Participant.State.COMPLETED, projection.participantState(completed.participant()).orElseThrow());
    }

    /**
     * A participant is reported as held from the time its suspension was written, through its recovery hold, and no longer once it is
     * active again.
     */
    @Test
    void heldSinceIsTheSuspensionTimeWhileTheLaneWaitsAndGoneOnceItIsActive() throws Exception {
        var identity = NodeIdentity.generate();
        var projection = new CollaborationProjection();
        var held = intent("agt_held", "src/held.py");
        projection.apply(event(identity, 1, PredictionEventType.WORK_INTENT_ANNOUNCED, CollaborationCodec.encodeIntent(held)));

        assertEquals(Map.of(), projection.heldSince());

        projection.apply(event(identity, 2, PredictionEventType.PARTICIPANT_SUSPENDED, CollaborationCodec.encodeHeartbeat(held.participant())));
        projection.apply(event(identity, 3, PredictionEventType.RECOVERY_SNAPSHOT_HELD,
                CollaborationCodec.encodeRecovery(new RecoveryEvidence(new ParticipantId(held.participant()), new SnapshotReference("snap-held")))));

        assertEquals(Map.of("agt_held", 2L), projection.heldSince());

        projection.apply(event(identity, 4, PredictionEventType.PARTICIPANT_HEARTBEAT, CollaborationCodec.encodeHeartbeat(held.participant())));

        assertEquals(Map.of(), projection.heldSince());
    }

    /**
     * Builds an announced lane for a participant and a path.
     */
    private static WorkIntent intent(String participant, String path) {
        return new WorkIntent(UUID.nameUUIDFromBytes((participant + ":" + path).getBytes(StandardCharsets.UTF_8)),
                PROJECT,
                participant,
                "codex",
                UUID.nameUUIDFromBytes(("task:" + participant).getBytes(StandardCharsets.UTF_8)),
                "preserve participant fence",
                "fenced participants cannot resume",
                "base-commit",
                List.of(ResourceSelector.pathExact(path)),
                1,
                WORK_GROUP,
                AUTHORITY,
                WorkIntent.Status.ANNOUNCED);
    }

    /**
     * Builds a signed event with a given sequence.
     */
    private static PredictionEvent event(NodeIdentity identity, long sequence, PredictionEventType type, byte[] payload)
            throws Exception {
        return PredictionEvent.create(PROJECT,
                UUID.nameUUIDFromBytes(("prediction:" + sequence).getBytes(StandardCharsets.UTF_8)),
                sequence,
                type,
                identity.nodeId(),
                payload,
                new byte[32],
                identity,
                sequence);
    }
}
