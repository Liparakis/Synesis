package org.synesis.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.integration.IntegrationAttemptPayload;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.domain.task.TaskSnapshotPayload;
import org.synesis.coordination.domain.task.TaskSnapshotRecord;
import org.synesis.coordination.persistence.PredictionEventStore;

import org.synesis.link.identity.IdentityBootstrap;

import org.synesis.workspace.agent.AgentStatus;
import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import org.synesis.workspace.application.integration.IntegrationWorkspaceService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.application.task.SnapshotRequest;
import org.synesis.workspace.application.task.TaskSnapshotService;
import org.synesis.workspace.application.workspace.mutation.PatchRequest;
import org.synesis.workspace.application.workspace.mutation.WorkspacePatchService;
import org.synesis.workspace.test.PortableTestCommand;
import org.synesis.workspace.test.ProviderTestSupport;
import org.synesis.workspace.test.TestGit;

/**
 * Deterministic acceptance of two isolated same-provider mutation lanes.
 */
@SuppressWarnings("MultipleOccurrences")
final class MultiChatLogicalWorkspaceTest {

    // region Tests

    /**
     * Proves that a lane announced after the default work group completed gets a fresh active group while the
     * completed one stays completed.
     */
    @Test
    void newDefaultLaneUsesFreshWorkGroupAfterDefaultGroupCompletes() throws Exception {
        Path root = Files.createTempDirectory("synesis-workgroup-terminal-");
        git(root, "init");
        ProjectLocation location = new ProjectApplicationService().init(root).location();
        Files.writeString(root.resolve("README.md"), "base\n");
        git(root, "add", ".");
        git(root, "commit", "-m", "base");

        ProviderTestSupport.install(location, "codex");
        var bindings = new ProviderSessionBindingService();
        bindings.ensure(location, "codex", "terminal-owner");
        bindings.ensure(location, "codex", "terminal-late");
        var collaboration = new WorkspaceCollaborationService();

        assertTrue(collaboration.announce(root, "codex", "terminal-owner", "initial", "complete", List.of(ResourceSelector.pathExact("src/initial.py"))).acquired());
        var original = collaboration.status(root).groups().stream().findFirst().orElseThrow();
        collaboration.closeWorkGroup(root, original.workGroupId(), org.synesis.coordination.domain.collaboration.WorkGroup.Status.COMPLETED, original.version());

        var late = collaboration.announce(root, "codex", "terminal-late", "new task", "complete", List.of(ResourceSelector.pathExact("src/new.py")));
        assertTrue(late.acquired());
        assertNotEquals(original.workGroupId(), late.intent().workGroupId());
        var groups = collaboration.status(root).groups();
        assertEquals(org.synesis.coordination.domain.collaboration.WorkGroup.Status.COMPLETED, groups.stream().filter(group -> group.workGroupId().equals(original.workGroupId())).findFirst().orElseThrow().status());
        assertEquals(org.synesis.coordination.domain.collaboration.WorkGroup.Status.ACTIVE, groups.stream().filter(group -> group.workGroupId().equals(late.intent().workGroupId())).findFirst().orElseThrow().status());
    }

    /**
     * Proves that two disjoint lanes patch, snapshot and integrate independently into one tree that passes
     * validation, and that an overlapping announcement is refused without changing the earlier claim.
     */
    @Test
    void disjointLanesMutateIndependentlyAndOverlapHasOneWinner() throws Exception {
        Path root = Files.createTempDirectory("synesis-workgroup-acceptance-");
        git(root, "init");
        ProjectLocation location = new ProjectApplicationService().init(root).location();
        Files.writeString(root.resolve("README.md"), "base\n");
        Files.createDirectories(root.resolve("tests"));
        Files.writeString(root.resolve("tests/test_lanes.py"), "def test_lane_outputs():\n    assert open('src/a.py').read().strip() == 'lane-a'\n    assert open('src/b.py').read().strip() == 'lane-b'\n");
        git(root, "add", ".");
        git(root, "commit", "-m", "base");
        var bindings = new ProviderSessionBindingService();
        ProviderTestSupport.install(location, "codex");
        var laneA = bindings.ensure(location, "codex", "chat-a").binding();
        var laneB = bindings.ensure(location, "codex", "chat-b").binding();
        var laneAWorktree = Path.of(laneA.worktreePath());
        var laneBWorktree = Path.of(laneB.worktreePath());
        assertNotEquals(laneA.worktreePath(), laneB.worktreePath());

        var collaboration = new WorkspaceCollaborationService();
        var chatAClaim = collaboration.announce(root, "codex", "chat-a", "group", "tests", List.of(ResourceSelector.pathExact("src/a.py")));
        assertTrue(chatAClaim.acquired());
        UUID group = chatAClaim.intent().workGroupId();
        var chatBClaim = collaboration.announce(root, "codex", "chat-b", "group", "tests", List.of(ResourceSelector.pathExact("src/b.py")));
        assertTrue(chatBClaim.acquired());
        var overlap = collaboration.announce(root,
                "codex",
                "chat-b",
                "overlap",
                "blocked",
                List.of(ResourceSelector.pathExact("src/a.py")),
                null,
                org.synesis.coordination.domain.collaboration.WorkIntent.Role.PRODUCER,
                List.of(),
                List.of(),
                chatBClaim.intent().intentId(),
                chatBClaim.intent().claimEpoch().value());
        assertFalse(overlap.acquired());
        assertFalse(overlap.conflicts().isEmpty());
        var chatBAfterOverlap = collaboration.status(root).intents().stream()
                .filter(intent -> intent.intentId().equals(chatBClaim.intent().intentId()))
                .findFirst()
                .orElseThrow();
        assertEquals(chatBClaim.intent().claimEpoch(), chatBAfterOverlap.claimEpoch());
        assertEquals(List.of(ResourceSelector.pathExact("src/b.py")), chatBAfterOverlap.selectors());
        assertEquals(1, collaboration.status(root).groups().stream().filter(candidate -> candidate.workGroupId().equals(group)).count());

        var patches = new WorkspacePatchService();
        assertSame(AgentStatus.COMPLETED, patches.applyPatch(new PatchRequest(root, "codex", "chat-a", "src/a.py", true, "a\n", null, List.of())).status());
        assertSame(AgentStatus.COMPLETED, patches.applyPatch(new PatchRequest(root, "codex", "chat-b", "src/b.py", true, "b\n", null, List.of())).status());
        assertTrue(Files.exists(laneAWorktree.resolve("src/a.py")));
        assertTrue(Files.exists(laneBWorktree.resolve("src/b.py")));

        Files.writeString(laneAWorktree.resolve("src/a.py"), "lane-a\n");
        Files.writeString(laneBWorktree.resolve("src/b.py"), "lane-b\n");
        String base = gitOutput(root, "rev-parse", "HEAD");
        var snapshots = new TaskSnapshotService();
        TaskSnapshotRecord snapshotA = snapshots.createSnapshot(new SnapshotRequest(UUID.randomUUID(), "node-a", "sup-a", "worker-a", "chat-a", laneAWorktree, root, "lane A", java.util.Optional.empty(), List.of(),
            SnapshotRequest.ClaimScope.unscoped(List.of(ResourceSelector.pathExact("src/a.py"))),
            SnapshotRequest.Lane.of(group, UUID.randomUUID(), WorkspaceCollaborationService.participantHandle(laneA.sessionId()), laneA.sessionId(), 1, List.of()),
            false, null, null));
        TaskSnapshotRecord snapshotB = snapshots.createSnapshot(new SnapshotRequest(UUID.randomUUID(), "node-b", "sup-b", "worker-b", "chat-b", laneBWorktree, root, "lane B", java.util.Optional.empty(), List.of(),
            SnapshotRequest.ClaimScope.unscoped(List.of(ResourceSelector.pathExact("src/b.py"))),
            SnapshotRequest.Lane.of(group, UUID.randomUUID(), WorkspaceCollaborationService.participantHandle(laneB.sessionId()), laneB.sessionId(), 1, List.of()),
            false, null, null));
        var integration = new IntegrationWorkspaceService();
        IntegrationWorkspaceService.IntegrationWorktreeResult integrated = integration.prepareIntegrationWorktree(root, "acceptance-" + UUID.randomUUID(), base, List.of(snapshotA, snapshotB));
        try {
            assertTrue(integrated.success(), integrated.failureReason());
            assertEquals("lane-a\n", Files.readString(integrated.worktreePath().resolve("src/a.py")).replace("\r\n", "\n"));
            assertEquals("lane-b\n", Files.readString(integrated.worktreePath().resolve("src/b.py")).replace("\r\n", "\n"));
            assertPortableValidation(integrated.worktreePath(), "src/a.py", "lane-a");
            assertPortableValidation(integrated.worktreePath(), "src/b.py", "lane-b");
        } finally {
            integration.removeIntegrationWorktree(integrated.worktreePath());
        }
        collaboration.release(root, "codex", "chat-a");
        assertTrue(collaboration.status(root).intents().stream().anyMatch(i -> i.selectors().contains(ResourceSelector.pathExact("src/b.py"))));
    }

    /**
     * Proves that joining a repair for a conflicting snapshot starts a new lane at the current control head with the
     * conflict materialised, refuses a dirty target, and is idempotent when repeated.
     */
    @Test
    void repairJoinMaterializesImmutableConflictIntoNewProviderLane() throws Exception {
        Path root = Files.createTempDirectory("synesis-repair-join-");
        git(root, "init");
        ProjectLocation location = new ProjectApplicationService().init(root).location();
        Files.writeString(root.resolve("README.md"), "base\n");
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/conflict.py"), "control-base\n");
        git(root, "add", ".");
        git(root, "commit", "-m", "base");
        ProviderTestSupport.install(location, "codex");
        var bindings = new ProviderSessionBindingService();
        var sourceBinding = bindings.ensure(location, "codex", "repair-source").binding();
        var sourceWorktree = Path.of(sourceBinding.worktreePath());
        var collaboration = new WorkspaceCollaborationService();
        List<ResourceSelector> selectors = List.of(ResourceSelector.pathExact("src/conflict.py"));
        var sourceClaim = collaboration.announce(root, "codex", "repair-source", "source", "repair", selectors);
        assertTrue(sourceClaim.acquired());
        var sourceIntentId = UUID.nameUUIDFromBytes(("codex:" + sourceBinding.sessionId()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        UUID group = sourceClaim.intent().workGroupId();
        Files.createDirectories(sourceWorktree.resolve("src"));
        Files.writeString(sourceWorktree.resolve("src/conflict.py"), "original\n");
        TaskSnapshotRecord snapshot = new TaskSnapshotService().createSnapshot(new SnapshotRequest(sourceClaim.intent().taskId(), "node", "sup", "worker", sourceBinding.sessionId(), sourceWorktree, root, "conflict", java.util.Optional.empty(), List.of(),
            SnapshotRequest.ClaimScope.unscoped(selectors),
            SnapshotRequest.Lane.of(group, sourceIntentId, WorkspaceCollaborationService.participantHandle(sourceBinding.sessionId()), sourceBinding.sessionId(), 1, List.of()),
            false, null, null));
        var bootstrap = new IdentityBootstrap(location.profile().resolve("link"));
        var identity = bootstrap.loadOrCreate().identity();
        var store = new PredictionEventStore(location.root().resolve(".synesis/coordination"), location.projectId());
        var payload = new TaskSnapshotPayload(snapshot.taskId(),
                snapshot.snapshotId(),
                snapshot.nodeId(),
                snapshot.supervisorId(),
                snapshot.workerId(),
                snapshot.providerSessionId(),
                snapshot.baseCommit(),
                snapshot.commitSha(),
                snapshot.changedPaths(),
                snapshot.capabilityDependencies(),
                snapshot.summary(),
                snapshot.provenance(),
                false);
        store.append(snapshot.taskId(), PredictionEventType.TASK_SNAPSHOT_CREATED, identity.nodeId(), payload.encode(), identity);

        // Advance the control checkout independently.  The repair lane must
        // start here, not at the source lane's stale base commit.
        Files.writeString(root.resolve("src/conflict.py"), "control-change\n");
        git(root, "add", "src/conflict.py");
        git(root, "commit", "-m", "control change");
        String currentControlHead = gitOutput(root, "rev-parse", "HEAD");
        var targetBinding = bindings.ensure(location, "codex", "repair-target").binding();
        var targetWorktree = Path.of(targetBinding.worktreePath());

        var attemptId = "repair-attempt-" + UUID.randomUUID();
        var started = new IntegrationAttemptPayload(attemptId, location.projectId(), List.of(snapshot.snapshotId()), currentControlHead, "", "started", "");
        store.append(UUID.randomUUID(), PredictionEventType.INTEGRATION_ATTEMPT_STARTED, identity.nodeId(), started.encode(), identity);
        var conflict = new IntegrationAttemptPayload(attemptId, location.projectId(), List.of(snapshot.snapshotId()), currentControlHead, "", "conflict", "merge conflict");
        store.append(UUID.randomUUID(), PredictionEventType.INTEGRATION_CONFLICTED, identity.nodeId(), conflict.encode(), identity);
        store.append(UUID.randomUUID(), PredictionEventType.REPAIR_REQUIRED, identity.nodeId(), conflict.encode(), identity);

        Files.writeString(targetWorktree.resolve("unowned.txt"), "must-not-be-adopted\n");
        IOException dirtyTarget = assertThrows(IOException.class, () -> collaboration.joinRepair(root, "codex", "repair-target", sourceIntentId, snapshot.snapshotId()));
        assertTrue(dirtyTarget.getMessage().startsWith("REPAIR_TARGET_DIRTY"), dirtyTarget.getMessage());
        assertTrue(collaboration.status(root).intents().stream().anyMatch(intent -> intent.intentId().equals(sourceIntentId) && intent.selectors().equals(selectors)));
        Files.delete(targetWorktree.resolve("unowned.txt"));

        var joined = collaboration.joinRepair(root, "codex", "repair-target", sourceIntentId, snapshot.snapshotId());
        assertTrue(joined.acquired());
        assertEquals(currentControlHead, gitOutput(targetWorktree, "rev-parse", "HEAD"));
        assertEquals(snapshot.commitSha(), gitOutput(targetWorktree, "rev-parse", "CHERRY_PICK_HEAD"));
        String conflicted = Files.readString(targetWorktree.resolve("src/conflict.py")).replace("\r\n", "\n");
        assertTrue(conflicted.contains("<<<<<<<"), conflicted);
        assertEquals(snapshot.commitSha(), gitOutput(root, "rev-parse", snapshot.provenance().snapshotRef()));
        assertTrue(collaboration.status(root).intents().stream()
                .anyMatch(intent -> intent.intentId().equals(joined.intent().intentId()) && intent.participant().equals(WorkspaceCollaborationService.participantHandle(targetBinding.sessionId()))));

        long repairEvents = new PredictionEventStore(location.root().resolve(".synesis/coordination"), location.projectId()).events().stream().filter(event -> event.type() == PredictionEventType.REPAIR_LANE_CREATED)
                .count();
        assertTrue(collaboration.joinRepair(root, "codex", "repair-target", sourceIntentId, snapshot.snapshotId()).acquired());
        long retriedRepairEvents = new PredictionEventStore(location.root().resolve(".synesis/coordination"), location.projectId()).events().stream()
                .filter(event -> event.type() == PredictionEventType.REPAIR_LANE_CREATED).count();
        assertEquals(repairEvents, retriedRepairEvents);
    }

    // endregion

    // region Helpers

    /**
     * Runs a Git command in {@code root} and returns its output.
     */
    private static String gitOutput(Path root, String... args) throws Exception {
        return TestGit.output(root, args);
    }

    /**
     * Runs a required Git command in {@code root}.
     */
    private static void git(Path root, String... args) throws Exception {
        TestGit.run(root, args);
    }

    /**
     * Runs the portable validation fixture in {@code worktree} and fails unless it accepts {@code relativePath}
     * holding {@code expected}.
     */
    private static void assertPortableValidation(Path worktree, String relativePath, String expected) throws Exception {
        Process validator = new ProcessBuilder(PortableTestCommand.fixture("validate", relativePath, expected)).directory(worktree.toFile()).redirectErrorStream(true).start();
        if (!validator.waitFor(5, TimeUnit.SECONDS)) {
            validator.destroyForcibly();
            fail("portable validation timed out for " + relativePath);
        }
        var output = new String(validator.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, validator.exitValue(), output);
    }

    // endregion
}
