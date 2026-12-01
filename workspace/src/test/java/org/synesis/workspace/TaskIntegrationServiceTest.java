package org.synesis.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.task.TaskSnapshotRecord;
import org.synesis.workspace.application.integration.IntegrationWorkspaceService;
import org.synesis.workspace.application.task.SnapshotRequest;
import org.synesis.workspace.application.task.TaskSnapshotService;

/**
 * Unit tests for task completion and integration application services.
 */
class TaskIntegrationServiceTest {

    // region Tests

    /**
     * Proves that a snapshot record keeps every field it was created with.
     */
    @Test
    void taskSnapshotRecordInvariants() {
        var taskId = UUID.randomUUID();
        var rec = new TaskSnapshotRecord(
                taskId, "snap_test", "node-1", "sup-1", "worker-1", "sess-1",
                "base", "commit", List.of("src/App.java"), List.of(), "Completed work",
                System.currentTimeMillis(),
                new org.synesis.coordination.domain.task.SnapshotProvenance(taskId, taskId, "node-1", "sess-1", 1, List.of(), List.of(), List.of(),
                        "commit", "commit"),
                false);

        assertEquals(taskId, rec.taskId());
        assertEquals("snap_test", rec.snapshotId());
        assertEquals("node-1", rec.nodeId());
        assertEquals("sup-1", rec.supervisorId());
        assertEquals("worker-1", rec.workerId());
        assertEquals("base", rec.baseCommit());
        assertEquals("commit", rec.commitSha());
        assertEquals(List.of("src/App.java"), rec.changedPaths());
        assertEquals("Completed work", rec.summary());
    }

    /**
     * Proves that the snapshot service can be created without arguments.
     */
    @Test
    void taskSnapshotServiceInstantiates() {
        var service = new TaskSnapshotService();
        assertNotNull(service);
    }

    /**
     * Proves that a lane with tracked, modified and untracked changes yields a snapshot commit that differs from the
     * head, lists the changed paths and is kept under a snapshot ref.
     */
    @Test
    void dirtyLaneProducesImmutableSnapshotIncludingUntrackedChanges(@TempDir Path root)
            throws Exception {
        git(root, "init");
        git(root, "config", "user.email", "test@example.invalid");
        git(root, "config", "user.name", "Test");
        Files.writeString(root.resolve("README.md"), "base\n");
        git(root, "add", "README.md");
        git(root, "commit", "-m", "base");
        String head = gitOutput(root, "rev-parse", "HEAD");
        Files.writeString(root.resolve("README.md"), "changed\n");
        Files.writeString(root.resolve("new.txt"), "new\n");

        TaskSnapshotRecord record = new TaskSnapshotService().createSnapshot(SnapshotRequest.forTask(UUID.randomUUID(), "node", "supervisor", "worker", "lane", root, root, "snapshot", java.util.Optional.empty(), List.of()));
        assertNotNull(record.commitSha());
        org.junit.jupiter.api.Assertions.assertNotEquals(head, record.commitSha());
        assertEquals(List.of("README.md", "new.txt"), record.changedPaths());
        assertEquals("refs/synesis/snapshots/" + record.snapshotId(),
                record.provenance()
                        .snapshotRef());
    }

    /**
     * Proves that a change inherited from a sibling lane's source does not count as publishable for another lane,
     * while the lane's own change does.
     */
    @Test
    void inheritedSiblingSourceChangeCannotAuthorizeAnotherLanePublication(@TempDir Path root)
            throws Exception {
        git(root, "init");
        git(root, "config", "user.email", "test@example.invalid");
        git(root, "config", "user.name", "Test");
        Files.writeString(root.resolve("todo.py"), "pass\n");
        Files.writeString(root.resolve("test_todo.py"), "def test_todo(): pass\n");
        git(root, "add", ".");
        git(root, "commit", "-m", "base");

        Files.writeString(root.resolve("test_todo.py"), "def test_todo(): assert True\n");
        git(root, "add", "test_todo.py");
        git(root, "commit", "-m", "integrated sibling snapshot");

        var service = new TaskSnapshotService();
        assertFalse(service.hasPublishableChanges(root,
                List.of(ResourceSelector.pathExact("todo.py")), null, false));
        assertTrue(service.hasPublishableChanges(root,
                List.of(ResourceSelector.pathExact("test_todo.py")), null, false));
    }

    /**
     * Proves that recovery content another lane claimed neither blocks the claimed lane's publication nor enters the
     * successor's snapshot, which holds only its own file.
     */
    @Test
    void foreignClaimedRecoveryContentDoesNotFenceOrEnterSuccessorSnapshot(@TempDir Path root)
            throws Exception {
        git(root, "init");
        git(root, "config", "user.email", "test@example.invalid");
        git(root, "config", "user.name", "Test");
        Files.writeString(root.resolve("README.md"), "base\n");
        git(root, "add", ".");
        git(root, "commit", "-m", "base");
        String base = gitOutput(root, "rev-parse", "HEAD");

        Files.writeString(root.resolve("issue_tracker.py"), "def answer(): return 42\n");
        Files.writeString(root.resolve("review-report.md"), "pending review\n");
        var laneClaim = ResourceSelector.pathExact("issue_tracker.py");
        var foreignClaim = ResourceSelector.pathExact("review-report.md");
        var service = new TaskSnapshotService();

        assertTrue(service.hasScopedPublishableChanges(root, List.of(laneClaim), List.of(laneClaim),
                List.of(foreignClaim), base));

        var laneId = UUID.randomUUID();
        TaskSnapshotRecord snapshot = service.createSnapshot(new SnapshotRequest(UUID.randomUUID(), "node", "supervisor", "worker", "lane", root, root, "successor correction", java.util.Optional.empty(), List.of(),
                new SnapshotRequest.ClaimScope(List.of(laneClaim), List.of(foreignClaim), true),
                new SnapshotRequest.Lane(UUID.randomUUID(), laneId, "agt_successor", "lane", 2, org.synesis.coordination.domain.collaboration.WorkIntent.defaultAuthorityLineage(laneId), List.of()),
                true, base, null));

        assertEquals(List.of("issue_tracker.py"), snapshot.changedPaths());
        assertEquals("issue_tracker.py", gitOutput(root, "diff", "--name-only", base,
                snapshot.commitSha()));
    }

    /**
     * Proves that content of a rejected snapshot does not count as a new revision until the claim changes.
     */
    @Test
    void rejectedSnapshotContentDoesNotCountAsRevisionUntilClaimChanges(@TempDir Path root)
            throws Exception {
        git(root, "init");
        git(root, "config", "user.email", "test@example.invalid");
        git(root, "config", "user.name", "Test");
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/Product.java"), "class Product { int value() { return 1; } }\n");
        git(root, "add", ".");
        git(root, "commit", "-m", "base");
        String baseCommit = gitOutput(root, "rev-parse", "HEAD");

        var rejectedContent = "class Product { int value() { return 2; } }\n";
        Files.writeString(root.resolve("src/Product.java"), rejectedContent);
        git(root, "add", ".");
        git(root, "commit", "-m", "rejected snapshot");
        String rejectedCommit = gitOutput(root, "rev-parse", "HEAD");
        var rejectedTask = UUID.randomUUID();
        var rejected = new TaskSnapshotRecord(
                rejectedTask, "snap_rejected", "node", "supervisor", "worker", "session",
                baseCommit, rejectedCommit, List.of("src/Product.java"), List.of(), "Rejected snapshot",
                System.currentTimeMillis(),
                new org.synesis.coordination.domain.task.SnapshotProvenance(rejectedTask, rejectedTask, "node", "session", 1, List.of(), List.of(),
                        List.of(), rejectedCommit, rejectedCommit),
                false);
        var service = new TaskSnapshotService();
        var claim = ResourceSelector.pathExact("src/Product.java");

        git(root, "reset", "--hard", baseCommit);
        git(root, "clean", "-fd");
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/Product.java"), rejectedContent);

        assertFalse(service.hasRevisionPublishableChanges(root, List.of(claim), baseCommit, rejected));

        Files.writeString(root.resolve("src/Product.java"),
                "class Product { int value() { return 3; } }\n");

        assertTrue(service.hasRevisionPublishableChanges(root, List.of(claim), baseCommit, rejected));
    }

    /**
     * Proves that a claimed publication is refused when it holds changes that the claim does not cover.
     */
    @Test
    void claimedPublicationRejectsUncoveredManagedChanges(@TempDir Path root) throws Exception {
        git(root, "init");
        git(root, "config", "user.email", "test@example.invalid");
        git(root, "config", "user.name", "Test");
        Files.writeString(root.resolve("README.md"), "base\n");
        git(root, "add", "README.md");
        git(root, "commit", "-m", "base");
        Files.writeString(root.resolve("README.md"), "unclaimed\n");
        var service = new TaskSnapshotService();
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> service.createSnapshot(new SnapshotRequest(UUID.randomUUID(), "node", "supervisor", "worker", "lane", root, root, "snapshot", java.util.Optional.empty(), List.of(),
                        SnapshotRequest.ClaimScope.unscoped(List.of(ResourceSelector.pathExact("src/claimed.py"))),
                        SnapshotRequest.Lane.of(UUID.randomUUID(), UUID.randomUUID(), "agt_test", "lane", 1, List.of()),
                        false, null, null)));
    }

    /**
     * Proves that two disjoint lanes of one participant worktree each publish a snapshot with only their own file.
     */
    @Test
    void sharedParticipantWorktreeCanPublishEachDisjointLaneSeparately(@TempDir Path root)
            throws Exception {
        git(root, "init");
        git(root, "config", "user.email", "test@example.invalid");
        git(root, "config", "user.name", "Test");
        Files.writeString(root.resolve("a.py"), "base-a\n");
        Files.writeString(root.resolve("b.py"), "base-b\n");
        git(root, "add", ".");
        git(root, "commit", "-m", "base");
        String base = gitOutput(root, "rev-parse", "HEAD");
        Files.writeString(root.resolve("a.py"), "lane-a\n");
        Files.writeString(root.resolve("b.py"), "lane-b\n");

        var snapshots = new TaskSnapshotService();
        var group = UUID.randomUUID();
        var laneA = UUID.randomUUID();
        var laneB = UUID.randomUUID();
        List<ResourceSelector> claims = List.of(ResourceSelector.pathExact("a.py"),
                ResourceSelector.pathExact("b.py"));
        assertTrue(snapshots.hasScopedPublishableChanges(root,
                List.of(ResourceSelector.pathExact("a.py")), claims, List.of(), base));
        TaskSnapshotRecord snapshotA = snapshots.createSnapshot(new SnapshotRequest(UUID.randomUUID(), "node", "supervisor", "worker", "lane", root, root, "lane A", java.util.Optional.empty(), List.of(),
                new SnapshotRequest.ClaimScope(List.of(ResourceSelector.pathExact("a.py")), List.of(), true),
                new SnapshotRequest.Lane(group, laneA, "agt_test", "lane", 1, org.synesis.coordination.domain.collaboration.WorkIntent.defaultAuthorityLineage(laneA), List.of()),
                false, base, null));
        TaskSnapshotRecord snapshotB = snapshots.createSnapshot(new SnapshotRequest(UUID.randomUUID(), "node", "supervisor", "worker", "lane", root, root, "lane B", java.util.Optional.empty(), List.of(),
                new SnapshotRequest.ClaimScope(List.of(ResourceSelector.pathExact("b.py")), List.of(), true),
                new SnapshotRequest.Lane(group, laneB, "agt_test", "lane", 1, org.synesis.coordination.domain.collaboration.WorkIntent.defaultAuthorityLineage(laneB), List.of()),
                false, base, null));

        assertEquals(List.of("a.py"), snapshotA.changedPaths());
        assertEquals(List.of("b.py"), snapshotB.changedPaths());
        assertEquals("a.py", gitOutput(root, "diff", "--name-only", base, snapshotA.commitSha()));
        assertEquals("b.py", gitOutput(root, "diff", "--name-only", base, snapshotB.commitSha()));
    }

    /**
     * Proves that preparing the same publication again returns the same snapshot and the commit pinned by the
     * prepared ref.
     */
    @Test
    void preparedPublicationIsIdempotentAndUsesThePinnedCommit(@TempDir Path root) throws Exception {
        git(root, "init");
        git(root, "config", "user.email", "test@example.invalid");
        git(root, "config", "user.name", "Test");
        Files.writeString(root.resolve("README.md"), "base\n");
        git(root, "add", "README.md");
        git(root, "commit", "-m", "base");
        Files.writeString(root.resolve("README.md"), "changed\n");
        var service = new TaskSnapshotService();
        var taskId = UUID.randomUUID();
        var laneId = UUID.randomUUID();
        TaskSnapshotRecord first = service.createSnapshot(new SnapshotRequest(taskId, "node", "supervisor", "worker", "lane", root, root, "snapshot", java.util.Optional.empty(), List.of(),
                SnapshotRequest.ClaimScope.unscoped(List.of()),
                SnapshotRequest.Lane.of(UUID.randomUUID(), laneId, "agt_test", "lane", 1, List.of()),
                false, null, null));
        String prepared = service.pinPreparedRef(root, first, "cmp_test");
        service.verifyPreparedRef(root, prepared, first.commitSha());
        service.promotePreparedRef(root,
                prepared,
                first.provenance()
                        .snapshotRef(),
                first.commitSha());

        TaskSnapshotRecord retry = service.createSnapshot(new SnapshotRequest(taskId, "node", "supervisor", "worker", "lane", root, root, "snapshot", java.util.Optional.of(first), List.of(),
                SnapshotRequest.ClaimScope.unscoped(List.of()),
                SnapshotRequest.Lane.of(UUID.randomUUID(), laneId, "agt_test", "lane", 1, List.of()),
                false, null, null));
        assertEquals(first.snapshotId(), retry.snapshotId());
        assertEquals(first.commitSha(),
                gitOutput(root,
                        "rev-parse",
                        first.provenance()
                                .snapshotRef()));
        assertEquals(first.commitSha(), gitOutput(root, "rev-parse", prepared));
    }

    /**
     * Proves that provider artifacts are recorded and left out of the source snapshot, which lists only the project
     * file.
     */
    @Test
    void providerArtifactsAreRecordedAndExcludedFromTheSourceSnapshot(@TempDir Path root)
            throws Exception {
        git(root, "init");
        git(root, "config", "user.email", "test@example.invalid");
        git(root, "config", "user.name", "Test");
        Files.writeString(root.resolve("README.md"), "base\n");
        git(root, "add", "README.md");
        git(root, "commit", "-m", "base");
        Files.writeString(root.resolve("README.md"), "changed\n");
        Files.createDirectories(root.resolve(".codex"));
        Files.writeString(root.resolve(".codex/session.json"), "runtime\n");

        TaskSnapshotRecord record = new TaskSnapshotService().createSnapshot(SnapshotRequest.forTask(UUID.randomUUID(), "node", "supervisor", "worker", "lane", root, root, "snapshot", java.util.Optional.empty(), List.of()));

        assertEquals(List.of("README.md"), record.changedPaths());
        assertNotEquals("UNRECORDED",
                record.provenance()
                        .artifactManifestDigest());
        assertEquals("", gitOutput(root, "ls-tree", "-r", "--name-only", record.commitSha(), ".codex"));
    }

    /**
     * Proves that generated Python bytecode stays out of the snapshots, so two disjoint snapshots integrate into one
     * worktree with both files.
     */
    @Test
    void generatedPythonBytecodeDoesNotConflictWhenDisjointSnapshotsIntegrate(@TempDir Path root)
            throws Exception {
        git(root, "init");
        git(root, "config", "user.email", "test@example.invalid");
        git(root, "config", "user.name", "Test");
        Files.writeString(root.resolve("README.md"), "base\n");
        git(root, "add", "README.md");
        git(root, "commit", "-m", "base");
        String base = gitOutput(root, "rev-parse", "HEAD");
        String fixtureId = UUID.randomUUID()
                .toString();
        Path laneA = root.resolveSibling(root.getFileName() + "-" + fixtureId + "-lane-a");
        Path laneB = root.resolveSibling(root.getFileName() + "-" + fixtureId + "-lane-b");
        git(root, "worktree", "add", "--detach", laneA.toString(), base);
        git(root, "worktree", "add", "--detach", laneB.toString(), base);
        try {
            Files.createDirectories(laneA.resolve("src"));
            Files.writeString(laneA.resolve("src/a.py"), "lane-a\n");
            Files.createDirectories(laneA.resolve("__pycache__"));
            Files.write(laneA.resolve("__pycache__/a.cpython-313.pyc"), new byte[]{1, 2, 3});

            Files.createDirectories(laneB.resolve("src/__pycache__"));
            Files.writeString(laneB.resolve("src/b.py"), "lane-b\n");
            Files.write(laneB.resolve("src/__pycache__/b.cpython-313.pyc"), new byte[]{4, 5, 6});

            var snapshots = new TaskSnapshotService();
            var group = UUID.randomUUID();
            TaskSnapshotRecord snapshotA = snapshots.createSnapshot(new SnapshotRequest(UUID.randomUUID(), "node-a", "sup-a", "worker-a", "lane-a", laneA, root, "lane A", java.util.Optional.empty(), List.of(),
                    SnapshotRequest.ClaimScope.unscoped(List.of(ResourceSelector.pathExact("src/a.py"))),
                    SnapshotRequest.Lane.of(group, UUID.randomUUID(), "participant-a", "binding-a", 1, List.of()),
                    false, null, null));
            TaskSnapshotRecord snapshotB = snapshots.createSnapshot(new SnapshotRequest(UUID.randomUUID(), "node-b", "sup-b", "worker-b", "lane-b", laneB, root, "lane B", java.util.Optional.empty(), List.of(),
                    SnapshotRequest.ClaimScope.unscoped(List.of(ResourceSelector.pathExact("src/b.py"))),
                    SnapshotRequest.Lane.of(group, UUID.randomUUID(), "participant-b", "binding-b", 1, List.of()),
                    false, null, null));

            assertEquals(List.of("src/a.py"), snapshotA.changedPaths());
            assertEquals(List.of("src/b.py"), snapshotB.changedPaths());
            assertFalse(gitOutput(laneA, "ls-tree", "-r", "--name-only", snapshotA.commitSha())
                    .contains("__pycache__"));
            assertFalse(gitOutput(laneB, "ls-tree", "-r", "--name-only", snapshotB.commitSha())
                    .contains("__pycache__"));

            var integration = new IntegrationWorkspaceService();
            IntegrationWorkspaceService.IntegrationWorktreeResult result =
                    integration.prepareIntegrationWorktree(root, "pycache-artifact-" + UUID.randomUUID(),
                            base,
                            List.of(snapshotA, snapshotB));
            try {
                assertTrue(result.success(), result.failureReason());
                assertEquals("lane-a\n",
                        Files.readString(result.worktreePath()
                                        .resolve("src/a.py"))
                                .replace("\r\n", "\n"));
                assertEquals("lane-b\n",
                        Files.readString(result.worktreePath()
                                        .resolve("src/b.py"))
                                .replace("\r\n", "\n"));
                assertFalse(Files.exists(result.worktreePath()
                        .resolve("__pycache__")));
                assertFalse(Files.exists(result.worktreePath()
                        .resolve("src/__pycache__")));
            } finally {
                integration.removeIntegrationWorktree(result.worktreePath());
            }
        } finally {
            git(root, "worktree", "remove", "--force", laneA.toString());
            git(root, "worktree", "remove", "--force", laneB.toString());
        }
    }

    /**
     * Proves that a changed managed contract file makes publication fail instead of being dropped silently.
     */
    @Test
    void managedContractChangesAreNotSilentlyDropped(@TempDir Path root) throws Exception {
        git(root, "init");
        git(root, "config", "user.email", "test@example.invalid");
        git(root, "config", "user.name", "Test");
        Files.writeString(root.resolve("README.md"), "base\n");
        git(root, "add", "README.md");
        git(root, "commit", "-m", "base");
        // The managed contract is the project file; AGENTS.md is the user's own source since ADR-0103 decision 9.
        Files.createDirectories(root.resolve(".synesis"));
        Files.writeString(root.resolve(".synesis/project.json"), "changed\n");

        IllegalStateException failure = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class,
                () -> new TaskSnapshotService().createSnapshot(SnapshotRequest.forTask(UUID.randomUUID(), "node", "supervisor", "worker", "lane", root, root, "snapshot", java.util.Optional.empty(), List.of())));
        assertTrue(failure.getMessage()
                .startsWith("SNAPSHOT_ARTIFACT_POLICY:"));
    }

    // endregion

    // region Helpers

    /**
     * Runs a required Git command in {@code root}.
     */
    private static void git(Path root, String... args) throws Exception {
        org.synesis.workspace.test.TestGit.run(root, args);
    }

    /**
     * Runs a Git command in {@code root} and returns its output.
     */
    private static String gitOutput(Path root, String... args) throws Exception {
        return org.synesis.workspace.test.TestGit.output(root, args);
    }

    // endregion
}
