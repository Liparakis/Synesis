package org.synesis.coordination.domain.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.application.WorkIntentService;
import org.synesis.coordination.domain.collaboration.CollaborationCodec;
import org.synesis.coordination.domain.collaboration.LaneGrant;
import org.synesis.coordination.domain.collaboration.Participant;
import org.synesis.coordination.domain.collaboration.RecoveryEvidence;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.ReviewValidationPayload;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.domain.identity.ParticipantId;
import org.synesis.coordination.domain.identity.SnapshotReference;
import org.synesis.coordination.domain.integration.IntegrationAttemptPayload;
import org.synesis.coordination.domain.integration.ValidationRefusalPayload;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.link.identity.NodeIdentity;

/**
 * A snapshot the project's validation command refused at integration: it never integrates, its lane is reopened at the
 * next version, and a stale refusal is not recorded.
 */
final class ValidationRefusalLifecycleTest {

    // region Constants

    /**
     * The participant that owns the lane.
     */
    private static final String OWNER_AGENT = "agt-owner";

    /**
     * The participant that holds the review grant.
     */
    private static final String REVIEWER_AGENT = "agt-reviewer";

    /**
     * ID of the first snapshot of the lane.
     */
    private static final String FIRST_SNAPSHOT = "snap_s1";

    /**
     * ID of the second snapshot, published after a refusal.
     */
    private static final String SECOND_SNAPSHOT = "snap_s2";

    /**
     * ID of the first integration attempt.
     */
    private static final String FIRST_ATTEMPT = "att_1";

    /**
     * The integration commit of an attempt.
     */
    private static final String INTEGRATION_HEAD = "integration";

    /**
     * The validation command recorded in a refusal.
     */
    private static final String COMMAND_JSON = "[\"git\"]";

    /**
     * The reason the validation command was refused.
     */
    private static final String REFUSAL_REASON = "non_zero_exit";

    /**
     * Typed ID of the lane owner participant.
     */
    private static final ParticipantId OWNER = new ParticipantId(OWNER_AGENT);

    // endregion

    // region Fields

    /**
     * Project ID of the log.
     */
    private final UUID projectId = UUID.randomUUID();

    /**
     * Work group ID of the lane.
     */
    private final UUID groupId = UUID.randomUUID();

    /**
     * Intent ID of the lane.
     */
    private final UUID laneId = UUID.randomUUID();

    /**
     * Task ID of the lane.
     */
    private final UUID taskId = UUID.randomUUID();

    /**
     * Node identity that signs the events.
     */
    private final NodeIdentity identity;

    /**
     * The announced lane under test.
     */
    private final WorkIntent intent = new WorkIntent(laneId, projectId, OWNER_AGENT, "codex", taskId, "implement",
            "acceptance", "base", List.of(ResourceSelector.pathExact("src/a.py")), 1, groupId,
            WorkIntent.defaultAuthorityLineage(laneId), WorkIntent.Status.ANNOUNCED);

    // endregion

    // region Tests

    /**
     * A refused snapshot never integrates or takes a review, and its lane is reopened at the next version with the same
     * selectors.
     */
    @Test
    void refusedSnapshotNeverIntegratesAndItsLaneIsReopenedAtTheNextVersion(@TempDir Path temp) throws Exception {
        PredictionEventStore store = announced(temp);
        var grant = new LaneGrant(UUID.randomUUID(), groupId, laneId, REVIEWER_AGENT, 1, true);
        store.append(grant.grantId(), PredictionEventType.LANE_GRANT_ISSUED, identity.nodeId(),
                CollaborationCodec.encodeLaneGrant(grant), identity);
        store.append(grant.grantId(), PredictionEventType.LANE_GRANT_CONSUMED, identity.nodeId(),
                CollaborationCodec.encodeLaneGrant(grant), identity);
        publish(store, FIRST_SNAPSHOT, 1);
        attemptStarted(store, FIRST_ATTEMPT, FIRST_SNAPSHOT);
        assertEquals(TaskCompletionState.INTEGRATING, stateOf(store, FIRST_SNAPSHOT));
        attemptFailedPending(store, FIRST_ATTEMPT, FIRST_SNAPSHOT);
        assertEquals(TaskCompletionState.INTEGRATION_PENDING, stateOf(store, FIRST_SNAPSHOT));

        ValidationRefusalPayload refusal = refusal(FIRST_ATTEMPT, FIRST_SNAPSHOT, 1, 1);
        refuse(store, refusal);

        assertEquals(TaskCompletionState.VALIDATION_REFUSED, stateOf(store, FIRST_SNAPSHOT));
        assertTrue(store.taskCompletionProjection().eligibleSnapshots().isEmpty());
        assertEquals(refusal, store.taskCompletionProjection().validationRefusal(FIRST_SNAPSHOT).orElseThrow());
        assertThrows(Exception.class, () -> attemptStarted(store, "att_2", FIRST_SNAPSHOT));
        assertThrows(Exception.class, () -> store.append(UUID.randomUUID(), PredictionEventType.TASK_INTEGRATED,
                identity.nodeId(), snapshot(FIRST_SNAPSHOT, 1).encode(), identity));
        assertThrows(Exception.class, () -> store.append(UUID.randomUUID(),
                PredictionEventType.REVIEW_VALIDATION_RECORDED, identity.nodeId(),
                new ReviewValidationPayload(grant.grantId(), groupId, laneId, REVIEWER_AGENT, 1, taskId, FIRST_SNAPSHOT,
                        "ACCEPTED", "", OWNER_AGENT).encode(), identity));
        assertEquals(TaskCompletionState.VALIDATION_REFUSED, stateOf(store, FIRST_SNAPSHOT));

        WorkIntent reopened = store.collaborationProjection().intent(laneId).orElseThrow();
        assertEquals(2, reopened.version());
        assertEquals(WorkIntent.Status.ANNOUNCED, reopened.status());
        assertEquals(intent.selectors(), reopened.selectors());
        assertEquals(OWNER_AGENT, reopened.participant());
    }

    /**
     * Refusals are counted per task and lineage across republished snapshots and the lane keeps advancing.
     */
    @Test
    void refusalsAreCountedPerTaskAndLineageAcrossRepublishedSnapshots(@TempDir Path temp) throws Exception {
        PredictionEventStore store = afterFailedAttempt(temp);
        assertEquals(0, store.taskCompletionProjection().validationRefusals(taskId, intent.authorityLineageId()));
        refuse(store, refusal(FIRST_ATTEMPT, FIRST_SNAPSHOT, 1, 1));
        assertEquals(1, store.taskCompletionProjection().validationRefusals(taskId, intent.authorityLineageId()));

        publish(store, SECOND_SNAPSHOT, 2);
        failedAttempt(store, "att_2", SECOND_SNAPSHOT);
        refuse(store, refusal("att_2", SECOND_SNAPSHOT, 2, 2));

        assertEquals(2, store.taskCompletionProjection().validationRefusals(taskId, intent.authorityLineageId()));
        assertEquals(0, store.taskCompletionProjection().validationRefusals(taskId, UUID.randomUUID()));
        assertEquals(0, store.taskCompletionProjection().validationRefusals(UUID.randomUUID(), intent.authorityLineageId()));
        assertEquals(3, store.collaborationProjection().intent(laneId).orElseThrow().version());
        assertEquals("FAIL snap_s2", store.taskCompletionProjection().validationRefusal(SECOND_SNAPSHOT).orElseThrow().output());
        assertTrue(store.taskCompletionProjection().validationRefusal("snap_unknown").isEmpty());
    }

    /**
     * A refusal with a wrong lane version, owner, lane, task or snapshot is refused and leaves every projection as it
     * was.
     */
    @Test
    void refusalForAChangedLaneIsRefusedAndLeavesTheProjectionsAsTheyWere(@TempDir Path temp) throws Exception {
        PredictionEventStore store = afterFailedAttempt(temp);
        List<ValidationRefusalPayload> stale = List.of(
                refusal(FIRST_ATTEMPT, FIRST_SNAPSHOT, 1, 2),
                new ValidationRefusalPayload(FIRST_ATTEMPT, FIRST_SNAPSHOT, taskId, groupId, intent.authorityLineageId(), 1, laneId,
                        1, "agt-other", INTEGRATION_HEAD, COMMAND_JSON, ".", REFUSAL_REASON, 1, "x"),
                new ValidationRefusalPayload(FIRST_ATTEMPT, FIRST_SNAPSHOT, taskId, groupId, intent.authorityLineageId(), 1,
                        UUID.randomUUID(), 1, OWNER_AGENT, INTEGRATION_HEAD, COMMAND_JSON, ".", REFUSAL_REASON, 1, "x"),
                new ValidationRefusalPayload(FIRST_ATTEMPT, FIRST_SNAPSHOT, UUID.randomUUID(), groupId, intent.authorityLineageId(),
                        1, laneId, 1, OWNER_AGENT, INTEGRATION_HEAD, COMMAND_JSON, ".", REFUSAL_REASON, 1, "x"),
                refusal(FIRST_ATTEMPT, "snap_unknown", 1, 1));

        for (ValidationRefusalPayload payload : stale) {
            assertThrows(Exception.class, () -> refuse(store, payload), payload.toString());
            assertEquals(TaskCompletionState.INTEGRATION_PENDING, stateOf(store, FIRST_SNAPSHOT));
            assertEquals(1, store.collaborationProjection().intent(laneId).orElseThrow().version());
            assertEquals(0, store.taskCompletionProjection().validationRefusals(taskId, intent.authorityLineageId()));
        }
        refuse(store, refusal(FIRST_ATTEMPT, FIRST_SNAPSHOT, 1, 1));
        assertEquals(TaskCompletionState.VALIDATION_REFUSED, stateOf(store, FIRST_SNAPSHOT));
    }

    /**
     * A refusal for a lane that was released is refused.
     */
    @Test
    void refusalOfAReleasedLaneIsRefused(@TempDir Path temp) throws Exception {
        PredictionEventStore store = afterFailedAttempt(temp);
        new WorkIntentService(store, identity).release(laneId, OWNER_AGENT);
        var afterRelease = new PredictionEventStore(temp, projectId);
        assertTrue(afterRelease.collaborationProjection().intent(laneId).isEmpty());

        assertThrows(Exception.class, () -> refuse(afterRelease, refusal(FIRST_ATTEMPT, FIRST_SNAPSHOT, 1, 1)));
        assertEquals(TaskCompletionState.INTEGRATION_PENDING, stateOf(afterRelease, FIRST_SNAPSHOT));
    }

    /**
     * A refusal while an attempt is still running is refused, and a snapshot can be refused only once.
     */
    @Test
    void refusalOfASnapshotThatCouldNotIntegrateIsRefused(@TempDir Path temp) throws Exception {
        PredictionEventStore store = announced(temp);
        publish(store, FIRST_SNAPSHOT, 1);
        attemptStarted(store, FIRST_ATTEMPT, FIRST_SNAPSHOT);
        assertEquals(TaskCompletionState.INTEGRATING, stateOf(store, FIRST_SNAPSHOT));
        assertThrows(Exception.class, () -> refuse(store, refusal(FIRST_ATTEMPT, FIRST_SNAPSHOT, 1, 1)),
                "an attempt still running has not given a verdict");

        attemptFailedPending(store, FIRST_ATTEMPT, FIRST_SNAPSHOT);
        refuse(store, refusal(FIRST_ATTEMPT, FIRST_SNAPSHOT, 1, 1));
        assertThrows(Exception.class, () -> refuse(store, refusal(FIRST_ATTEMPT, FIRST_SNAPSHOT, 1, 2)),
                "a snapshot is refused once");
        assertEquals(1, store.taskCompletionProjection().validationRefusals(taskId, intent.authorityLineageId()));
    }

    /**
     * A snapshot accepted by review and then refused by validation is refused, and its repair needs a new review before
     * it is eligible.
     */
    @Test
    void aSnapshotAcceptedByReviewThenRefusedByValidationNeedsANewReviewAfterItsRepair(@TempDir Path temp) throws Exception {
        PredictionEventStore store = announced(temp);
        var grant = new LaneGrant(UUID.randomUUID(), groupId, laneId, REVIEWER_AGENT, 1, true);
        store.append(grant.grantId(), PredictionEventType.LANE_GRANT_ISSUED, identity.nodeId(),
                CollaborationCodec.encodeLaneGrant(grant), identity);
        store.append(grant.grantId(), PredictionEventType.LANE_GRANT_CONSUMED, identity.nodeId(),
                CollaborationCodec.encodeLaneGrant(grant), identity);
        store.append(UUID.randomUUID(), PredictionEventType.TASK_SNAPSHOT_CREATED, identity.nodeId(),
                snapshot(FIRST_SNAPSHOT, 1, true).encode(), identity);
        store.append(UUID.randomUUID(), PredictionEventType.REVIEW_VALIDATION_RECORDED, identity.nodeId(),
                new ReviewValidationPayload(grant.grantId(), groupId, laneId, REVIEWER_AGENT, 1, taskId, FIRST_SNAPSHOT,
                        "ACCEPTED", "", OWNER_AGENT).encode(), identity);
        assertEquals(TaskCompletionState.REVIEW_ACCEPTED, stateOf(store, FIRST_SNAPSHOT));
        failedAttempt(store, FIRST_ATTEMPT, FIRST_SNAPSHOT);
        assertEquals(TaskCompletionState.REVIEW_ACCEPTED, stateOf(store, FIRST_SNAPSHOT));

        refuse(store, refusal(FIRST_ATTEMPT, FIRST_SNAPSHOT, 1, 1));
        store.append(UUID.randomUUID(), PredictionEventType.TASK_SNAPSHOT_CREATED, identity.nodeId(),
                snapshot(SECOND_SNAPSHOT, 2, true).encode(), identity);

        assertEquals(TaskCompletionState.VALIDATION_REFUSED, stateOf(store, FIRST_SNAPSHOT));
        assertEquals(TaskCompletionState.REVIEW_PENDING, stateOf(store, SECOND_SNAPSHOT));
        assertTrue(store.taskCompletionProjection().eligibleSnapshots().isEmpty(), "the repair waits for a review");
        assertEquals(List.of(SECOND_SNAPSHOT), store.taskCompletionProjection().pendingReviewSnapshots().stream()
                .map(TaskSnapshotRecord::snapshotId).toList());
    }

    /**
     * A review dispute recorded while the snapshot is integrating survives the attempt ending.
     */
    @Test
    void aReviewRejectionRecordedWhileTheSnapshotIsBeingIntegratedSurvivesTheStaleAttemptEnding(@TempDir Path temp) throws Exception {
        PredictionEventStore store = announced(temp);
        var grant = new LaneGrant(UUID.randomUUID(), groupId, laneId, REVIEWER_AGENT, 1, true);
        store.append(grant.grantId(), PredictionEventType.LANE_GRANT_ISSUED, identity.nodeId(),
                CollaborationCodec.encodeLaneGrant(grant), identity);
        store.append(grant.grantId(), PredictionEventType.LANE_GRANT_CONSUMED, identity.nodeId(),
                CollaborationCodec.encodeLaneGrant(grant), identity);
        store.append(UUID.randomUUID(), PredictionEventType.TASK_SNAPSHOT_CREATED, identity.nodeId(),
                snapshot(FIRST_SNAPSHOT, 1, true).encode(), identity);
        store.append(UUID.randomUUID(), PredictionEventType.REVIEW_VALIDATION_RECORDED, identity.nodeId(),
                new ReviewValidationPayload(grant.grantId(), groupId, laneId, REVIEWER_AGENT, 1, taskId, FIRST_SNAPSHOT,
                        "ACCEPTED", "", OWNER_AGENT).encode(), identity);
        attemptStarted(store, FIRST_ATTEMPT, FIRST_SNAPSHOT);
        assertEquals(TaskCompletionState.INTEGRATING, stateOf(store, FIRST_SNAPSHOT));

        var second = new LaneGrant(UUID.randomUUID(), groupId, laneId, "agt-reviewer-2", 1, true);
        store.append(second.grantId(), PredictionEventType.LANE_GRANT_ISSUED, identity.nodeId(),
                CollaborationCodec.encodeLaneGrant(second), identity);
        store.append(second.grantId(), PredictionEventType.LANE_GRANT_CONSUMED, identity.nodeId(),
                CollaborationCodec.encodeLaneGrant(second), identity);
        store.append(UUID.randomUUID(), PredictionEventType.REVIEW_VALIDATION_RECORDED, identity.nodeId(),
                new ReviewValidationPayload(second.grantId(), groupId, laneId, "agt-reviewer-2", 1, taskId, FIRST_SNAPSHOT,
                        "REJECTED", "needs work", OWNER_AGENT).encode(), identity);
        // Two reviewers' different verdicts are a dispute, which counts as rejected (ADR-0100 row 4).
        assertEquals(TaskCompletionState.REVIEW_DISPUTED, stateOf(store, FIRST_SNAPSHOT));
        attemptFailedPending(store, FIRST_ATTEMPT, FIRST_SNAPSHOT);

        assertEquals(TaskCompletionState.REVIEW_DISPUTED, stateOf(store, FIRST_SNAPSHOT));
        assertTrue(store.taskCompletionProjection().eligibleSnapshots().isEmpty());
    }

    /**
     * A reopened store reads the same snapshot states, versions, refusals and eligible snapshots.
     */
    @Test
    void replayInANewStoreGivesTheSameStatesAndVersions(@TempDir Path temp) throws Exception {
        PredictionEventStore store = afterFailedAttempt(temp);
        refuse(store, refusal(FIRST_ATTEMPT, FIRST_SNAPSHOT, 1, 1));
        publish(store, SECOND_SNAPSHOT, 2);

        var replayed = new PredictionEventStore(temp, projectId);

        assertEquals(TaskCompletionState.VALIDATION_REFUSED, stateOf(replayed, FIRST_SNAPSHOT));
        assertEquals(stateOf(store, SECOND_SNAPSHOT), stateOf(replayed, SECOND_SNAPSHOT));
        assertEquals(2, replayed.collaborationProjection().intent(laneId).orElseThrow().version());
        assertEquals(store.taskCompletionProjection().validationRefusal(FIRST_SNAPSHOT),
                replayed.taskCompletionProjection().validationRefusal(FIRST_SNAPSHOT));
        assertEquals(1, replayed.taskCompletionProjection().validationRefusals(taskId, intent.authorityLineageId()));
        assertEquals(List.of(SECOND_SNAPSHOT), replayed.taskCompletionProjection().eligibleSnapshots().stream()
                .map(TaskSnapshotRecord::snapshotId).toList());
    }

    /**
     * Only the rejected, disputed and validation-refused states count as refused.
     */
    @Test
    void onlyTheThreeRefusedStatesAreRefused() {
        for (TaskCompletionState state : TaskCompletionState.values()) {
            boolean expected = state == TaskCompletionState.REVIEW_REJECTED
                    || state == TaskCompletionState.REVIEW_DISPUTED || state == TaskCompletionState.VALIDATION_REFUSED;
            assertEquals(expected, state.refused(), state.name());
        }
        assertFalse(TaskCompletionState.INTEGRATION_FAILED.refused());
    }

    /**
     * A refusal keeps a suspended or recovery-held participant fenced while the lane moves to its next version.
     */
    @Test
    void aRefusalKeepsASuspendedOrHeldParticipantFencedWhileTheLaneMovesToItsNextVersion(@TempDir Path temp) throws Exception {
        for (Participant.State fenced : List.of(Participant.State.SUSPENDED, Participant.State.RECOVERY_HELD)) {
            PredictionEventStore store = afterFailedAttempt(Files.createDirectory(temp.resolve(fenced.name())));
            fence(store, fenced);

            refuse(store, refusal(FIRST_ATTEMPT, FIRST_SNAPSHOT, 1, 1));

            assertEquals(fenced, store.collaborationProjection().participantState(OWNER).orElseThrow(), fenced.name());
            WorkIntent reopened = store.collaborationProjection().intent(laneId).orElseThrow();
            assertEquals(2, reopened.version(), fenced.name());
            assertEquals(intent.selectors(), reopened.selectors(), fenced.name());
            assertEquals(TaskCompletionState.VALIDATION_REFUSED, stateOf(store, FIRST_SNAPSHOT), fenced.name());
        }
    }

    /**
     * A refusal leaves an active participant active.
     */
    @Test
    void aRefusalLeavesAnActiveParticipantActive(@TempDir Path temp) throws Exception {
        PredictionEventStore store = afterFailedAttempt(temp);

        refuse(store, refusal(FIRST_ATTEMPT, FIRST_SNAPSHOT, 1, 1));

        assertEquals(Participant.State.ACTIVE, store.collaborationProjection().participantState(OWNER).orElseThrow());
    }

    /**
     * A review rejection makes a suspended or recovery-held participant active again and moves the lane on.
     */
    @Test
    void aReviewRejectionStillMakesASuspendedOrHeldParticipantActive(@TempDir Path temp) throws Exception {
        for (Participant.State fenced : List.of(Participant.State.SUSPENDED, Participant.State.RECOVERY_HELD)) {
            PredictionEventStore store = announced(Files.createDirectory(temp.resolve(fenced.name())));
            var grant = new LaneGrant(UUID.randomUUID(), groupId, laneId, REVIEWER_AGENT, 1, true);
            store.append(grant.grantId(), PredictionEventType.LANE_GRANT_ISSUED, identity.nodeId(),
                    CollaborationCodec.encodeLaneGrant(grant), identity);
            store.append(grant.grantId(), PredictionEventType.LANE_GRANT_CONSUMED, identity.nodeId(),
                    CollaborationCodec.encodeLaneGrant(grant), identity);
            store.append(UUID.randomUUID(), PredictionEventType.TASK_SNAPSHOT_CREATED, identity.nodeId(),
                    snapshot(FIRST_SNAPSHOT, 1, true).encode(), identity);
            fence(store, fenced);

            store.append(UUID.randomUUID(), PredictionEventType.REVIEW_VALIDATION_RECORDED, identity.nodeId(),
                    new ReviewValidationPayload(grant.grantId(), groupId, laneId, REVIEWER_AGENT, 1, taskId, FIRST_SNAPSHOT,
                            "REJECTED", "needs work", OWNER_AGENT).encode(), identity);

            assertEquals(TaskCompletionState.REVIEW_REJECTED, stateOf(store, FIRST_SNAPSHOT), fenced.name());
            assertEquals(2, store.collaborationProjection().intent(laneId).orElseThrow().version(), fenced.name());
            assertEquals(Participant.State.ACTIVE, store.collaborationProjection().participantState(OWNER).orElseThrow(), fenced.name());
        }
    }

    /**
     * Later attempt events that name a refused snapshot do not change its refused state, also after a replay.
     */
    @Test
    void aRefusedSnapshotKeepsItsStateWhenALaterEventNamesItAgain(@TempDir Path temp) throws Exception {
        PredictionEventStore store = afterFailedAttempt(temp);
        refuse(store, refusal(FIRST_ATTEMPT, FIRST_SNAPSHOT, 1, 1));
        IntegrationAttemptPayload naming = attempt(FIRST_ATTEMPT, FIRST_SNAPSHOT, "pending", "late");
        PredictionEventType[] later = {PredictionEventType.INTEGRATION_ATTEMPT_FAILED, PredictionEventType.INTEGRATION_BLOCKED,
                PredictionEventType.INTEGRATION_CONFLICTED, PredictionEventType.REPAIR_REQUIRED};

        for (PredictionEventType type : later) {
            try {
                store.append(UUID.randomUUID(), type, identity.nodeId(), naming.encode(), identity);
            } catch (Exception refusedByTheStore) {
                // The store may refuse the event itself; either way the state below must hold.
            }
            assertEquals(TaskCompletionState.VALIDATION_REFUSED, stateOf(store, FIRST_SNAPSHOT), type.name());
            assertEquals(TaskCompletionState.VALIDATION_REFUSED, stateOf(new PredictionEventStore(temp, projectId), FIRST_SNAPSHOT), "replayed after " + type.name());
        }
        IntegrationAttemptPayload failed = attempt(FIRST_ATTEMPT, FIRST_SNAPSHOT, "failed", "late");
        store.append(UUID.randomUUID(), PredictionEventType.INTEGRATION_ATTEMPT_FAILED, identity.nodeId(), failed.encode(), identity);
        assertEquals(TaskCompletionState.VALIDATION_REFUSED, stateOf(store, FIRST_SNAPSHOT));
        assertTrue(store.taskCompletionProjection().eligibleSnapshots().isEmpty());
    }

    /**
     * The repairs left for a task and lineage fall with each refusal and never go below zero.
     */
    @Test
    void repairsLeftFallAsRefusalsAccumulateForATaskAndLineage(@TempDir Path temp) throws Exception {
        PredictionEventStore store = afterFailedAttempt(temp);
        assertEquals(2, TaskCompletionProjection.VALIDATION_REPAIRS);
        assertEquals(2, store.taskCompletionProjection().validationRepairsLeft(taskId, intent.authorityLineageId()));

        refuse(store, refusal(FIRST_ATTEMPT, FIRST_SNAPSHOT, 1, 1));
        assertEquals(1, store.taskCompletionProjection().validationRepairsLeft(taskId, intent.authorityLineageId()));
        publish(store, SECOND_SNAPSHOT, 2);
        failedAttempt(store, "att_2", SECOND_SNAPSHOT);
        refuse(store, refusal("att_2", SECOND_SNAPSHOT, 2, 2));
        assertEquals(0, store.taskCompletionProjection().validationRepairsLeft(taskId, intent.authorityLineageId()));
        publish(store, "snap_s3", 3);
        failedAttempt(store, "att_3", "snap_s3");
        refuse(store, refusal("att_3", "snap_s3", 3, 3));

        assertEquals(0, store.taskCompletionProjection().validationRepairsLeft(taskId, intent.authorityLineageId()), "never below zero");
        assertEquals(2, store.taskCompletionProjection().validationRepairsLeft(taskId, UUID.randomUUID()), "another lineage has its own repairs");
        assertEquals(2, store.taskCompletionProjection().validationRepairsLeft(UUID.randomUUID(), intent.authorityLineageId()), "another task has its own repairs");
    }

    // endregion

    // region Helpers

    /**
     * Creates the test with its node identity.
     */
    ValidationRefusalLifecycleTest() throws Exception {
        identity = NodeIdentity.generate();
    }

    /**
     * Announces the lane and returns a freshly opened store.
     */
    private PredictionEventStore announced(Path temp) throws Exception {
        var store = new PredictionEventStore(temp, projectId);
        assertTrue(new WorkIntentService(store, identity).announce(intent).acquired());
        return new PredictionEventStore(temp, projectId);
    }

    /**
     * Builds a snapshot payload that needs no review.
     */
    private TaskSnapshotPayload snapshot(String snapshotId, long epoch) {
        return snapshot(snapshotId, epoch, false);
    }

    /**
     * Builds a snapshot payload for a snapshot ID, claim epoch and review requirement.
     */
    private TaskSnapshotPayload snapshot(String snapshotId, long epoch, boolean reviewRequired) {
        var provenance = new SnapshotProvenance(groupId, laneId, intent.authorityLineageId(),
                OWNER_AGENT, "session-owner", epoch, List.of(), List.of(), List.of("PATH:src/a.py"),
                "refs/synesis/snapshots/" + snapshotId, "integrity-" + snapshotId, "artifacts-" + snapshotId);
        return new TaskSnapshotPayload(taskId, snapshotId, "node", "supervisor", "worker", "session-owner", "base",
                "commit-" + snapshotId, List.of("src/a.py"), List.of(), snapshotId, provenance, reviewRequired);
    }

    /**
     * Appends a snapshot-created event.
     */
    private void publish(PredictionEventStore store, String snapshotId, long epoch) throws Exception {
        store.append(UUID.randomUUID(), PredictionEventType.TASK_SNAPSHOT_CREATED, identity.nodeId(),
                snapshot(snapshotId, epoch).encode(), identity);
    }

    /**
     * Builds an integration attempt payload with a status and reason.
     */
    private IntegrationAttemptPayload attempt(String attemptId, String snapshotId, String status, String reason) {
        return new IntegrationAttemptPayload(attemptId, projectId, List.of(snapshotId), "base", INTEGRATION_HEAD, status,
                reason);
    }

    /**
     * Appends an integration-attempt-started event.
     */
    private void attemptStarted(PredictionEventStore store, String attemptId, String snapshotId) throws Exception {
        store.append(UUID.randomUUID(), PredictionEventType.INTEGRATION_ATTEMPT_STARTED, identity.nodeId(),
                attempt(attemptId, snapshotId, "started", "").encode(), identity);
    }

    /**
     * Appends an attempt-failed event that returns the snapshot to pending.
     */
    private void attemptFailedPending(PredictionEventStore store, String attemptId, String snapshotId) throws Exception {
        store.append(UUID.randomUUID(), PredictionEventType.INTEGRATION_ATTEMPT_FAILED, identity.nodeId(),
                attempt(attemptId, snapshotId, "pending", "VALIDATION_FAILED:non_zero_exit").encode(), identity);
    }

    /**
     * Starts an attempt and fails it back to pending.
     */
    private void failedAttempt(PredictionEventStore store, String attemptId, String snapshotId) throws Exception {
        attemptStarted(store, attemptId, snapshotId);
        attemptFailedPending(store, attemptId, snapshotId);
    }

    /**
     * Builds a validation refusal payload for an attempt, snapshot, claim epoch and lane version.
     */
    private ValidationRefusalPayload refusal(String attemptId, String snapshotId, long claimEpoch, long intentVersion) {
        return new ValidationRefusalPayload(attemptId, snapshotId, taskId, groupId, intent.authorityLineageId(),
                claimEpoch, laneId, intentVersion, OWNER_AGENT, INTEGRATION_HEAD, COMMAND_JSON, ".", REFUSAL_REASON, 1, "FAIL " + snapshotId);
    }

    /**
     * Appends an integration-validation-refused event.
     */
    private void refuse(PredictionEventStore store, ValidationRefusalPayload payload) throws Exception {
        store.append(UUID.randomUUID(), PredictionEventType.INTEGRATION_VALIDATION_REFUSED, identity.nodeId(),
                payload.encode(), identity);
    }

    /**
     * Announces the lane, publishes the first snapshot and fails an attempt on it.
     */
    private PredictionEventStore afterFailedAttempt(Path temp) throws Exception {
        PredictionEventStore store = announced(temp);
        publish(store, FIRST_SNAPSHOT, 1);
        failedAttempt(store, FIRST_ATTEMPT, FIRST_SNAPSHOT);
        return store;
    }

    /**
     * Returns the completion state of a snapshot.
     */
    private static TaskCompletionState stateOf(PredictionEventStore store, String snapshotId) {
        return store.taskCompletionProjection().snapshotState(snapshotId).orElseThrow();
    }

    /**
     * Suspends the owner, and holds recovery when asked, then checks the participant state.
     */
    private void fence(PredictionEventStore store, Participant.State state) throws Exception {
        store.append(UUID.randomUUID(), PredictionEventType.PARTICIPANT_SUSPENDED, identity.nodeId(),
                CollaborationCodec.encodeHeartbeat(OWNER), identity);
        if (state == Participant.State.RECOVERY_HELD) {
            store.append(UUID.randomUUID(), PredictionEventType.RECOVERY_SNAPSHOT_HELD, identity.nodeId(),
                    CollaborationCodec.encodeRecovery(new RecoveryEvidence(OWNER, new SnapshotReference("refs/synesis/recovery/owner"))),
                    identity);
        }
        assertEquals(state, store.collaborationProjection().participantState(OWNER).orElseThrow());
    }

    // endregion
}
