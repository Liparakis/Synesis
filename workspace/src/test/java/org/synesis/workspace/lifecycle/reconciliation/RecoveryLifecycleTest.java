package org.synesis.workspace.lifecycle.reconciliation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;

import org.synesis.coordination.application.WorkIntentService;
import org.synesis.coordination.domain.collaboration.Participant;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.persistence.PredictionEventStore;

import org.synesis.link.identity.IdentityBootstrap;

import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.infrastructure.process.ProcessInspector;
import org.synesis.workspace.lifecycle.lease.SessionLeaseRecord;
import org.synesis.workspace.lifecycle.lease.SessionLeaseService;
import org.synesis.workspace.lifecycle.lease.SessionLeaseState;
import org.synesis.workspace.lifecycle.lease.SessionLeaseStore;
import org.synesis.workspace.lifecycle.lease.SessionProcessIdentity;

/**
 * Verifies crash recovery admission and terminal-participant fencing.
 */
class RecoveryLifecycleTest {

    // region Constants

    /**
     * Directory name of the control checkout under the temporary directory.
     */
    private static final String CONTROL_REPO = "control-repo";

    // endregion

    // region Tests

    /**
     * Proves reconciling on admission suspends the dead participant, holds its recovery snapshot exactly once, and does nothing the second time.
     */
    @Test
    void admissionReconciliationFencesDeadLaneAndHoldsSnapshot(@TempDir Path tempDir) throws Exception {
        Path controlRoot = initializedProject(tempDir.resolve(CONTROL_REPO));
        Lane lane = deadLane(controlRoot, "dead-admission-connection");
        var leaseStore = new SessionLeaseStore();
        var service = new ReconciliationService(new ProjectApplicationService(), new SessionLeaseService(leaseStore, _ -> java.util.Optional.empty()), leaseStore, new ReconciliationPlanStore());

        var result = service.reconcileOnAdmission(controlRoot);

        assertTrue(result.isPresent());
        var replayed = new PredictionEventStore(lane.location.root().resolve(".synesis/coordination"), lane.location.projectId());
        assertEquals(Participant.State.RECOVERY_HELD, replayed.collaborationProjection().participantState(lane.participant).orElseThrow());
        assertEquals(1, replayed.events().stream().filter(event -> event.type() == org.synesis.coordination.domain.prediction.PredictionEventType.PARTICIPANT_SUSPENDED).count());
        assertEquals(1, replayed.events().stream().filter(event -> event.type() == org.synesis.coordination.domain.prediction.PredictionEventType.RECOVERY_SNAPSHOT_HELD).count());

        assertTrue(service.reconcileOnAdmission(controlRoot).isEmpty());
        var afterReplay = new PredictionEventStore(lane.location.root().resolve(".synesis/coordination"), lane.location.projectId());
        assertEquals(1, afterReplay.events().stream().filter(event -> event.type() == org.synesis.coordination.domain.prediction.PredictionEventType.PARTICIPANT_SUSPENDED).count());
        assertEquals(1, afterReplay.events().stream().filter(event -> event.type() == org.synesis.coordination.domain.prediction.PredictionEventType.RECOVERY_SNAPSHOT_HELD).count());
    }

    /**
     * Proves a cleanly closed lease with unfinished work is held for recovery with a snapshot at once, and the old session's heartbeat is fenced.
     */
    @Test
    void cleanTransportClosurePreservesUnfinishedClaimsAndSnapshotsImmediately(@TempDir Path tempDir) throws Exception {
        Path controlRoot = initializedProject(tempDir.resolve(CONTROL_REPO));
        Lane lane = deadLane(controlRoot, "clean-eof-connection");
        var leaseStore = new SessionLeaseStore();
        SessionLeaseRecord previous = leaseStore.load(controlRoot, "clean-eof-connection").orElseThrow();
        leaseStore.save(controlRoot,
                new SessionLeaseRecord(previous.schemaVersion(),
                        previous.projectId(),
                        previous.provider(),
                        previous.connectionInstanceId(),
                        previous.workerNodeId(),
                        previous.sessionId(),
                        previous.processIdentity(),
                        previous.synesisVersion(),
                        previous.createdAtEpochMillis(),
                        System.currentTimeMillis(),
                        SessionLeaseState.CLOSED_CLEANLY));
        var service = new ReconciliationService(new ProjectApplicationService(),
                new SessionLeaseService(leaseStore, _ -> java.util.Optional.empty()),
                leaseStore,
                new ReconciliationPlanStore());

        var result = service.reconcileOnAdmission(controlRoot);

        assertTrue(result.isPresent());
        var replayed = new PredictionEventStore(lane.location.root().resolve(".synesis/coordination"), lane.location.projectId());
        assertEquals(Participant.State.RECOVERY_HELD,
                replayed.collaborationProjection().participantState(lane.participant).orElseThrow());
        assertTrue(replayed.collaborationProjection().recoverySnapshotReference(lane.participant).orElseThrow().contains("#"));
        assertEquals(1,
                replayed.events().stream().filter(event -> event.type() == org.synesis.coordination.domain.prediction.PredictionEventType.PARTICIPANT_SUSPENDED).count());
        assertEquals(1,
                replayed.events().stream().filter(event -> event.type() == org.synesis.coordination.domain.prediction.PredictionEventType.RECOVERY_SNAPSHOT_HELD).count());
        CoordinationException fenced = assertThrows(CoordinationException.class,
                () -> new WorkIntentService(replayed, lane.identity).heartbeat(lane.participant));
        assertEquals("SESSION_EPOCH_FENCED", fenced.code());
    }

    /**
     * Proves a dead lane is left active while its heartbeat is inside the abrupt-loss grace period and held for recovery once it is past it.
     */
    @Test
    void repeatedReconciliationWaitsForAbruptLossGraceThenHoldsLane(@TempDir Path tempDir) throws Exception {
        Path controlRoot = initializedProject(tempDir.resolve(CONTROL_REPO));
        Lane lane = deadLane(controlRoot, "grace-dead-connection");
        var leaseStore = new SessionLeaseStore();
        SessionLeaseRecord previous = leaseStore.load(controlRoot, "grace-dead-connection").orElseThrow();
        long now = System.currentTimeMillis();
        leaseStore.save(controlRoot,
                new SessionLeaseRecord(previous.schemaVersion(), previous.projectId(), previous.provider(), previous.connectionInstanceId(),
                        previous.workerNodeId(), previous.sessionId(), previous.processIdentity(), previous.synesisVersion(),
                        previous.createdAtEpochMillis(), now, SessionLeaseState.ACTIVE));
        var service = new ReconciliationService(new ProjectApplicationService(),
                new SessionLeaseService(leaseStore, _ -> java.util.Optional.empty()), leaseStore, new ReconciliationPlanStore());

        assertTrue(service.reconcileEligible(controlRoot).isEmpty());
        var beforeGrace = new PredictionEventStore(lane.location.root().resolve(".synesis/coordination"), lane.location.projectId());
        assertEquals(Participant.State.ACTIVE, beforeGrace.collaborationProjection().participantState(lane.participant).orElseThrow());

        leaseStore.save(controlRoot,
                new SessionLeaseRecord(previous.schemaVersion(), previous.projectId(), previous.provider(), previous.connectionInstanceId(),
                        previous.workerNodeId(), previous.sessionId(), previous.processIdentity(), previous.synesisVersion(),
                        previous.createdAtEpochMillis(), now - Duration.ofMinutes(6).toMillis(), SessionLeaseState.ACTIVE));
        assertTrue(service.reconcileEligible(controlRoot).isPresent());
        var afterGrace = new PredictionEventStore(lane.location.root().resolve(".synesis/coordination"), lane.location.projectId());
        assertEquals(Participant.State.RECOVERY_HELD, afterGrace.collaborationProjection().participantState(lane.participant).orElseThrow());
    }

    /**
     * Proves a plan prepared for a participant that completed before execution skips its actions as stale and suspends nobody.
     */
    @Test
    void stalePlanCannotSuspendParticipantThatCompletedBeforeExecution(@TempDir Path tempDir) throws Exception {
        Path controlRoot = initializedProject(tempDir.resolve(CONTROL_REPO));
        Lane lane = deadLane(controlRoot, "dead-stale-plan-connection");
        var leaseStore = new SessionLeaseStore();
        var leaseService = new SessionLeaseService(leaseStore, _ -> java.util.Optional.empty());
        var service = new ReconciliationService(new ProjectApplicationService(), leaseService, leaseStore, new ReconciliationPlanStore());

        ReconciliationPlan plan = service.preparePlan(controlRoot);
        new WorkIntentService(new PredictionEventStore(lane.location.root().resolve(".synesis/coordination"), lane.location.projectId()), lane.identity).release(lane.intent.intentId(), lane.participant);

        ReconciliationService.ReconciliationExecutionSummary result = service.executePlan(controlRoot, plan.planId());

        assertEquals("SUCCESS", result.resultStatus());
        assertEquals(2, result.skippedStaleCount());
        var replayed = new PredictionEventStore(lane.location.root().resolve(".synesis/coordination"), lane.location.projectId());
        assertEquals(Participant.State.COMPLETED, replayed.collaborationProjection().participantState(lane.participant).orElseThrow());
        assertEquals(0, replayed.events().stream().filter(event -> event.type() == org.synesis.coordination.domain.prediction.PredictionEventType.PARTICIPANT_SUSPENDED).count());
    }

    // endregion

    // region Helpers

    /**
     * Runs a Git command in the root and fails the test on a non-zero exit.
     */
    private static void git(Path root, String... arguments) throws Exception {
        org.synesis.workspace.test.TestGit.run(root, arguments);
    }

    /**
     * Initialises a Git repository with one commit at the root, initialises a project in it, and returns the root.
     */
    private static Path initializedProject(Path root) throws Exception {
        Files.createDirectories(root);
        git(root, "init");
        git(root, "config", "user.name", "Test User");
        git(root, "config", "user.email", "test@example.com");
        Files.writeString(root.resolve("README.md"), "# Test Repo\n");
        git(root, "add", ".");
        git(root, "commit", "-m", "Initial commit");
        new ProjectApplicationService().init(root);
        return root;
    }

    /**
     * Binds a lane for the connection, leaves unfinished work in it, announces a work intent for it, and saves a stale active lease whose process is gone.
     */
    private static Lane deadLane(Path controlRoot, String connection) throws Exception {
        ProjectLocation location = new ProjectApplicationService().locate(controlRoot);
        ProviderSessionBindingService.Binding binding = new ProviderSessionBindingService().ensure(location, "codex", connection).binding();
        Path worktree = Path.of(binding.worktreePath());
        Files.writeString(worktree.resolve("interrupted.txt"), "uncommitted recovery evidence\n");

        String participant = WorkspaceCollaborationService.participantHandle(binding.sessionId());
        var identity = new IdentityBootstrap(location.profile().resolve("link")).loadOrCreate().identity();
        var store = new PredictionEventStore(location.root().resolve(".synesis/coordination"), location.projectId());
        var intent = new WorkIntent(UUID.randomUUID(),
                location.projectId(),
                participant,
                "codex",
                UUID.randomUUID(),
                "interrupted work",
                "recover the lane",
                binding.baseCommit(),
                List.of(ResourceSelector.pathExact("interrupted.txt")),
                1,
                WorkIntent.Status.ANNOUNCED);
        assertTrue(new WorkIntentService(store, identity).announce(intent).acquired());

        long staleSince = System.currentTimeMillis() - 600_000L;
        new SessionLeaseStore().save(controlRoot,
                new SessionLeaseRecord(1,
                        location.projectId().toString(),
                        "codex",
                        connection,
                        "worker-dead",
                        binding.sessionId(),
                        new SessionProcessIdentity(99_999L, "java", "SynesisMcpServer", staleSince, "dead-connection"),
                        "0.1.0-SNAPSHOT",
                        staleSince,
                        staleSince,
                        SessionLeaseState.ACTIVE));
        return new Lane(location, binding, participant, intent, identity);
    }

    // endregion

    // region Types

    /**
     * A dead lane under test: where it is bound, who owns it, and the work intent and identity that announced it.
     */
    private record Lane(ProjectLocation location, ProviderSessionBindingService.Binding binding, String participant, WorkIntent intent, org.synesis.link.identity.NodeIdentity identity) {


    }

    // endregion
}
