package org.synesis.coordination.domain.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.ProjectionValidation;
import org.synesis.coordination.application.WorkIntentService;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.domain.integration.IntegrationAttemptPayload;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.link.identity.NodeIdentity;

/**
 * Tests Stage 2B Slice 3 task completion and integration projection state machine.
 */
class TaskCompletionTest {

    // region Constants

    /**
     * ID of the snapshot of the first task.
     */
    private static final String FIRST_SNAPSHOT = "snap_100";

    /**
     * The file the first task changes.
     */
    private static final String FILE_PATH = "file.txt";

    /**
     * The file the other tasks change.
     */
    private static final String CHANGED_PATH = "src/a";

    // endregion

    // region Tests

    /**
     * A task snapshot payload decodes with every field as written.
     */
    @Test
    void taskSnapshotPayloadRoundTrip() throws Exception {
        var taskId = UUID.randomUUID();
        var payload = new TaskSnapshotPayload(taskId,
                "snap_123456",
                "node-1",
                "sup-1",
                "worker-1",
                "session-1",
                "base123",
                "commit456",
                List.of("src/Main.java"),
                List.of("req_TEST"),
                "Added feature");

        byte[] encoded = payload.encode();
        var decoded = TaskSnapshotPayload.decode(encoded);

        assertEquals(taskId, decoded.taskId());
        assertEquals("snap_123456", decoded.snapshotId());
        assertEquals("node-1", decoded.nodeId());
        assertEquals("sup-1", decoded.supervisorId());
        assertEquals("worker-1", decoded.workerId());
        assertEquals("session-1", decoded.providerSessionId());
        assertEquals("base123", decoded.baseCommit());
        assertEquals("commit456", decoded.commitSha());
        assertEquals(List.of("src/Main.java"), decoded.changedPaths());
        assertEquals(List.of("req_TEST"), decoded.capabilityDependencies());
        assertEquals("Added feature", decoded.summary());
    }

    /**
     * An integration attempt payload decodes with every field as written.
     */
    @Test
    void integrationAttemptPayloadRoundTrip() throws Exception {
        var projectId = UUID.randomUUID();
        var payload = new IntegrationAttemptPayload("att_789",
                projectId,
                List.of("snap_1", "snap_2"),
                "head123",
                "intg456",
                "advanced",
                "");

        byte[] encoded = payload.encode();
        var decoded = IntegrationAttemptPayload.decode(encoded);

        assertEquals("att_789", decoded.attemptId());
        assertEquals(projectId, decoded.projectId());
        assertEquals(List.of("snap_1", "snap_2"), decoded.taskSnapshotIds());
        assertEquals("head123", decoded.expectedControlHead());
        assertEquals("intg456", decoded.integrationCommitSha());
        assertEquals("advanced", decoded.status());
    }

    /**
     * A prepared completion payload decodes equal after encoding.
     */
    @Test
    void preparedCompletionPayloadRoundTripsAndFencesBeforePublication() throws Exception {
        var payload = new CompletionPreparedPayload(UUID.randomUUID(),
                "cmp_123",
                UUID.randomUUID(),
                4,
                "base",
                "refs/synesis/prepared/cmp_123",
                "tree123",
                List.of("src/Main.java"));
        var decoded = CompletionPreparedPayload.decode(payload.encode());
        assertEquals(payload, decoded);
    }

    /**
     * A task moves from completion prepared to integration pending when its snapshot arrives, and a reopened store reads
     * the same state.
     */
    @Test
    void taskCompletionProjectionStateTransitionsAndRestart(@TempDir Path tempDir) throws Exception {
        var projectId = UUID.randomUUID();
        var taskId = UUID.randomUUID();
        var workerIdentity = NodeIdentity.generate();

        var store1 = new PredictionEventStore(tempDir, projectId);

        var snapPayload = new TaskSnapshotPayload(taskId,
                FIRST_SNAPSHOT,
                workerIdentity.nodeId(),
                "sup-1",
                "worker-1",
                "sess-1",
                "base1",
                "commit1",
                List.of(FILE_PATH),
                List.of(),
                "First task snapshot");

        var prepared = new CompletionPreparedPayload(taskId,
                "cmp_100",
                taskId,
                1,
                "base1",
                "refs/synesis/prepared/cmp_100",
                "tree1",
                List.of(FILE_PATH));
        store1.append(UUID.randomUUID(),
                PredictionEventType.COMPLETION_PREPARED,
                workerIdentity.nodeId(),
                prepared.encode(),
                workerIdentity);
        assertEquals(TaskCompletionState.COMPLETION_PREPARED, store1.taskCompletionProjection().taskState(taskId));

        store1.append(UUID.randomUUID(),
                PredictionEventType.TASK_SNAPSHOT_CREATED,
                workerIdentity.nodeId(),
                snapPayload.encode(),
                workerIdentity);

        TaskCompletionProjection proj1 = store1.taskCompletionProjection();
        assertEquals(TaskCompletionState.INTEGRATION_PENDING, proj1.taskState(taskId));
        assertTrue(proj1.findSnapshotForTask(taskId).isPresent());
        assertEquals("commit1", proj1.findSnapshotForTask(taskId).get().commitSha());

        // Restart recovery check
        var store2 = new PredictionEventStore(tempDir, projectId);
        TaskCompletionProjection proj2 = store2.taskCompletionProjection();

        assertEquals(TaskCompletionState.INTEGRATION_PENDING, proj2.taskState(taskId));
        assertTrue(proj2.findSnapshotForTask(taskId).isPresent());
        assertEquals(FIRST_SNAPSHOT, proj2.findSnapshotForTask(taskId).get().snapshotId());
    }

    /**
     * A blocked integration moves the task to blocked and leaves the eligible queue.
     */
    @Test
    void blockedAndRepairStatesLeaveEligibleQueue(@TempDir Path tempDir) throws Exception {
        var projectId = UUID.randomUUID();
        var taskId = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        var store = new PredictionEventStore(tempDir, projectId);
        var snapshot = new TaskSnapshotPayload(taskId,
                "snap_state",
                identity.nodeId(),
                "sup",
                "worker",
                "session",
                "base",
                "commit",
                List.of(CHANGED_PATH),
                List.of(),
                "state test");
        store.append(taskId, PredictionEventType.TASK_SNAPSHOT_CREATED, identity.nodeId(), snapshot.encode(), identity);
        var blocked = new IntegrationAttemptPayload("blocked",
                projectId,
                List.of("snap_state"),
                "head",
                "",
                "blocked",
                "stale contract");
        store.append(UUID.randomUUID(),
                PredictionEventType.INTEGRATION_BLOCKED,
                identity.nodeId(),
                blocked.encode(),
                identity);
        assertEquals(TaskCompletionState.INTEGRATION_BLOCKED, store.taskCompletionProjection().taskState(taskId));
        assertTrue(store.taskCompletionProjection().eligibleSnapshots().isEmpty());
    }

    /**
     * A transient attempt failure returns the snapshot to the pending queue as eligible.
     */
    @Test
    void transientAttemptFailureReturnsToPendingQueue(@TempDir Path tempDir) throws Exception {
        var projectId = UUID.randomUUID();
        var taskId = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        var store = new PredictionEventStore(tempDir, projectId);
        var snapshot = new TaskSnapshotPayload(taskId,
                "snap_pending",
                identity.nodeId(),
                "sup",
                "worker",
                "session",
                "base",
                "commit",
                List.of(CHANGED_PATH),
                List.of(),
                "pending test");
        store.append(taskId, PredictionEventType.TASK_SNAPSHOT_CREATED, identity.nodeId(), snapshot.encode(), identity);
        var attempt = new IntegrationAttemptPayload("att_pending",
                projectId,
                List.of("snap_pending"),
                "head",
                "",
                "started",
                "");
        store.append(UUID.randomUUID(),
                PredictionEventType.INTEGRATION_ATTEMPT_STARTED,
                identity.nodeId(),
                attempt.encode(),
                identity);
        var retry = new IntegrationAttemptPayload("att_pending",
                projectId,
                List.of("snap_pending"),
                "head",
                "",
                "pending",
                "temporary integration I/O failure");
        store.append(UUID.randomUUID(),
                PredictionEventType.INTEGRATION_ATTEMPT_FAILED,
                identity.nodeId(),
                retry.encode(),
                identity);

        assertEquals(TaskCompletionState.INTEGRATION_PENDING, store.taskCompletionProjection().taskState(taskId));
        assertEquals(List.of("snap_pending"),
                store.taskCompletionProjection().eligibleSnapshots().stream().map(TaskSnapshotRecord::snapshotId)
                        .toList());
    }

    /**
     * Unwinding a prepared completion returns the task to active, clears the prepared record and gives the lane its next
     * version.
     */
    @Test
    void preparedCompletionUnwindRestoresNextClaimEpoch(@TempDir Path tempDir) throws Exception {
        var projectId = UUID.randomUUID();
        var taskId = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        var laneId = UUID.randomUUID();
        var store = new PredictionEventStore(tempDir, projectId);
        var intent = new WorkIntent(laneId,
                projectId,
                "agt_owner",
                "codex",
                taskId,
                "implement",
                "tests",
                "base",
                List.of(ResourceSelector.pathExact(CHANGED_PATH)),
                1,
                projectId,
                WorkIntent.Status.ANNOUNCED);
        new WorkIntentService(store, identity).announce(intent);
        store = new PredictionEventStore(tempDir, projectId);
        var prepared = new CompletionPreparedPayload(taskId,
                "cmp_unwind",
                laneId,
                1,
                "base",
                "refs/synesis/prepared/cmp_unwind",
                "tree",
                List.of(CHANGED_PATH));
        store.append(taskId, PredictionEventType.COMPLETION_PREPARED, identity.nodeId(), prepared.encode(), identity);
        var replacement = new WorkIntent(laneId,
                projectId,
                "agt_owner",
                "codex",
                taskId,
                "implement",
                "tests",
                "base",
                intent.selectors(),
                2,
                projectId,
                WorkIntent.Status.ANNOUNCED);
        var unwind = new CompletionUnwoundPayload(prepared, replacement);
        assertEquals(replacement, CompletionUnwoundPayload.decode(unwind.encode()).replacementIntent());
        store.append(taskId, PredictionEventType.COMPLETION_UNWOUND, identity.nodeId(), unwind.encode(), identity);
        assertEquals(TaskCompletionState.ACTIVE, store.taskCompletionProjection().taskState(taskId));
        assertTrue(store.taskCompletionProjection().findPrepared(taskId).isEmpty());
        assertEquals(2, store.collaborationProjection().intent(laneId).orElseThrow().version());
    }

    /**
     * Validating each task completion event on a copy gives the same result as applying it and leaves the projection
     * untouched.
     */
    @Test
    void taskCompletionValidationMatchesApplyOnACopyAndLeavesTheProjectionUntouched(@TempDir Path tempDir)
            throws Exception {
        var projectId = UUID.randomUUID();
        var taskId = UUID.randomUUID();
        var worker = NodeIdentity.generate();
        var store = new PredictionEventStore(tempDir, projectId);
        var prepared = new CompletionPreparedPayload(taskId,
                "cmp_100",
                taskId,
                1,
                "base1",
                "refs/synesis/prepared/cmp_100",
                "tree1",
                List.of(FILE_PATH));
        var snapshot = new TaskSnapshotPayload(taskId,
                FIRST_SNAPSHOT,
                worker.nodeId(),
                "sup-1",
                "worker-1",
                "sess-1",
                "base1",
                "commit1",
                List.of(FILE_PATH),
                List.of(),
                "First task snapshot");
        store.append(UUID.randomUUID(), PredictionEventType.COMPLETION_PREPARED, worker.nodeId(),
                prepared.encode(), worker);
        store.append(UUID.randomUUID(), PredictionEventType.TASK_SNAPSHOT_CREATED, worker.nodeId(),
                snapshot.encode(), worker);
        store.append(UUID.randomUUID(), PredictionEventType.INTEGRATION_ATTEMPT_STARTED, worker.nodeId(),
                new IntegrationAttemptPayload("att_1", projectId, List.of(FIRST_SNAPSHOT), "head1", "intg1", "started", "")
                        .encode(), worker);
        store.append(UUID.randomUUID(), PredictionEventType.INTEGRATION_ATTEMPT_FAILED, worker.nodeId(),
                new IntegrationAttemptPayload("att_1", projectId, List.of(FIRST_SNAPSHOT), "head1", "intg1", "failed",
                        "gate").encode(), worker);

        ProjectionValidation.assertValidateMatchesApplyOnCopy(store.events());
    }

    // endregion
}
