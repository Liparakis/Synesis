package org.synesis.workspace.application.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.coordination.application.WorkIntentService;
import org.synesis.coordination.domain.collaboration.CollaborationCodec;
import org.synesis.coordination.domain.collaboration.LaneGrant;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.domain.identity.LaneGrantId;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.coordination.replication.LeaderReplication.MemberConnection.State;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.workspace.application.collaboration.AwayLanes;
import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import org.synesis.workspace.lifecycle.lease.SessionLeasePolicy;
import org.synesis.workspace.lifecycle.lease.SessionLeaseService;
import org.synesis.workspace.lifecycle.lease.SessionLeaseStore;

/**
 * Which lanes of other computers this computer may take over, and which reviews of unreachable reviewers it releases,
 * judged by this computer alone (ADR-0098 designer item 2, step 7 items 9 to 11 and 17).
 */
final class AwayLanesTest {

    // region Fields

    /**
     * The user home property before the test, restored afterwards.
     */
    private String previousHome;

    /**
     * The temporary directory that holds this computer's and the away computer's projects.
     */
    @TempDir
    Path temp;

    /**
     * The fixture with this computer, the away computer and the away computer's lane.
     */
    private AwayComputerFixture fixture;

    // endregion

    // region Setup

    /**
     * Points the user home at a temporary folder and creates the fixture.
     */
    @BeforeEach
    void setUp(@TempDir Path home) throws Exception {
        previousHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        fixture = new AwayComputerFixture(temp.resolve("here"), temp.resolve("away"));
    }

    /**
     * Restores the user home property.
     */
    @AfterEach
    void restoreHome() {
        if (previousHome == null) {
            System.clearProperty("user.home");
        } else {
            System.setProperty("user.home", previousHome);
        }
    }

    // endregion

    // region Tests

    /**
     * A lane of an away computer is offered to a computer that has stalled.
     */
    @Test
    void aLaneOfAnAwayComputerIsOfferedToAStalledComputer() throws Exception {
        fixture.awayIs(State.DISCONNECTED);

        assertTrue(AwayLanes.stalled(fixture.project.store(), fixture.project.identity.nodeId()));
        assertEquals(List.of(fixture.awayLane), offered());
    }

    /**
     * s7-run5 (2026-10-20): a lane-less agent that has stopped is resumed by the run controller for what it is offered, and
     * a takeover was never counted. Whether a computer is away is not an event, so without this nothing resumed the agent
     * when the record of member sessions turned, and the run waited for the taker that could have taken the lane over.
     */
    @Test
    void theRunControllerOffersTheAwayLaneToAnAgentWithNoLaneOnceThisComputerIsStalledAndAwayIsRecorded() throws Exception {
        fixture.awayIs(State.CONNECTED);
        assertEquals(List.of(), wakeOffers(), "a connected computer's lane is not offered");

        fixture.awayIs(State.DISCONNECTED);

        assertEquals(List.of(fixture.awayLane.intentId().toString()), wakeOffers());
        assertEquals(List.of(), new org.synesis.workspace.application.agent.run.EventLogObserver(fixture.project.location).observe()
                .reviewsOffered(AwayComputerFixture.PROVIDER, List.of("never-connected")), "nothing is offered to a connection with no session");
    }

    /**
     * The run controller offers no away lane while this computer still has work of its own.
     */
    @Test
    void theRunControllerOffersNoAwayLaneWhileThisComputerIsNotStalled() throws Exception {
        fixture.awayIs(State.DISCONNECTED);
        notStalled();

        assertEquals(List.of(), wakeOffers());
    }

    /**
     * A lane of a computer that is connected is not offered.
     */
    @Test
    void aLaneOfAConnectedComputerIsNotOffered() throws Exception {
        fixture.awayIs(State.CONNECTED);

        assertEquals(List.of(), offered());
    }

    /**
     * Nobody is away when there is no record of member connections.
     */
    @Test
    void nobodyIsAwayWhenThereIsNoRecordOfMemberSessions() throws Exception {
        assertFalse(Files.exists(fixture.project.location.coordinationDirectory().resolve("replication.members")));

        assertEquals(List.of(), offered());
    }

    /**
     * Nothing is offered while this computer holds an open lane in an active group.
     */
    @Test
    void nothingIsOfferedWhileThisComputerHoldsAnOpenLaneInAnActiveGroup() throws Exception {
        fixture.awayIs(State.DISCONNECTED);
        new WorkIntentService(fixture.project.store(), fixture.project.identity).announce(new WorkIntent(UUID.randomUUID(),
                fixture.project.location.projectId(), "agt_here", "codex", UUID.randomUUID(), "mine", "acceptance", fixture.base,
                List.of(ResourceSelector.pathExact("src/mine.txt")), 1, fixture.project.group, WorkIntent.Status.ANNOUNCED));

        assertFalse(AwayLanes.stalled(fixture.project.store(), fixture.project.identity.nodeId()));
        assertEquals(List.of(), offered());
    }

    /**
     * A computer that is missing from an existing record of members counts as away.
     */
    @Test
    void aComputerMissingFromAnExistingRecordCountsAsAway() throws Exception {
        Files.writeString(fixture.project.location.coordinationDirectory().resolve("replication.members"), "someone-else CONNECTED 2026-10-18T10:00:00Z\n");

        assertEquals(List.of(fixture.awayLane), offered());
    }

    /**
     * Real run s5-run6: a reviewer here consumed its grant, its own lane was integrated, and it stopped without a
     * verdict. Its computer, which alone can judge its session, releases the review at once, stalled or not.
     */
    @Test
    void aReviewerOfThisComputerWhoseSessionIsGoneHasItsReviewReleasedAtOnce() throws Exception {
        fixture.snapshot("snap_rel", true);
        fixture.awayIs(State.CONNECTED);
        notStalled();
        LaneGrant pending = reviewerWithoutLane(fixture.project.store(), fixture.project.identity, "agt_gone_reviewer", "snap_rel");

        release("agt_gone_reviewer"::equals);

        assertTrue(fixture.project.store().workGroupProjection().grantRevoked(new LaneGrantId(pending.grantId())), "the gone reviewer's grant was revoked");
        assertEquals(1, revocations());
    }

    /**
     * A reviewer of this computer whose session is live keeps its review, because a stalled computer releases only
     * reviews of away computers and of its own gone sessions.
     */
    @Test
    void aReviewerOfThisComputerWhoseSessionIsLiveKeepsItsReview() throws Exception {
        fixture.snapshot("snap_rel", true);
        fixture.awayIs(State.DISCONNECTED);
        LaneGrant pending = reviewerWithoutLane(fixture.project.store(), fixture.project.identity, "agt_live_reviewer", "snap_rel");

        release();

        assertFalse(fixture.project.store().workGroupProjection().grantRevoked(new LaneGrantId(pending.grantId())));
        assertEquals(0, revocations(), "a stalled computer releases only reviews of away computers and of its own gone sessions");
    }

    /**
     * A session is gone once no lease names it as live, including a cleanly closed one.
     */
    @Test
    void aSessionIsGoneHereOnceNoLeaseNamesItAsLive() throws Exception {
        Path root = fixture.project.location.root();
        var leases = new SessionLeaseService();
        String projectId = fixture.project.location.projectId().toString();
        leases.createOrRenewLease(root, projectId, "codex", "conn-live", fixture.project.identity.nodeId(), "session-live", new SessionLeasePolicy());
        leases.createOrRenewLease(root, projectId, "codex", "conn-closed", fixture.project.identity.nodeId(), "session-closed", new SessionLeasePolicy());
        assertTrue(leases.markClosedCleanly(root, "conn-closed"));

        Predicate<String> gone = AwayLanes.goneHere(root);

        assertFalse(gone.test(WorkspaceCollaborationService.participantHandle("session-live")), "a live lease keeps its session");
        assertTrue(gone.test(WorkspaceCollaborationService.participantHandle("session-closed")), "a cleanly closed connection's session is gone");
        assertTrue(gone.test(WorkspaceCollaborationService.participantHandle("session-replaced")), "a session no lease names any more is gone");
    }

    /**
     * A stalled computer revokes an away reviewer's pending grant once, and a second pass revokes nothing more.
     */
    @Test
    void aStalledComputerRevokesAnAwayReviewersPendingGrantOnce() throws Exception {
        fixture.snapshot("snap_rel", true);
        fixture.awayIs(State.DISCONNECTED);
        LaneGrant pending = awayReviewerWithoutLane("agt_away_reviewer", "snap_rel");
        var id = new LaneGrantId(pending.grantId());
        assertFalse(fixture.project.store().workGroupProjection().grantRevoked(id));

        release();
        release();

        assertTrue(fixture.project.store().workGroupProjection().grantRevoked(id), "the away reviewer's grant was revoked");
        assertEquals(1, revocations(), "a second pass revokes nothing more");
    }

    /**
     * Nothing is released while the away computer is connected.
     */
    @Test
    void nothingIsReleasedWhileTheAwayComputerIsConnected() throws Exception {
        fixture.snapshot("snap_rel", true);
        fixture.awayIs(State.CONNECTED);
        LaneGrant pending = awayReviewerWithoutLane("agt_away_reviewer", "snap_rel");

        release();

        assertFalse(fixture.project.store().workGroupProjection().grantRevoked(new LaneGrantId(pending.grantId())));
        assertEquals(0, revocations());
    }

    /**
     * A lease that cannot be read may be the live one: with it, a reviewer here that no readable lease names would look
     * gone. Nobody is judged gone, and nothing is released, until every lease reads.
     */
    @Test
    void anUnreadableLeaseMeansNobodyHereIsGoneAndNothingIsReleased() throws Exception {
        fixture.snapshot("snap_rel", true);
        fixture.awayIs(State.CONNECTED);
        notStalled();
        LaneGrant pending = reviewerWithoutLane(fixture.project.store(), fixture.project.identity, "agt_unnamed_reviewer", "snap_rel");
        Path root = fixture.project.location.root();
        var leases = new SessionLeaseService();
        leases.createOrRenewLease(root, fixture.project.location.projectId().toString(), "codex", "conn-closed", fixture.project.identity.nodeId(), "session-closed",
                new SessionLeasePolicy());
        assertTrue(leases.markClosedCleanly(root, "conn-closed"));
        Files.writeString(SessionLeaseStore.resolveLeasesDirectory(root).resolve("corrupt.json"), "{not a lease");

        Predicate<String> gone = AwayLanes.goneHere(root);
        release(gone);

        assertFalse(gone.test(WorkspaceCollaborationService.participantHandle("session-closed")), "even a closed session is not judged gone");
        assertFalse(gone.test("agt_unnamed_reviewer"), "a session no readable lease names is not judged gone");
        assertFalse(fixture.project.store().workGroupProjection().grantRevoked(new LaneGrantId(pending.grantId())));
        assertEquals(0, revocations());
    }

    /**
     * Releasing reviews never throws when the log cannot be used.
     */
    @Test
    void releaseNeverThrowsWhenTheLogCannotBeUsed() {
        AwayLanes.releaseUnreachableReviews(null, temp.resolve("nowhere"), fixture.project.identity, participant -> true);
    }

    // endregion

    // region Helpers

    /**
     * Returns the away lanes this computer would offer.
     */
    private List<WorkIntent> offered() throws Exception {
        return AwayLanes.offered(fixture.project.store(), fixture.project.location.coordinationDirectory(), fixture.project.identity.nodeId());
    }

    /**
     * Releases unreachable reviews with no session counted as gone.
     */
    private void release() throws Exception {
        release(participant -> false);
    }

    /**
     * Releases unreachable reviews, counting the sessions the predicate names as gone.
     */
    private void release(Predicate<String> goneHere) throws Exception {
        AwayLanes.releaseUnreachableReviews(fixture.project.store(), fixture.project.location.coordinationDirectory(), fixture.project.identity, goneHere);
    }

    /**
     * Counts the lane revocations in this computer's log.
     */
    private long revocations() throws Exception {
        return fixture.project.store().events().stream().filter(event -> event.type() == PredictionEventType.LANE_REVOKED).count();
    }

    /**
     * Returns the lanes the run controller offers to the taker connection.
     */
    private List<String> wakeOffers() throws Exception {
        return new org.synesis.workspace.application.agent.run.EventLogObserver(fixture.project.location).observe()
                .reviewsOffered(AwayComputerFixture.PROVIDER, List.of(AwayComputerFixture.TAKER));
    }

    /** The away computer announces a reviewer lane and issues and consumes a review grant for it; all reach here by copy. */
    private LaneGrant awayReviewerWithoutLane(String participant, String snapshot) throws Exception {
        return reviewerWithoutLane(fixture.awayStore, fixture.away, participant, snapshot);
    }

    /** One computer announces a reviewer lane, ends it, and issues and consumes a review grant for it. */
    private LaneGrant reviewerWithoutLane(PredictionEventStore store, NodeIdentity computer, String participant, String snapshot) throws Exception {
        var grant = new LaneGrant(UUID.randomUUID(), fixture.project.group, fixture.awayLane.intentId(), participant, 1, true, snapshot);
        var reviewerLane = UUID.randomUUID();
        var introduced = new WorkIntent(reviewerLane, fixture.project.location.projectId(), participant, "codex", UUID.randomUUID(), "review", "acceptance",
                fixture.base, List.of(ResourceSelector.pathExact("src/review-" + participant + ".txt")), 1, fixture.project.group,
                WorkIntent.defaultAuthorityLineage(reviewerLane), WorkIntent.Status.ANNOUNCED);
        var services = new WorkIntentService(store, computer);
        services.announce(introduced);
        services.release(reviewerLane, participant);
        store.append(grant.grantId(), PredictionEventType.LANE_GRANT_ISSUED, computer.nodeId(), CollaborationCodec.encodeLaneGrant(grant), computer);
        store.append(grant.grantId(), PredictionEventType.LANE_GRANT_CONSUMED, computer.nodeId(), CollaborationCodec.encodeLaneGrant(grant), computer);
        fixture.sync();
        return grant;
    }

    /** This computer holds an open lane in the active group, so it is not stalled. */
    private void notStalled() throws Exception {
        new WorkIntentService(fixture.project.store(), fixture.project.identity).announce(new WorkIntent(UUID.randomUUID(),
                fixture.project.location.projectId(), "agt_here", "codex", UUID.randomUUID(), "mine", "acceptance", fixture.base,
                List.of(ResourceSelector.pathExact("src/mine.txt")), 1, fixture.project.group, WorkIntent.Status.ANNOUNCED));
        assertFalse(AwayLanes.stalled(fixture.project.store(), fixture.project.identity.nodeId()));
    }

    // endregion
}
