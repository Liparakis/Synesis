package org.synesis.workspace.transport.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;

import org.synesis.coordination.application.CoordinationService;
import org.synesis.coordination.application.MembershipService;
import org.synesis.coordination.domain.command.CoordinationCommand;
import org.synesis.coordination.domain.ownership.OwnershipClaim;
import org.synesis.coordination.domain.task.CoordinationTask;
import org.synesis.coordination.domain.task.TaskClaim;
import org.synesis.coordination.replication.LeaderReplication;
import org.synesis.coordination.application.WorkGroupService;
import org.synesis.coordination.application.WorkIntentService;
import org.synesis.coordination.domain.collaboration.CollaborationCodec;
import org.synesis.coordination.domain.collaboration.LaneGrant;
import org.synesis.coordination.domain.collaboration.ReviewValidationPayload;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.domain.task.SnapshotProvenance;
import org.synesis.coordination.domain.task.TaskSnapshotPayload;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.WorkGroup;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.persistence.PredictionEventStore;

import org.synesis.link.identity.NodeIdentity;

import org.synesis.workspace.application.project.ProjectInitResult;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.provider.ProviderApplicationService;
import org.synesis.workspace.discovery.KnownProjectRegistry;
import org.synesis.workspace.doctor.DoctorService;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.transport.control.network.NetworkPeer;
import org.synesis.workspace.transport.control.network.NetworkRoute;
import org.synesis.workspace.transport.control.network.NetworkSnapshot;
import org.synesis.workspace.transport.control.network.OverlayEdge;
import org.synesis.workspace.transport.control.network.OverlayMember;
import org.synesis.workspace.transport.control.network.OverlaySummary;
import org.synesis.workspace.transport.control.network.RelayState;

/**
 * Checks that the control-plane read model projects durable coordination, review, trash, membership and diagnostics
 * state into the snapshot that the UI reads.
 */
class ControlPlaneReadModelTest {

    // region Fields

    /**
     * The temporary directory that holds the projects of a test.
     */
    @TempDir
    Path temp;

    // endregion

    // region Tests

    /**
     * Proves that durable work groups, claims, peers, routes, overlay and relay state are projected into the snapshot
     * and that its sections serialise in a stable order.
     */
    @Test
    void mapsDurableWorkGroupClaimsAndDistinctNetworkViews() throws Exception {
        Path root = temp.resolve("project");
        Path synesis = root.resolve(".synesis");
        Path profile = synesis.resolve("local/profile");
        Files.createDirectories(profile);
        var projectId = UUID.randomUUID();
        var location = new ProjectLocation(root, synesis, root.resolve("project.json"), profile, projectId, Instant.now());
        Path coordinationRoot = location.coordinationDirectory();
        var signer = NodeIdentity.generate();
        var writer = new PredictionEventStore(coordinationRoot, projectId);
        var groupId = UUID.randomUUID();
        new WorkGroupService(writer, signer).create(new WorkGroup(groupId, projectId, "shared goal", "shared acceptance", 1, WorkGroup.Status.ACTIVE));
        var intentId = UUID.randomUUID();
        var intent = new WorkIntent(intentId,
                projectId,
                "agt_demo",
                "codex",
                UUID.randomUUID(),
                "implement the slice",
                "tests pass",
                "HEAD",
                List.of(ResourceSelector.pathExact("src/App.java")),
                1,
                groupId,
                WorkIntent.defaultAuthorityLineage(intentId),
                WorkIntent.Status.ANNOUNCED,
                WorkIntent.Role.PRODUCER);
        new WorkIntentService(new PredictionEventStore(coordinationRoot, projectId), signer).announce(intent);

        var current = new PredictionEventStore(coordinationRoot, projectId);
        var coordination = new CoordinationService(current, signer);
        var network = new NetworkSnapshot("HEALTHY",
                List.of(new NetworkPeer("node-b", "session-b", "ALIVE", true, "2026-09-08T00:00:00Z", true, "HEALTHY")),
                List.of(new NetworkRoute("PEER_TRANSIT", "node-c", List.of("node-a", "node-b", "node-c"), "node-b", "")),
                new OverlaySummary("CURRENT",
                        "node-a",
                        4,
                        3,
                        "2026-09-08T01:00:00Z",
                        List.of(new OverlayMember("node-a", "CURRENT"), new OverlayMember("node-b", "CURRENT")),
                        List.of(new OverlayEdge("node-a", "node-b", "DIRECT")),
                        List.of(new OverlayEdge("node-a", "node-c", "DESIRED"))),
                new RelayState("CONNECTED", "127.0.0.1:48124", 2, true, true, "relay-node", true, 1));
        var model = new ControlPlaneReadModel(location, coordination, new ProviderApplicationService(), new DoctorService(), () -> network, null);
        Map<String, Object> snapshot = model.snapshot();

        @SuppressWarnings("unchecked") List<Map<String, Object>> groups = (List<Map<String, Object>>) snapshot.get("workgroups");
        assertEquals(1, groups.size());
        assertEquals(groupId.toString(), groups.getFirst().get("id"));
        assertEquals(List.of("agt_demo"), groups.getFirst().get("participants"));

        @SuppressWarnings("unchecked") List<Map<String, Object>> claims = (List<Map<String, Object>>) snapshot.get("claims");
        assertEquals(1, claims.size());
        assertEquals(intentId.toString(), claims.getFirst().get("intentId"));

        @SuppressWarnings("unchecked") Map<String, Object> networkMap = (Map<String, Object>) snapshot.get("network");
        @SuppressWarnings("unchecked") List<Map<String, Object>> peers = (List<Map<String, Object>>) networkMap.get("peers");
        @SuppressWarnings("unchecked") List<Map<String, Object>> routes = (List<Map<String, Object>>) networkMap.get("routes");
        assertEquals(1, peers.size());
        assertEquals("node-b", peers.getFirst().get("nodeId"));
        assertEquals("PEER_TRANSIT", routes.getFirst().get("kind"));
        assertTrue(networkMap.get("overlay").toString().contains("memberCount=3"));
        assertTrue(networkMap.get("overlay").toString().contains("directEdges"));
        assertTrue(networkMap.get("relay").toString().contains("CONNECTED"));

        assertSerializedKeyOrder(model, groupId);
        assertEquals(snapshot.get("network"), model.network());
        assertEquals(snapshot.get("agents"), model.agents());
        assertEquals(snapshot.get("workgroups"), model.workgroups());
        assertEquals(snapshot.get("claims"), model.claims());
        assertEquals(snapshot.get("capabilities"), model.capabilities());
    }

    /** ADR-0098 step 7, designer items 12 to 16: the snapshot lists the trash, oldest first, with who trashed it and whether it was emptied. */
    @Test
    void listsTheTrashInTheSnapshot() throws Exception {
        Path root = temp.resolve("trash");
        Path synesis = root.resolve(".synesis");
        Path profile = synesis.resolve("local/profile");
        Files.createDirectories(profile);
        var projectId = UUID.randomUUID();
        var location = new ProjectLocation(root, synesis, root.resolve("project.json"), profile, projectId, Instant.now());
        var signer = NodeIdentity.generate();
        var writer = new PredictionEventStore(location.coordinationDirectory(), projectId);
        var groupId = UUID.randomUUID();
        new WorkGroupService(writer, signer).create(new WorkGroup(groupId, projectId, "goal", "acceptance", 1, WorkGroup.Status.ACTIVE));
        var laneId = UUID.randomUUID();
        var lane = new WorkIntent(laneId, projectId, "agt-trash", "codex", UUID.randomUUID(), "implement", "acceptance", "HEAD",
                List.of(ResourceSelector.pathExact("src/T.java")), 1, groupId, WorkIntent.defaultAuthorityLineage(laneId), WorkIntent.Status.ANNOUNCED);
        new WorkIntentService(writer, signer).announce(lane);
        ControlPlaneReadModel before = model(location, signer, projectId, root);
        assertEquals(List.of(), before.snapshot().get("trash"));

        org.synesis.coordination.application.TrashService trash = new org.synesis.coordination.application.TrashService(new PredictionEventStore(location.coordinationDirectory(), projectId), signer);
        trash.trash(new org.synesis.coordination.domain.trash.TrashEntries.WorkTrashed(laneId, 1, lane.taskId(), groupId, "a".repeat(40), "TAKEN_OVER"));
        UUID restored = trash.restore(laneId, 1);
        Map<String, Object> snapshot = model(location, signer, projectId, root).snapshot();

        @SuppressWarnings("unchecked") List<Map<String, Object>> items = (List<Map<String, Object>>) snapshot.get("trash");
        assertEquals(1, items.size());
        Map<String, Object> item = items.getFirst();
        assertEquals(laneId.toString(), item.get("laneId"));
        assertEquals(1L, ((Number) item.get("epoch")).longValue());
        assertEquals("TAKEN_OVER", item.get("reason"));
        assertEquals("a".repeat(40), item.get("commit"));
        assertEquals(signer.nodeId(), item.get("trashedBy"));
        assertEquals(List.of(restored.toString()), item.get("restoredInto"));
        assertEquals(false, item.get("emptied"));

        trash.empty(laneId, 1);
        @SuppressWarnings("unchecked") List<Map<String, Object>> after = (List<Map<String, Object>>) model(location, signer, projectId, root).snapshot().get("trash");
        assertEquals(true, after.getFirst().get("emptied"));
    }

    /** ADR-0098 step 7, designer item 8: a dispute stays on record with its verdicts and says whether it is open or ended. */
    @Test
    void listsReviewDisputesWithTheirVerdictsAndStateOpenOrEnded() throws Exception {
        Path root = temp.resolve("disputes");
        Path synesis = root.resolve(".synesis");
        Path profile = synesis.resolve("local/profile");
        Files.createDirectories(profile);
        var projectId = UUID.randomUUID();
        var location = new ProjectLocation(root, synesis, root.resolve("project.json"), profile, projectId, Instant.now());
        var writer = new PredictionEventStore(location.coordinationDirectory(), projectId);
        var signer = NodeIdentity.generate();
        var groupId = UUID.randomUUID();
        List<String> names = List.of("snap_open", "snap_ended");
        UUID[] lanes = {UUID.randomUUID(), UUID.randomUUID()};
        UUID[] tasks = {UUID.randomUUID(), UUID.randomUUID()};
        for (int i = 0; i < names.size(); i++) {
            var intent = new WorkIntent(lanes[i], projectId, "agt-author", "codex", tasks[i], "implement", "acceptance", "HEAD",
                    List.of(ResourceSelector.pathExact("src/" + names.get(i) + ".txt")), 1, groupId, WorkIntent.defaultAuthorityLineage(lanes[i]), WorkIntent.Status.ANNOUNCED);
            assertTrue(new WorkIntentService(writer, signer).announce(intent).acquired());
            var provenance = new SnapshotProvenance(groupId, lanes[i], intent.authorityLineageId(), "agt-author", "session-author", 1,
                    List.of(), List.of(), List.of("PATH:src/" + names.get(i) + ".txt"), "refs/synesis/snapshots/" + names.get(i), "integrity", "artifacts");
            writer.append(UUID.randomUUID(), PredictionEventType.TASK_SNAPSHOT_CREATED, signer.nodeId(),
                    new TaskSnapshotPayload(tasks[i], names.get(i), "node", "supervisor", "worker", "session-author", "HEAD", "commit-" + names.get(i),
                            List.of("src/" + names.get(i) + ".txt"), List.of(), "work", provenance, true).encode(), signer);
        }
        // Two verdicts that differ meet on one log by arrival: agt-b writes on its own log, copied here.
        var elsewhere = new PredictionEventStore(temp.resolve("elsewhere"), projectId);
        var other = NodeIdentity.generate();
        LaneGrant[] grants = new LaneGrant[4];
        String[] reviewers = {"agt-b", "agt-a", "agt-b", "agt-a"};
        String[] snapshots = {"snap_open", "snap_open", "snap_ended", "snap_ended"};
        String[] results = {"REJECTED", "ACCEPTED", "REJECTED", "ACCEPTED"};
        for (int i = 0; i < grants.length; i++) {
            grants[i] = new LaneGrant(UUID.randomUUID(), groupId, lanes[i / 2], reviewers[i], 1, true);
            for (PredictionEventType type : List.of(PredictionEventType.LANE_GRANT_ISSUED, PredictionEventType.LANE_GRANT_CONSUMED)) {
                writer.append(grants[i].grantId(), type, signer.nodeId(), CollaborationCodec.encodeLaneGrant(grants[i]), signer);
            }
        }
        elsewhere.placeCopies(signer.nodeId(), writer.entriesAfter(0, 10_000, Integer.MAX_VALUE));
        var introducedLane = UUID.randomUUID();
        var introduced = new WorkIntent(introducedLane, projectId, "agt-b", "codex", UUID.randomUUID(), "review", "acceptance", "HEAD",
                List.of(ResourceSelector.pathExact("src/other.txt")), 1, UUID.randomUUID(), WorkIntent.defaultAuthorityLineage(introducedLane), WorkIntent.Status.ANNOUNCED);
        assertTrue(new WorkIntentService(elsewhere, other).announce(introduced).acquired());
        for (int i : new int[] {0, 2}) {
            elsewhere.append(UUID.randomUUID(), PredictionEventType.REVIEW_VALIDATION_RECORDED, other.nodeId(),
                    new ReviewValidationPayload(grants[i].grantId(), groupId, lanes[i / 2], reviewers[i], 1, tasks[i / 2], snapshots[i], results[i], "not good enough",
                            "agt-author").encode(), other);
        }
        for (int i : new int[] {1, 3}) {
            writer.append(UUID.randomUUID(), PredictionEventType.REVIEW_VALIDATION_RECORDED, signer.nodeId(),
                    new ReviewValidationPayload(grants[i].grantId(), groupId, lanes[i / 2], reviewers[i], 1, tasks[i / 2], snapshots[i], results[i], null,
                            "agt-author").encode(), signer);
        }
        writer.placeCopies(other.nodeId(), elsewhere.entriesAfter(0, 10_000, Integer.MAX_VALUE));
        // agt-b changes its verdict on snap_ended, so that dispute ends.
        elsewhere.placeCopies(signer.nodeId(), writer.entriesAfter(0, 10_000, Integer.MAX_VALUE));
        elsewhere.append(UUID.randomUUID(), PredictionEventType.REVIEW_VALIDATION_RECORDED, other.nodeId(),
                new ReviewValidationPayload(grants[2].grantId(), groupId, lanes[1], "agt-b", 1, tasks[1], "snap_ended", "ACCEPTED", null,
                        "agt-author").encode(), other);
        writer.placeCopies(other.nodeId(), elsewhere.entriesAfter(0, 10_000, Integer.MAX_VALUE));

        var current = new PredictionEventStore(location.coordinationDirectory(), projectId);
        var model = new ControlPlaneReadModel(location, new CoordinationService(current, signer), new ProviderApplicationService(),
                new DoctorService(), NetworkSnapshot::empty, null);
        Map<String, Object> snapshot = model.snapshot();

        @SuppressWarnings("unchecked") List<Map<String, Object>> disputes = (List<Map<String, Object>>) snapshot.get("disputes");
        assertEquals(2, disputes.size(), disputes.toString());
        Map<String, Object> open = dispute(snapshot, "snap_open");
        assertEquals("review_disputed", open.get("state"));
        assertEquals("agt-author", open.get("author"));
        assertEquals(tasks[0].toString(), open.get("taskId"));
        assertEquals(Map.of("agt-a", "ACCEPTED", "agt-b", "REJECTED"), open.get("verdicts"));
        assertEquals(List.of("agt-a", "agt-b"), List.copyOf(object(open.get("verdicts")).keySet()), "verdicts are sorted by reviewer");
        Map<String, Object> ended = dispute(snapshot, "snap_ended");
        assertEquals("review_accepted", ended.get("state"));
        assertEquals(Map.of("agt-a", "ACCEPTED", "agt-b", "ACCEPTED"), ended.get("verdicts"));
        assertEquals(groupId.toString(), open.get("workGroupId"), "the dispute names the WorkGroup its task is worked in");
        assertEquals(List.of("snapshotId", "taskId", "workGroupId", "author", "verdicts", "state"), List.copyOf(open.keySet()));
        assertEquals(disputes, model.snapshot().get("disputes"), "the record is stable between reads");
    }

    /** ADR-0103 stage 3: a task and its ownership name the WorkGroup of their lanes, and a task no lane works on names none. */
    @Test
    void tasksAndOwnershipsNameTheirWorkGroupWhenExactlyOneIsKnown() throws Exception {
        Path root = temp.resolve("task-groups");
        Path synesis = root.resolve(".synesis");
        Path profile = synesis.resolve("local/profile");
        Files.createDirectories(profile);
        var projectId = UUID.randomUUID();
        var location = new ProjectLocation(root, synesis, root.resolve("project.json"), profile, projectId, Instant.now());
        var signer = NodeIdentity.generate();
        var writer = new PredictionEventStore(location.coordinationDirectory(), projectId);
        var groupId = UUID.randomUUID();
        new WorkGroupService(writer, signer).create(new WorkGroup(groupId, projectId, "goal", "acceptance", 1, WorkGroup.Status.ACTIVE));
        var workedTask = UUID.randomUUID();
        var idleTask = UUID.randomUUID();
        var laneId = UUID.randomUUID();
        new WorkIntentService(writer, signer).announce(new WorkIntent(laneId, projectId, "agt-lane", "codex", workedTask, "implement", "acceptance", "HEAD",
                List.of(ResourceSelector.pathExact("src/T.java")), 1, groupId, WorkIntent.defaultAuthorityLineage(laneId), WorkIntent.Status.ANNOUNCED));
        for (UUID task : List.of(workedTask, idleTask)) {
            writer.append(task, PredictionEventType.TASK_CREATED, signer.nodeId(),
                    CoordinationCommand.create(UUID.randomUUID(), projectId, task, PredictionEventType.TASK_CREATED, signer.nodeId(),
                            new CoordinationTask(task, projectId, "title " + task, "cap-" + task, signer.nodeId(), "sup", "worker").encoded(), signer).encoded(), signer);
        }
        writer.append(workedTask, PredictionEventType.TASK_CLAIMED, signer.nodeId(),
                CoordinationCommand.create(UUID.randomUUID(), projectId, workedTask, PredictionEventType.TASK_CLAIMED, signer.nodeId(),
                        new TaskClaim(workedTask, signer.nodeId(), "sup", "worker").encoded(), signer).encoded(), signer);
        writer.append(workedTask, PredictionEventType.OWNERSHIP_CLAIMED, signer.nodeId(),
                CoordinationCommand.create(UUID.randomUUID(), projectId, workedTask, PredictionEventType.OWNERSHIP_CLAIMED, signer.nodeId(),
                        new OwnershipClaim(workedTask, "cap-" + workedTask, signer.nodeId(), "sup", List.of("src/**"), 1).encoded(), signer).encoded(), signer);

        Map<String, Object> snapshot = model(location, signer, projectId, root).snapshot();

        @SuppressWarnings("unchecked") List<Map<String, Object>> tasks = (List<Map<String, Object>>) snapshot.get("tasks");
        assertEquals(2, tasks.size());
        for (Map<String, Object> task : tasks) {
            assertEquals(workedTask.toString().equals(task.get("id")) ? groupId.toString() : null, task.get("workGroupId"), task.toString());
        }
        @SuppressWarnings("unchecked") List<Map<String, Object>> ownerships = (List<Map<String, Object>>) snapshot.get("ownerships");
        assertEquals(1, ownerships.size());
        assertEquals(groupId.toString(), ownerships.getFirst().get("workGroupId"));
        assertEquals(List.of("capability", "taskId", "workGroupId", "owner", "protectedScopes", "intentVersion"), List.copyOf(ownerships.getFirst().keySet()));
    }

    /** ADR-0103 stage 3: members come from the one rule {@code synesis status} follows; connections are what the runtime recorded. */
    @Test
    void membershipNamesTheOwnerEachComputerAndItsConnection() throws Exception {
        Path root = temp.resolve("members");
        Path synesis = root.resolve(".synesis");
        Path profile = synesis.resolve("local/profile");
        Files.createDirectories(profile);
        var projectId = UUID.randomUUID();
        var location = new ProjectLocation(root, synesis, root.resolve("project.json"), profile, projectId, Instant.now());
        NodeIdentity self = location.loadOrCreateIdentity();
        ControlPlaneReadModel alone = model(location, self, projectId, root);
        @SuppressWarnings("unchecked") Map<String, Object> single = (Map<String, Object>) alone.snapshot().get("membership");
        assertEquals(false, single.get("shared"));
        assertEquals(List.of(), single.get("members"));

        String connected = NodeIdentity.generate().nodeId();
        String away = NodeIdentity.generate().nodeId();
        PredictionEventStore store = location.openCoordinationStore();
        ProjectSharing.admit(root, location.coordinationDirectory(), new MembershipService(store, self), connected, null);
        ProjectSharing.admit(root, location.coordinationDirectory(), new MembershipService(location.openCoordinationStore(), self), away, null);
        Files.writeString(location.coordinationDirectory().resolve(LeaderReplication.MEMBERS_FILE), connected + " CONNECTED 2026-10-20T10:00:00Z\n");

        @SuppressWarnings("unchecked") Map<String, Object> shared = (Map<String, Object>) model(location, self, projectId, root).snapshot().get("membership");

        assertEquals(true, shared.get("shared"));
        assertEquals(self.nodeId(), shared.get("owner"));
        assertEquals(self.nodeId(), shared.get("self"));
        assertEquals(true, shared.get("selfIsOwner"));
        @SuppressWarnings("unchecked") List<Map<String, Object>> members = (List<Map<String, Object>>) shared.get("members");
        assertEquals(3, members.size());
        Map<String, Map<String, Object>> byNode = new java.util.HashMap<>();
        members.forEach(member -> byNode.put((String) member.get("nodeId"), member));
        assertEquals("SELF", byNode.get(self.nodeId()).get("state"));
        assertEquals(true, byNode.get(self.nodeId()).get("owner"));
        assertEquals("CONNECTED", byNode.get(connected).get("state"));
        assertEquals("2026-10-20T10:00:00Z", byNode.get(connected).get("since"));
        assertEquals("DISCONNECTED", byNode.get(away).get("state"));
        assertEquals(false, byNode.get(away).get("owner"));
        assertEquals(List.of("nodeId", "self", "owner", "state", "since", "lastReceived"), List.copyOf(byNode.get(away).keySet()));
    }

    /** ADR-0103 stage 3: the page groups the doctor's findings, so each carries its group, how sure it is and what to run. */
    @Test
    void diagnosticFindingsNameTheirGroupMarkAndFix() throws Exception {
        Path root = temp.resolve("findings");
        Path synesis = root.resolve(".synesis");
        Path profile = synesis.resolve("local/profile");
        Files.createDirectories(profile);
        var projectId = UUID.randomUUID();
        var location = new ProjectLocation(root, synesis, root.resolve("project.json"), profile, projectId, Instant.now());
        Map<String, Object> diagnostics = model(location, NodeIdentity.generate(), projectId, root).diagnostics();

        @SuppressWarnings("unchecked") List<Map<String, Object>> findings = (List<Map<String, Object>>) diagnostics.get("findings");
        assertFalse(findings.isEmpty());
        for (Map<String, Object> finding : findings) {
            assertTrue(List.of("project", "environment", "network", "work_groups").contains(finding.get("group")), finding.toString());
            assertTrue(List.of("confirmed", "suspected", "advice").contains(finding.get("mark")), finding.toString());
            assertFalse(((String) finding.get("fix")).isBlank(), finding.toString());
        }
    }

    /**
     * Proves that a project with no review disputes has an empty dispute list.
     */
    @Test
    void aProjectWithoutReviewDisputesHasAnEmptyDisputeList() throws Exception {
        Path root = temp.resolve("none");
        Path synesis = root.resolve(".synesis");
        Path profile = synesis.resolve("local/profile");
        Files.createDirectories(profile);
        var projectId = UUID.randomUUID();
        var location = new ProjectLocation(root, synesis, root.resolve("project.json"), profile, projectId, Instant.now());
        var coordination = new CoordinationService(new PredictionEventStore(location.coordinationDirectory(), projectId), NodeIdentity.generate());
        var model = new ControlPlaneReadModel(location, coordination, new ProviderApplicationService(), new DoctorService(), NetworkSnapshot::empty, null);

        assertEquals(List.of(), model.snapshot().get("disputes"));
    }

    /**
     * Proves that registering a folder that is neither a Git repository nor a Synesis project prepares both and adds
     * it to the registry.
     */
    @Test
    void registersAnUninitializedFolderAfterPreparingGitAndSynesisState() throws Exception {
        Path currentRoot = temp.resolve("current");
        Files.createDirectories(currentRoot);
        org.synesis.workspace.test.TestGit.output(currentRoot, "init");
        ProjectInitResult current = new ProjectApplicationService().init(currentRoot, false);
        Path selected = temp.resolve("selected");
        Files.createDirectories(selected);
        var registry = new KnownProjectRegistry(temp.resolve("registry.json"));
        var coordination = new CoordinationService(new PredictionEventStore(current.location().root().resolve(".synesis/coordination"), current.location().projectId()), current.identity());
        var model = new ControlPlaneReadModel(current.location(), coordination, new ProviderApplicationService(), new DoctorService(), NetworkSnapshot::empty, registry);

        new ControlPlaneProjectEndpoints(model, registry, ControlPlaneHttpHandler.SelectionGateway.UNAVAILABLE).registerKnownProject(selected);

        assertTrue(Files.isDirectory(selected.resolve(".git")));
        assertTrue(Files.exists(selected.resolve(".synesis/project.json")));
        assertEquals(1, registry.projects().size());
        assertEquals(1, model.knownProjects().size());
    }

    // endregion

    // region Helpers

    /**
     * Asserts that the network, claims and capabilities serialise identically on repeated reads and that the snapshot,
     * network and overlay keys come in their fixed order.
     */
    private static void assertSerializedKeyOrder(ControlPlaneReadModel model, UUID groupId) {
        String first = ProviderJson.write(model.snapshot());
        // The diagnostics section carries a fresh report id and timestamp, so only the other sections repeat byte for byte.
        assertEquals(ProviderJson.write(model.network()), ProviderJson.write(model.network()));
        assertEquals(ProviderJson.write(model.claims()), ProviderJson.write(model.claims()));
        assertEquals(ProviderJson.write(model.capabilities()), ProviderJson.write(model.capabilities()));

        Map<String, Object> parsed = object(ProviderJson.parse(first));
        assertEquals(List.of("apiVersion", "runtime", "project", "knownProjects", "providers", "agents", "workgroups", "claims", "capabilities", "conversations", "operatorRequests", "tasks", "disputes", "trash", "ownerships", "membership", "network", "diagnostics"), List.copyOf(parsed.keySet()));
        Map<String, Object> network = object(parsed.get("network"));
        assertEquals(List.of("status", "peers", "routes", "overlay", "relay"), List.copyOf(network.keySet()));
        assertEquals(List.of("nodeId", "sessionId", "liveness", "usable", "establishedAt", "authenticated", "health"), List.copyOf(object(((List<?>) network.get("peers")).getFirst()).keySet()));
        assertEquals(List.of("kind", "destinationNodeId", "path", "nextHop", "relayNodeId"), List.copyOf(object(((List<?>) network.get("routes")).getFirst()).keySet()));
        Map<String, Object> overlay = object(network.get("overlay"));
        assertEquals(List.of("status", "authorityNodeId", "revision", "memberCount", "expiresAt", "members", "directEdges", "desiredEdges"), List.copyOf(overlay.keySet()));
        assertEquals(List.of("nodeId", "status"), List.copyOf(object(((List<?>) overlay.get("members")).getFirst()).keySet()));
        assertEquals(List.of("from", "to", "status"), List.copyOf(object(((List<?>) overlay.get("directEdges")).getFirst()).keySet()));
        assertEquals(List.of("status", "localAddress", "activeConnections", "configured", "connected", "relayIdentity", "authorized", "activeRouteUsage"), List.copyOf(object(network.get("relay")).keySet()));
        Map<String, Object> claim = object(((List<?>) parsed.get("claims")).getFirst());
        assertEquals(List.of("kind", "value"), List.copyOf(object(((List<?>) claim.get("selectors")).getFirst()).keySet()));
        assertEquals(groupId.toString(), object(((List<?>) parsed.get("workgroups")).getFirst()).get("id"));
    }

    /**
     * Casts a parsed JSON value to an object map.
     */
    private static Map<String, Object> object(Object parsed) {
        @SuppressWarnings("unchecked") Map<String, Object> result = (Map<String, Object>) parsed;
        return result;
    }

    /**
     * Returns the dispute entry of {@code snapshotId} from {@code snapshot}.
     */
    private static Map<String, Object> dispute(Map<String, Object> snapshot, String snapshotId) {
        @SuppressWarnings("unchecked") List<Map<String, Object>> disputes = (List<Map<String, Object>>) snapshot.get("disputes");
        return disputes.stream().filter(entry -> snapshotId.equals(entry.get("snapshotId"))).findFirst().orElseThrow();
    }

    /**
     * Builds a read model over {@code location} that signs as {@code signer} and reports an empty network.
     */
    private ControlPlaneReadModel model(ProjectLocation location, NodeIdentity signer, UUID projectId, Path root) throws Exception {
        var coordination = new CoordinationService(new PredictionEventStore(location.coordinationDirectory(), projectId), signer);
        return new ControlPlaneReadModel(location, coordination, new ProviderApplicationService(), new DoctorService(), NetworkSnapshot::empty, null);
    }

    // endregion
}
