package org.synesis.coordination.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.application.WorkIntentService;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.domain.integration.IntegrationAttemptPayload;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.domain.task.RemergeSnapshotPayload;
import org.synesis.coordination.domain.task.SnapshotProvenance;
import org.synesis.coordination.domain.task.TaskSnapshotPayload;
import org.synesis.link.identity.NodeIdentity;

/**
 * A re-merge snapshot acts for the participant of its inner snapshot's provenance, so only the computer that
 * introduced that participant may write it (ADR-0098 step 5).
 */
final class RemergeAttributionTest {

    // region Constants

    /**
     * ID of the snapshot that is re-merged.
     */
    private static final String ORIGINAL_SNAPSHOT = "snap_original";

    /**
     * ID of the snapshot the re-merge produces.
     */
    private static final String REMERGE_SNAPSHOT = "snap_remerge";

    // endregion

    // region Fields

    /**
     * Project ID shared by both computers.
     */
    private final UUID project = UUID.randomUUID();

    /**
     * Project folder of the leader computer.
     */
    private Path leaderRoot;

    /**
     * Project folder of the member computer.
     */
    private Path memberRoot;

    /**
     * Identity of the leader node.
     */
    private NodeIdentity leader;

    /**
     * Identity of the member node.
     */
    private NodeIdentity member;

    // endregion

    // region Setup

    /**
     * Creates both identities and registers the member folder as following the leader.
     */
    @BeforeEach
    void setUp(@TempDir Path temp) throws Exception {
        leaderRoot = temp.resolve("leader");
        memberRoot = temp.resolve("member");
        leader = NodeIdentity.generate();
        member = NodeIdentity.generate();
        ReplicationRole.register(memberRoot, ReplicationRole.memberOf(leader.nodeId()));
    }

    /**
     * Restores the member folder to the leader role so the temporary folder can be removed cleanly.
     */
    @AfterEach
    void tearDown() throws Exception {
        ReplicationRole.register(memberRoot, ReplicationRole.leader());
    }

    // endregion

    // region Tests

    /**
     * A member that holds the leader's log as a copy is refused when it appends a re-merge snapshot for the leader's
     * participant, while the leader appends it.
     */
    @Test
    void onlyTheComputerThatIntroducedTheParticipantWritesItsReMergeSnapshot() throws Exception {
        var lane = UUID.randomUUID();
        var held = new WorkIntent(lane,
                project,
                "agt-a",
                "codex",
                UUID.randomUUID(),
                "Build a board",
                "CRUD",
                "base",
                List.of(ResourceSelector.pathExact("src/a.py")),
                1,
                UUID.randomUUID(),
                WorkIntent.defaultAuthorityLineage(lane),
                WorkIntent.Status.ANNOUNCED);
        var leaderStore = new PredictionEventStore(leaderRoot, project);
        assertTrue(new WorkIntentService(leaderStore, leader).announce(held).acquired());
        byte[] original = snapshot(held, ORIGINAL_SNAPSHOT, false).encode();
        leaderStore.append(held.taskId(), PredictionEventType.TASK_SNAPSHOT_CREATED, leader.nodeId(), original, leader);
        leaderStore.append(held.taskId(),
                PredictionEventType.INTEGRATION_ATTEMPT_STARTED,
                leader.nodeId(),
                new IntegrationAttemptPayload("att_original", project, List.of(ORIGINAL_SNAPSHOT), "base",
                        "integration", "started", "").encode(),
                leader);
        leaderStore.append(held.taskId(), PredictionEventType.TASK_INTEGRATED, leader.nodeId(), original, leader);

        // The member holds the leader's log as a copy, so it knows the original, but not as the lane's introducer.
        List<byte[]> entries = leaderStore.entriesAfter(PredictionEventStore.OWN_LOG, 0, 1000, Integer.MAX_VALUE);
        var memberStore = new PredictionEventStore(memberRoot, project);
        assertEquals(entries.size(), memberStore.placeCopies(leader.nodeId(), entries));
        long before = memberStore.events().size();

        byte[] remerge = new RemergeSnapshotPayload("remerge-1", ORIGINAL_SNAPSHOT, "other-head", "own-head", "result",
                snapshot(held, REMERGE_SNAPSHOT, true)).encode();
        IOException refusal = assertThrows(IOException.class, () -> memberStore.append(held.taskId(),
                PredictionEventType.REMERGE_SNAPSHOT_CREATED, member.nodeId(), remerge, member));

        assertEquals("PARTICIPANT_NOT_OWNED_BY_SIGNER", refusal.getMessage());
        assertEquals(before, memberStore.events().size());
        assertTrue(memberStore.taskCompletionProjection().findSnapshotById(REMERGE_SNAPSHOT).isEmpty());

        leaderStore.append(held.taskId(), PredictionEventType.REMERGE_SNAPSHOT_CREATED, leader.nodeId(), remerge,
                leader);
        assertTrue(leaderStore.taskCompletionProjection().findSnapshotById(REMERGE_SNAPSHOT).isPresent());
    }

    // endregion

    // region Helpers

    /**
     * Builds the task snapshot payload of a lane for a snapshot ID.
     */
    private static TaskSnapshotPayload snapshot(WorkIntent lane, String snapshotId, boolean reviewRequired) {
        return new TaskSnapshotPayload(lane.taskId(),
                snapshotId,
                "node",
                "supervisor",
                "worker",
                "session-" + lane.participant(),
                "base",
                "commit-" + snapshotId,
                List.of("src/a.py"),
                List.of(),
                "work",
                new SnapshotProvenance(lane.workGroupId(),
                        lane.intentId(),
                        lane.authorityLineageId(),
                        lane.participant(),
                        "session-" + lane.participant(),
                        1,
                        List.of(),
                        List.of(),
                        List.of("PATH:src/a.py"),
                        "refs/synesis/snapshots/" + snapshotId,
                        "integrity",
                        "artifacts"),
                reviewRequired);
    }

    // endregion
}
