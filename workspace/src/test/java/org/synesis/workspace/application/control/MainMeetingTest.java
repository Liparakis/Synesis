package org.synesis.workspace.application.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.coordination.application.WorkIntentService;
import org.synesis.coordination.domain.collaboration.CollaborationCodec;
import org.synesis.coordination.domain.collaboration.LaneGrant;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.ReviewValidationPayload;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.domain.integration.IntegrationAttemptPayload;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.domain.task.SnapshotProvenance;
import org.synesis.coordination.domain.task.TaskSnapshotPayload;
import org.synesis.coordination.exception.MissingReferenceException;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.link.identity.NodeIdentity;

import org.synesis.workspace.test.TestGit;

/**
 * How a computer's copy of {@code main} meets another computer's head (ADR-0098 step 5, "Getting onto
 * {@code main}"): the relation of two heads, and the audit that follows the other head back advance by advance
 * through the logs before it may be taken.
 */
class MainMeetingTest {

    // region Fields

    /**
     * The temporary directory that holds the repository and the other computers' logs.
     */
    @TempDir
    Path temp;

    /**
     * The Git repository with the base commit.
     */
    private Path repo;

    /**
     * The project identifier.
     */
    private UUID project;

    /**
     * The node identity of this computer.
     */
    private NodeIdentity identity;

    /**
     * This computer's event log.
     */
    private PredictionEventStore store;

    /**
     * The base commit.
     */
    private String base;

    // endregion

    // region Setup

    /**
     * Creates the repository with a base commit and this computer's log.
     */
    @BeforeEach
    void setUp() throws Exception {
        repo = temp.resolve("repo");
        Files.createDirectories(repo);
        TestGit.run(repo, "init");
        TestGit.run(repo, "config", "user.email", "test@example.invalid");
        TestGit.run(repo, "config", "user.name", "Test");
        Files.writeString(repo.resolve("README.md"), "base\n");
        TestGit.run(repo, "add", "README.md");
        TestGit.run(repo, "commit", "-m", "base");
        base = TestGit.output(repo, "rev-parse", "HEAD");
        project = UUID.randomUUID();
        identity = NodeIdentity.generate();
        store = new PredictionEventStore(temp.resolve("coordination"), project);
    }

    // endregion

    // region Tests

    /**
     * A head is held, behind or diverged depending on which commits each copy holds.
     */
    @Test
    void aHeadIsHeldBehindOrDivergedByWhatEachCopyHolds() throws Exception {
        String first = commitOn(base, "first");
        String second = commitOn(first, "second");
        String other = commitOn(base, "other");
        TestGit.run(repo, "update-ref", "refs/test/second", second);
        TestGit.run(repo, "update-ref", "refs/test/other", other);

        assertEquals(MainMeeting.Relation.HELD, MainMeeting.relate(repo, second, second), "the same head");
        assertEquals(MainMeeting.Relation.HELD, MainMeeting.relate(repo, second, first), "the other head is an ancestor of this one");
        assertEquals(MainMeeting.Relation.BEHIND, MainMeeting.relate(repo, first, second), "this copy may fast-forward");
        assertEquals(MainMeeting.Relation.DIVERGED, MainMeeting.relate(repo, second, other), "each holds work the other lacks");
        assertEquals(MainMeeting.Relation.DIVERGED, MainMeeting.relate(repo, other, second));
    }

    /**
     * The advances and the last heads are what the log's entries name.
     */
    @Test
    void theAdvancesAndLastHeadsAreWhatTheEntriesName() throws Exception {
        snapshot("snap_1", "agt-a", "src/a.txt");
        snapshot("snap_2", "agt-b", "src/b.txt");
        String first = commitOn(base, "first");
        String second = commitOn(first, "second");
        advance(base, first, "snap_1");
        advance(first, second, "snap_2");

        Map<String, MainMeeting.Advance> byHead = MainMeeting.advances(store.events());
        assertEquals(new MainMeeting.Advance(identity.nodeId(), base, first, List.of("snap_1")), byHead.get(first));
        assertEquals(new MainMeeting.Advance(identity.nodeId(), first, second, List.of("snap_2")), byHead.get(second));
        assertEquals(Map.of(identity.nodeId(), second), MainMeeting.lastHeads(store.events()), "the writer's last advanced head");
    }

    /**
     * A chain of advances whose snapshots were reviewed by non-authors passes the audit, and only the advances this
     * copy lacks are followed.
     */
    @Test
    void aChainOfAdvancesWithReviewsByNonAuthorsPassesTheAudit() throws Exception {
        Snapshot a = snapshot("snap_a", "agt-a", "src/a.txt");
        Snapshot b = snapshot("snap_b", "agt-b", "src/b.txt");
        review(a, "agt-reviewer", "ACCEPTED");
        review(b, "agt-reviewer", "ACCEPTED");
        String first = commitOn(base, "first");
        String second = commitOn(first, "second");
        advance(base, first, "snap_a");
        advance(first, second, "snap_b");

        assertEquals(List.of(), MainMeeting.audit(repo, store, base, second));
        assertEquals(List.of(), MainMeeting.audit(repo, store, first, second), "only the advances this copy lacks are followed");
        assertEquals(List.of(), MainMeeting.audit(repo, store, second, second), "nothing to take");
    }

    /**
     * A commit that no advance names stops the audit.
     */
    @Test
    void aCommitNoAdvanceNamesStopsTheAudit() throws Exception {
        Snapshot a = snapshot("snap_a", "agt-a", "src/a.txt");
        review(a, "agt-reviewer", "ACCEPTED");
        String first = commitOn(base, "first");
        String second = commitOn(first, "second, written by hand");
        advance(base, first, "snap_a");

        assertEquals(List.of("UNNAMED_COMMIT:" + second), MainMeeting.audit(repo, store, base, second));
    }

    /**
     * An advance that names a snapshot this computer has not seen is not written, so its commit stays unnamed.
     */
    @Test
    void anAdvanceNamingASnapshotThisComputerHasNotSeenIsNotWritten() throws Exception {
        String first = commitOn(base, "first");

        // An integration entry acts for the producers of the snapshots it names, so one naming a snapshot no one has
        // seen waits for it (ParticipantAttribution): never written here, and held back on arrival elsewhere.
        assertThrows(MissingReferenceException.class, () -> advance(base, first, "snap_unknown"));
        assertEquals(List.of("UNNAMED_COMMIT:" + first), MainMeeting.audit(repo, store, base, first));
    }

    /**
     * A snapshot that nobody reviewed is reported as missing its review.
     */
    @Test
    void aSnapshotThatNoOneReviewedIsMissingItsReview() throws Exception {
        Snapshot a = snapshot("snap_a", "agt-a", "src/a.txt");
        String first = commitOn(base, "first");
        advance(base, first, a.id());

        assertEquals(List.of("REVIEW_MISSING:snap_a"), MainMeeting.audit(repo, store, base, first));
    }

    /**
     * A snapshot that was only rejected is reported as missing its review.
     */
    @Test
    void aSnapshotOnlyRejectedIsMissingItsReview() throws Exception {
        Snapshot a = snapshot("snap_a", "agt-a", "src/a.txt");
        review(a, "agt-reviewer", "REJECTED");
        String first = commitOn(base, "first");
        advance(base, first, a.id());

        assertEquals(List.of("REVIEW_MISSING:snap_a"), MainMeeting.audit(repo, store, base, first));
    }

    /**
     * An advance by a computer that did not introduce the lane is refused when appended, so it never reaches the
     * computer that holds the lane.
     */
    @Test
    void anAdvanceCopiedFromAComputerThatDidNotIntroduceTheLaneIsNotTaken() throws Exception {
        Snapshot a = snapshot("snap_a", "agt-a", "src/a.txt");
        review(a, "agt-reviewer", "ACCEPTED");
        // Another computer holds this computer's log and tries to advance onto a lane it never introduced: its own
        // append is refused (ParticipantAttribution), so no such advance reaches the computer that holds the lane.
        var stranger = NodeIdentity.generate();
        var strangerStore = new PredictionEventStore(temp.resolve("stranger"), project);
        strangerStore.placeCopies(identity.nodeId(), store.entriesAfter(0, 10_000, Integer.MAX_VALUE));
        String first = commitOn(base, "first");
        IOException refused = assertThrows(IOException.class, () -> advance(strangerStore, stranger, project, base, first, a.id()));
        assertEquals("PARTICIPANT_NOT_OWNED_BY_SIGNER", refused.getMessage());

        assertEquals(List.of("UNNAMED_COMMIT:" + first), MainMeeting.audit(repo, store, base, first));
    }

    /**
     * An advance that names no head it moved from is an invalid chain.
     */
    @Test
    void anAdvanceWithoutAHeadItMovedFromIsAnInvalidChain() throws Exception {
        Snapshot a = snapshot("snap_a", "agt-a", "src/a.txt");
        review(a, "agt-reviewer", "ACCEPTED");
        String first = commitOn(base, "first");
        advance("", first, a.id());

        assertEquals(List.of("ADVANCE_CHAIN_INVALID:" + first), MainMeeting.audit(repo, store, base, first));
    }

    /**
     * An advance chain that loops back on itself is an invalid chain.
     */
    @Test
    void anAdvanceChainThatLoopsBackOnItselfIsAnInvalidChain() throws Exception {
        Snapshot a = snapshot("snap_a", "agt-a", "src/a.txt");
        review(a, "agt-reviewer", "ACCEPTED");
        String first = commitOn(base, "first");
        String second = commitOn(first, "second");
        // Each names the other as the head it moved from: no real history does.
        advance(second, first, a.id());
        advance(first, second, a.id());

        List<String> problems = MainMeeting.audit(repo, store, base, second);

        assertTrue(problems.stream().anyMatch(problem -> problem.startsWith("ADVANCE_CHAIN_INVALID:")), problems.toString());
    }

    /**
     * A merge that brings in a commit no advance names fails the audit.
     */
    @Test
    void aMergeBringingInACommitNoAdvanceNamesFailsTheAudit() throws Exception {
        Snapshot a = snapshot("snap_a", "agt-a", "src/a.txt");
        review(a, "agt-reviewer", "ACCEPTED");
        String otherHead = commitOn(base, "other computer's head");
        String persons = commitOn(base, "a person's commit");
        String merge = mergeOf(otherHead, persons, "re-merge shaped");
        advance(base, otherHead, "snap_a");
        advance(otherHead, merge, "snap_a");

        assertEquals(List.of("UNNAMED_COMMIT:" + persons), MainMeeting.audit(repo, store, base, merge));
    }

    /**
     * A merge that brings in a named and reviewed advance passes the audit.
     */
    @Test
    void aMergeBringingInANamedReviewedAdvancePassesTheAudit() throws Exception {
        Snapshot a = snapshot("snap_a", "agt-a", "src/a.txt");
        Snapshot b = snapshot("snap_b", "agt-b", "src/b.txt");
        review(a, "agt-reviewer", "ACCEPTED");
        review(b, "agt-reviewer", "ACCEPTED");
        String otherHead = commitOn(base, "other computer's head");
        String lane = commitOn(base, "a lane's advance");
        String merge = mergeOf(otherHead, lane, "re-merge shaped");
        advance(base, otherHead, "snap_a");
        advance(base, lane, "snap_b");
        advance(otherHead, merge, "snap_a");

        assertEquals(List.of(), MainMeeting.audit(repo, store, base, merge));
    }

    /**
     * Two reviewers who differ can only meet on one log by arrival: a computer refuses a second verdict on a snapshot
     * it has accepted, so the second reviewer's computer writes its own verdict and the entry reaches this one by copy.
     */
    @Test
    void aDisputedSnapshotIsMissingItsReview() throws Exception {
        Snapshot a = snapshot("snap_a", "agt-a", "src/a.txt");
        var grant = new LaneGrant(UUID.randomUUID(), a.group(), a.lane(), "agt-reviewer-2", 1, true);
        for (PredictionEventType type : List.of(PredictionEventType.LANE_GRANT_ISSUED, PredictionEventType.LANE_GRANT_CONSUMED)) {
            store.append(grant.grantId(), type, identity.nodeId(), CollaborationCodec.encodeLaneGrant(grant), identity);
        }
        var second = NodeIdentity.generate();
        var theirs = new PredictionEventStore(temp.resolve("second-reviewer"), project);
        theirs.placeCopies(identity.nodeId(), store.entriesAfter(0, 10_000, Integer.MAX_VALUE));
        var reviewerLane = UUID.randomUUID();
        var introduced = new WorkIntent(reviewerLane, project, "agt-reviewer-2", "codex", UUID.randomUUID(), "review", "acceptance", base,
                List.of(ResourceSelector.pathExact("src/other.txt")), 1, UUID.randomUUID(), WorkIntent.defaultAuthorityLineage(reviewerLane),
                WorkIntent.Status.ANNOUNCED);
        assertTrue(new WorkIntentService(theirs, second).announce(introduced).acquired());
        theirs.append(UUID.randomUUID(), PredictionEventType.REVIEW_VALIDATION_RECORDED, second.nodeId(),
                new ReviewValidationPayload(grant.grantId(), a.group(), a.lane(), "agt-reviewer-2", 1, a.task(), a.id(), "REJECTED",
                        "not good enough", a.participant()).encode(), second);
        review(a, "agt-reviewer-1", "ACCEPTED");
        store.placeCopies(second.nodeId(), theirs.entriesAfter(0, 10_000, Integer.MAX_VALUE));
        assertEquals(2, store.taskCompletionProjection().verdicts(store.taskCompletionProjection().findSnapshotById("snap_a").orElseThrow()
                .snapshotIdentity()).size());
        String first = commitOn(base, "first");
        advance(base, first, a.id());

        assertEquals(List.of("REVIEW_MISSING:snap_a"), MainMeeting.audit(repo, store, base, first));
    }

    /**
     * ADR-0098 step 7 review (owner decision 2026-11-14): an away reviewer's rejection, written before its review was released
     * to another reviewer, arrives after the new reviewer's acceptance. A verdict on a revoked grant does not count, so the copy
     * is taken; had it arrived first the audit would read the same.
     */
    @Test
    void aLateRejectionOnAReviewThatWasReleasedToAnotherReviewerDoesNotRefuseTheCopy() throws Exception {
        Snapshot a = snapshot("snap_a", "agt-a", "src/a.txt");
        var away = new LaneGrant(UUID.randomUUID(), a.group(), a.lane(), "agt-reviewer-away", 1, true);
        for (PredictionEventType type : List.of(PredictionEventType.LANE_GRANT_ISSUED, PredictionEventType.LANE_GRANT_CONSUMED)) {
            store.append(away.grantId(), type, identity.nodeId(), CollaborationCodec.encodeLaneGrant(away), identity);
        }
        var awayComputer = NodeIdentity.generate();
        var theirs = new PredictionEventStore(temp.resolve("away-reviewer"), project);
        theirs.placeCopies(identity.nodeId(), store.entriesAfter(0, 10_000, Integer.MAX_VALUE));
        var reviewerLane = UUID.randomUUID();
        var introduced = new WorkIntent(reviewerLane, project, "agt-reviewer-away", "codex", UUID.randomUUID(), "review", "acceptance", base,
                List.of(ResourceSelector.pathExact("src/other.txt")), 1, UUID.randomUUID(), WorkIntent.defaultAuthorityLineage(reviewerLane),
                WorkIntent.Status.ANNOUNCED);
        assertTrue(new WorkIntentService(theirs, awayComputer).announce(introduced).acquired());
        theirs.append(UUID.randomUUID(), PredictionEventType.REVIEW_VALIDATION_RECORDED, awayComputer.nodeId(),
                new ReviewValidationPayload(away.grantId(), a.group(), a.lane(), "agt-reviewer-away", 1, a.task(), a.id(), "REJECTED",
                        "not good enough", a.participant()).encode(), awayComputer);
        // This computer releases the away reviewer's review and a new reviewer accepts.
        store.append(UUID.randomUUID(), PredictionEventType.LANE_REVOKED, identity.nodeId(), CollaborationCodec.encodeLaneGrant(away), identity);
        review(a, "agt-reviewer-new", "ACCEPTED");
        store.placeCopies(awayComputer.nodeId(), theirs.entriesAfter(0, 10_000, Integer.MAX_VALUE));
        assertEquals(2, store.taskCompletionProjection().verdicts(store.taskCompletionProjection().findSnapshotById("snap_a").orElseThrow()
                .snapshotIdentity()).size(), "the late rejection is kept on the log");
        String first = commitOn(base, "first");
        advance(base, first, a.id());

        assertEquals(List.of(), MainMeeting.audit(repo, store, base, first));
    }

    // endregion

    // region Helpers

    /**
     * Creates a commit on the parent that has the base's tree.
     */
    private String commitOn(String parent, String message) throws IOException {
        return TestGit.output(repo, "commit-tree", base + "^{tree}", "-p", parent, "-m", message);
    }

    /**
     * Announces a lane of the participant and publishes its snapshot.
     */
    private Snapshot snapshot(String id, String participant, String path) throws Exception {
        var lane = UUID.randomUUID();
        var task = UUID.randomUUID();
        var group = UUID.randomUUID();
        var intent = new WorkIntent(lane, project, participant, "codex", task, "implement", "acceptance", base,
                List.of(ResourceSelector.pathExact(path)), 1, group, WorkIntent.defaultAuthorityLineage(lane), WorkIntent.Status.ANNOUNCED);
        assertTrue(new WorkIntentService(store, identity).announce(intent).acquired());
        var provenance = new SnapshotProvenance(group, lane, intent.authorityLineageId(), participant, "session-" + participant, 1,
                List.of(), List.of(), List.of("PATH:" + path), "refs/synesis/snapshots/" + id, "integrity", "artifacts");
        store.append(UUID.randomUUID(), PredictionEventType.TASK_SNAPSHOT_CREATED, identity.nodeId(),
                new TaskSnapshotPayload(task, id, "node", "supervisor", "worker", "session-" + participant, base, "commit-" + id,
                        List.of(path), List.of(), "work", provenance, true).encode(), identity);
        return new Snapshot(id, participant, task, lane, group, intent.authorityLineageId());
    }

    /**
     * Issues and consumes a review grant to the reviewer and records the reviewer's verdict on the snapshot.
     */
    private void review(Snapshot snapshot, String reviewer, String result) throws Exception {
        var grant = new LaneGrant(UUID.randomUUID(), snapshot.group(), snapshot.lane(), reviewer, 1, true);
        for (PredictionEventType type : List.of(PredictionEventType.LANE_GRANT_ISSUED, PredictionEventType.LANE_GRANT_CONSUMED)) {
            store.append(grant.grantId(), type, identity.nodeId(), CollaborationCodec.encodeLaneGrant(grant), identity);
        }
        store.append(UUID.randomUUID(), PredictionEventType.REVIEW_VALIDATION_RECORDED, identity.nodeId(),
                new ReviewValidationPayload(grant.grantId(), snapshot.group(), snapshot.lane(), reviewer, 1, snapshot.task(), snapshot.id(),
                        result, "REJECTED".equals(result) ? "not good enough" : null, snapshot.participant()).encode(), identity);
    }

    /**
     * Appends, as the writer, an advance of main from one head to another naming the snapshots.
     */
    private static void advance(PredictionEventStore into, NodeIdentity writer, UUID project, String from, String to, String... snapshotIds)
            throws Exception {
        into.append(UUID.randomUUID(), PredictionEventType.CONTROL_BRANCH_ADVANCED, writer.nodeId(),
                new IntegrationAttemptPayload("att_" + to.substring(0, 8), project, List.of(snapshotIds), from, to, "advanced", "").encode(), writer);
    }

    /**
     * Appends an advance of main from one head to another to this computer's log.
     */
    private void advance(String from, String to, String... snapshotIds) throws Exception {
        advance(store, identity, project, from, to, snapshotIds);
    }

    /** A commit with {@code first} as first parent and {@code second} as the merged-in history. */
    private String mergeOf(String first, String second, String message) throws IOException {
        return TestGit.output(repo, "commit-tree", base + "^{tree}", "-p", first, "-p", second, "-m", message);
    }

    // endregion

    // region Types

    /** A lane of {@code participant} on this computer's log, with its snapshot awaiting review. */
    private record Snapshot(String id, String participant, UUID task, UUID lane, UUID group, UUID lineage) {}

    // endregion
}
