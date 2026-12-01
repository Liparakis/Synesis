package org.synesis.coordination.replication;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.synesis.coordination.replication.LeaderReplication.MemberConnection.State.CONNECTED;
import static org.synesis.coordination.replication.LeaderReplication.MemberConnection.State.DISCONNECTED;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.application.CoordinationService;
import org.synesis.coordination.application.WorkIntentService;
import org.synesis.coordination.domain.collaboration.CollaborationCodec;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.coordination.persistence.ProposalOutcome;
import org.synesis.coordination.persistence.ReplicationCodec;
import org.synesis.coordination.persistence.ReplicationMessage;
import org.synesis.coordination.persistence.ReplicationSettings;
import org.synesis.coordination.transport.http.CoordinationHttpServer;
import org.synesis.link.identity.IdentityBootstrap;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.link.onboarding.Onboarding;
import org.synesis.link.session.PeerSession;
import org.synesis.link.session.SessionCloseReason;

/**
 * A leader and a member computer, each with its own project root, node identity and coordination server, joined by
 * a real authenticated QUIC Link session on loopback (ADR-0098 step 4). The processes of the member's
 * agents are the stores opened here: they know their role only from the persisted settings file.
 */
@Timeout(120)
final class LinkReplicationTest {

    // region Constants

    /**
     * The participant that announces on the leader.
     */
    private static final String AGENT_A = "agt-a";

    /**
     * The participant that announces on the member.
     */
    private static final String AGENT_B = "agt-b";

    /**
     * The path of the lane of the leader.
     */
    private static final String A_PATH = "src/a.py";

    /**
     * The path of the lane of the member.
     */
    private static final String B_PATH = "src/b.py";

    /**
     * The folder of event files.
     */
    private static final String EVENTS_DIRECTORY = "events";

    /**
     * The format of an event file name from its sequence.
     */
    private static final String ENTRY_FILE_FORMAT = "%020d.sce";

    /**
     * The refusal code for a request the handler does not serve.
     */
    private static final String UNSUPPORTED = "REPLICATION_REQUEST_UNSUPPORTED";

    /** One pull interval, then the wait for the answer that does not come, then the record: the bound after traffic stops. */
    private static final int NOT_CONNECTED_WITHIN_SECONDS = LogExchange.PULL_INTERVAL_SECONDS + 15;

    // endregion

    // region Fields

    /**
     * Project ID shared by both computers.
     */
    private final UUID project = UUID.randomUUID();

    /**
     * Resources to close after the test, in the order they were opened.
     */
    private final List<AutoCloseable> toClose = new ArrayList<>();

    /**
     * Folder that holds both computers.
     */
    private Path temp;

    /**
     * Project folder of the leader computer.
     */
    private Path leaderRoot;

    /**
     * Project folder of the member computer.
     */
    private Path memberRoot;

    /**
     * Link profile folder of the leader computer.
     */
    private Path leaderProfile;

    /**
     * Link profile folder of the member computer.
     */
    private Path memberProfile;

    /**
     * Identity of the leader computer.
     */
    private NodeIdentity leader;

    /**
     * Identity of the member computer.
     */
    private NodeIdentity member;

    // endregion

    // region Setup

    /**
     * Creates the folders and identities and writes the leader and member settings.
     */
    @BeforeEach
    void setUp(@TempDir Path temp) throws Exception {
        this.temp = temp;
        leaderRoot = temp.resolve("leader/coordination");
        memberRoot = temp.resolve("member/coordination");
        leaderProfile = temp.resolve("leader/profile");
        memberProfile = temp.resolve("member/profile");
        leader = new IdentityBootstrap(leaderProfile).loadOrCreate().identity();
        member = new IdentityBootstrap(memberProfile).loadOrCreate().identity();
        ReplicationSettings.leader(Set.of(member.nodeId())).write(leaderRoot);
        ReplicationSettings.member(leader.nodeId()).write(memberRoot);
    }

    /**
     * Closes everything the test opened, newest first, ignoring failures.
     */
    @AfterEach
    void tearDown() {
        for (int index = toClose.size() - 1; index >= 0; index--) {
            try {
                toClose.get(index).close();
            } catch (Exception ignored) {
                // Best effort.
            }
        }
    }

    // endregion

    // region Tests

    /**
     * A claim made offline on the member is pulled by the leader once connected with identical bytes, and a later leader
     * entry reaches the member by notice.
     */
    @Test
    void aClaimMadeOfflineIsPulledByTheLeaderOnceConnectedAndTheLeadersLaterEntryReachesTheMember()
            throws Exception {
        var computers = new Computers(Set.of(member.nodeId()));
        WorkIntent lane = lane(project, UUID.randomUUID(), AGENT_B, B_PATH);

        // The service is the one a leader uses; this store resolved its role from replication.properties, and no
        // session exists yet: the entry goes to the member's own log and nothing waits for the leader.
        assertTrue(new WorkIntentService(store(memberRoot), member).announce(lane).acquired());
        assertEquals(0, PredictionEventStore.recordedEvents(leaderRoot));
        assertEquals(2, store(memberRoot).events().size());

        computers.attach();
        await(() -> PredictionEventStore.recordedEvents(leaderRoot) == 2, 8);

        await(() -> applied(leaderRoot, 2), 8);
        PredictionEventStore onLeader = store(leaderRoot);
        assertTrue(onLeader.events().stream().allMatch(event -> event.actorNodeId().equals(member.nodeId())));
        assertEquals(PredictionEventType.WORK_INTENT_ANNOUNCED, onLeader.events().getLast().type());
        for (long sequence = 1; sequence <= 2; sequence++) {
            var name = String.format(ENTRY_FILE_FORMAT, sequence);
            assertArrayEquals(Files.readAllBytes(memberRoot.resolve(EVENTS_DIRECTORY).resolve(name)),
                    Files.readAllBytes(leaderRoot.resolve("peers").resolve(member.nodeId()).resolve(EVENTS_DIRECTORY)
                            .resolve(name)));
        }
        assertTrue(onLeader.events().stream().allMatch(event -> {
            try {
                return event.verify();
            } catch (java.security.GeneralSecurityException failure) {
                return false;
            }
        }));

        // The leader's own agent appends; the member learns of it by notice, well before the 15 second pull.
        WorkIntent leaders = lane(project, UUID.randomUUID(), AGENT_A, A_PATH);
        assertTrue(new WorkIntentService(store(leaderRoot), leader).announce(leaders).acquired());
        await(() -> PredictionEventStore.recordedEvents(memberRoot) == 4, 8);
        await(() -> applied(memberRoot, 4), 8);
        assertEquals(encodedSet(store(leaderRoot)), encodedSet(store(memberRoot)));
        assertEquals(LogExchange.State.CONNECTED, computers.memberSide.exchange().state(leader.nodeId()));
        await(() -> computers.memberSide.state() == MemberReplication.State.CONNECTED, 8);
        assertEquals("CONNECTED", MemberReplication.recordedState(memberRoot).orElseThrow());
    }

    /**
     * A member holding the leader claim refuses an overlapping one and nothing is written to either log.
     */
    @Test
    void aMemberThatHasTheLeadersClaimRefusesAnOverlappingOneAndNothingReachesEitherLog() throws Exception {
        var computers = new Computers(Set.of(member.nodeId()));
        computers.attach();
        WorkIntent held = lane(project, UUID.randomUUID(), AGENT_A, "src/shared.py");
        assertTrue(new WorkIntentService(store(leaderRoot), leader).announce(held).acquired());
        await(() -> applied(memberRoot, 2), 8);
        WorkIntent overlapping = lane(project, held.group().value(), AGENT_B, "src/shared.py");

        IOException refusal = assertThrows(IOException.class,
                () -> store(memberRoot).append(overlapping.intentId(), PredictionEventType.WORK_INTENT_ANNOUNCED,
                        member.nodeId(), CollaborationCodec.encodeIntent(overlapping), member));

        assertEquals("OVERLAPPING_CLAIM", refusal.getMessage());
        assertEquals(0L, store(memberRoot).logHeads().get(PredictionEventStore.OWN_LOG));
        assertEquals(2, PredictionEventStore.recordedEvents(leaderRoot));
    }

    /**
     * A step-2 proposal is answered as unsupported over the session and the relay, and nothing is placed.
     */
    @Test
    void aProposalOfAStepTwoMemberIsAnsweredUnsupportedAndNothingIsPlaced() throws Exception {
        var computers = new Computers(Set.of(member.nodeId()));
        computers.attach();
        byte[] entry = {1, 2, 3};

        assertEquals(refused(UNSUPPORTED),
                sendFromMember(computers, new ReplicationMessage.Propose(project, entry)));
        assertEquals(refused(UNSUPPORTED),
                ReplicationCodec.decode(computers.memberSide.relay(ReplicationCodec.encode(
                        new ReplicationMessage.Propose(project, entry)))));
        assertEquals(0, PredictionEventStore.recordedEvents(leaderRoot));
    }

    /**
     * The leader answers heads and pulls by its node ID for an admitted node, gives empty pages past the head or for an
     * unknown log.
     */
    @Test
    void theLeaderAnswersWhatItHoldsUnderItsNodeIdToAdmittedNodes() throws Exception {
        var computers = new Computers(Set.of(member.nodeId()));
        computers.attach();
        assertTrue(new WorkIntentService(store(leaderRoot), leader)
                .announce(lane(project, UUID.randomUUID(), AGENT_A, A_PATH)).acquired());

        // The leader's own log is named by its node ID in the heads it answers, never by a local alias.
        ReplicationMessage heads = sendFromMember(computers, new ReplicationMessage.Heads(project));
        assertTrue(heads instanceof ReplicationMessage.HeadList list && list.heads().get(leader.nodeId()) == 2L,
                heads.toString());
        ReplicationMessage page = sendFromMember(computers,
                new ReplicationMessage.Pull(project, leader.nodeId(), 0, 10, 100_000));
        assertEquals(2, ((ReplicationMessage.Entries) page).entries().size());
        assertEquals(List.of(), ((ReplicationMessage.Entries) sendFromMember(computers,
                new ReplicationMessage.Pull(project, leader.nodeId(), 2, 10, 100_000))).entries());
        // A log it does not hold is an empty page.
        assertEquals(List.of(), ((ReplicationMessage.Entries) sendFromMember(computers,
                new ReplicationMessage.Pull(project, "sl1-nobody", 0, 10, 100_000))).entries());
    }

    /**
     * A node that is not a member is refused heads, pulls and notices and is not recorded as a member.
     */
    @Test
    void aNodeThatIsNotAMemberKeepsItsSessionButGetsNeitherTheHeadsNorTheLogsAndIsNotRecordedAsAMember() throws Exception {
        var computers = new Computers(Set.of("sl1-someone-else"));
        // The session is kept for a joiner the owner accepts later; it is served nothing until the settings name it.
        computers.leaderSide.attach(computers.leaderSession);
        assertFalse(computers.leaderSide.isMember(member.nodeId()));
        assertTrue(recorded(member.nodeId()).isEmpty());
        assertTrue(new WorkIntentService(store(leaderRoot), leader)
                .announce(lane(project, UUID.randomUUID(), AGENT_A, A_PATH)).acquired());

        assertEquals(refused("PROPOSER_NOT_A_MEMBER"), sendFromMember(computers, new ReplicationMessage.Heads(project)));
        assertEquals(refused("PROPOSER_NOT_A_MEMBER"),
                sendFromMember(computers, new ReplicationMessage.Pull(project, leader.nodeId(), 0, 10, 1000)));
        assertEquals(refused("PROPOSER_NOT_A_MEMBER"),
                sendFromMember(computers, new ReplicationMessage.Notice(project, 5)));
        assertEquals(2, PredictionEventStore.recordedEvents(leaderRoot));
        assertEquals(0, PredictionEventStore.recordedEvents(memberRoot));
    }

    /**
     * Requests for another project are refused, notices are ignored, and what a member does not serve is unsupported.
     */
    @Test
    void anotherProjectsRequestsAreRefusedAndWhatAMembersHandlerDoesNotServeIsUnsupported() throws Exception {
        var computers = new Computers(Set.of(member.nodeId()));
        computers.attach();
        var other = UUID.randomUUID();

        assertEquals(refused("PROPOSAL_PROJECT_MISMATCH"),
                sendFromMember(computers, new ReplicationMessage.Pull(other, member.nodeId(), 0, 10, 1000)));
        assertEquals(refused("PROPOSAL_PROJECT_MISMATCH"), sendFromMember(computers, new ReplicationMessage.Heads(other)));
        // A notice only makes a pull happen; one for another project is heard and ignored.
        assertEquals(new ReplicationMessage.Noticed(), sendFromMember(computers, new ReplicationMessage.Notice(other, 5)));
        assertEquals(new ReplicationMessage.Noticed(),
                sendFromLeader(computers, new ReplicationMessage.Notice(project, 5)));
        assertEquals(refused(UNSUPPORTED),
                sendFromLeader(computers, new ReplicationMessage.Propose(project, new byte[] {1})));
        // The member's loopback relay serves nothing since step 4.
        assertEquals(refused(UNSUPPORTED), ReplicationCodec.decode(
                computers.memberSide.relay(ReplicationCodec.encode(new ReplicationMessage.Heads(project)))));
    }

    /**
     * A member with no leader session appends to its own log at once and reports disconnected.
     */
    @Test
    void aMemberWithNoLeaderSessionAppendsToItsOwnLogAtOnce() throws Exception {
        // The member's coordination server is up and relays, but no Link session was ever attached.
        MemberReplication replication = closing(MemberReplication.open(memberRoot, project));
        replication.serve(server(memberRoot, member));
        WorkIntent lane = lane(project, UUID.randomUUID(), AGENT_B, B_PATH);

        long started = System.nanoTime();
        assertTrue(new WorkIntentService(store(memberRoot), member).announce(lane).acquired());

        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) < 5, "must not wait for a leader");
        assertEquals(2, store(memberRoot).events().size());
        assertEquals(MemberReplication.State.DISCONNECTED, replication.state());
    }

    /**
     * A member process with no coordination server appends to its own log and writes no endpoint file.
     */
    @Test
    void aMemberProcessWithNoCoordinationServerAppendsToItsOwnLogToo() throws Exception {
        WorkIntent lane = lane(project, UUID.randomUUID(), AGENT_B, B_PATH);

        assertTrue(new WorkIntentService(store(memberRoot), member).announce(lane).acquired());

        assertEquals(2, PredictionEventStore.recordedEvents(memberRoot));
        assertFalse(Files.exists(memberRoot.resolve("replication.endpoint")));
    }

    /**
     * After the session is lost a member still appends at once to its own log and the leader receives nothing.
     */
    @Test
    void aLostSessionDoesNotStopAMembersAppends() throws Exception {
        var computers = new Computers(Set.of(member.nodeId()));
        computers.attach();
        computers.leaderSession.closeGracefully(SessionCloseReason.LOCAL_REQUEST).toCompletableFuture()
                .get(10, TimeUnit.SECONDS);
        await(() -> computers.memberSession.terminalCompletion().toCompletableFuture().isDone(), 10);
        WorkIntent lane = lane(project, UUID.randomUUID(), AGENT_B, B_PATH);

        long started = System.nanoTime();
        assertTrue(new WorkIntentService(store(memberRoot), member).announce(lane).acquired());

        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) < 5, "must not wait for a session");
        assertEquals(2, store(memberRoot).events().size());
        assertEquals(0, PredictionEventStore.recordedEvents(leaderRoot));
    }

    /**
     * The leader records each member as disconnected and then connected and then disconnected with times that never go
     * back, and removes the record when it stops.
     */
    @Test
    void theLeaderRecordsWhetherEachMemberIsConnectedAndSinceWhenAndRemovesTheRecordWhenItStops() throws Exception {
        var computers = new Computers(Set.of(member.nodeId()));
        await(() -> recorded(member.nodeId()).filter(found -> found.state() == DISCONNECTED).isPresent(), 8);
        Instant serving = recorded(member.nodeId()).orElseThrow().since();

        computers.attach();
        await(() -> recorded(member.nodeId()).filter(found -> found.state() == CONNECTED).isPresent(), 8);
        Instant connected = recorded(member.nodeId()).orElseThrow().since();
        assertFalse(connected.isBefore(serving));

        computers.memberSession.closeGracefully(SessionCloseReason.LOCAL_REQUEST).toCompletableFuture()
                .get(10, TimeUnit.SECONDS);
        await(() -> recorded(member.nodeId()).filter(found -> found.state() == DISCONNECTED).isPresent(), 10);
        assertFalse(recorded(member.nodeId()).orElseThrow().since().isBefore(connected));

        computers.leaderSide.close();
        assertEquals(Optional.empty(), LeaderReplication.recordedMembers(leaderRoot));
    }

    /**
     * S7 run 3 (2026-10-20): the Link between two computers was cut by a firewall that drops every packet. The session
     * that Link still holds open stayed {@code CONNECTED} in the owner's record for ten minutes, so the owner never
     * judged the member away. Every computer, whichever side dialled, records a peer as not connected within the bound
     * after traffic to it stops, and as connected again when it is answered.
     */
    @Test
    void aSessionWhosePathWentSilentIsRecordedNotConnectedWithinTheBoundOnBothSidesAndConnectedAgainWhenItIsAnsweredAgain() throws Exception {
        var computers = new Computers(Set.of(member.nodeId()));
        computers.attach();
        awaitRecordedAs(CONNECTED);
        await(() -> computers.memberSide.state() == MemberReplication.State.CONNECTED, 8);
        Instant connected = recorded(member.nodeId()).orElseThrow().since();

        computers.silent.set(true);
        awaitRecordedAs(DISCONNECTED);
        await(() -> computers.memberSide.state() == MemberReplication.State.DISCONNECTED, NOT_CONNECTED_WITHIN_SECONDS);
        assertFalse(computers.leaderSession.terminalCompletion().toCompletableFuture().isDone(), "Link still holds the session: the record does not wait for its end");
        assertFalse(recorded(member.nodeId()).orElseThrow().since().isBefore(connected));

        computers.silent.set(false);
        awaitRecordedAs(CONNECTED);
        await(() -> computers.memberSide.state() == MemberReplication.State.CONNECTED, NOT_CONNECTED_WITHIN_SECONDS);
    }

    /**
     * A new session is recorded connected while the silent one is still open, and its first pull brings the member entry
     * to the leader.
     */
    @Test
    void aNewSessionIsRecordedConnectedWhileTheSilentOneIsStillHeldOpen() throws Exception {
        var computers = new Computers(Set.of(member.nodeId()));
        computers.attach();
        awaitRecordedAs(CONNECTED);
        computers.silent.set(true);
        awaitRecordedAs(DISCONNECTED);

        PeerSession[] fresh = computers.link(new AtomicBoolean());
        computers.leaderSide.attach(fresh[0]);
        computers.memberSide.attach(fresh[1]);

        awaitRecordedAs(CONNECTED);
        assertFalse(computers.leaderSession.terminalCompletion().toCompletableFuture().isDone(), "the silent session is still open");
        // The first pull of the new session is answered: the leader holds what the member wrote.
        assertTrue(new WorkIntentService(store(memberRoot), member).announce(lane(project, UUID.randomUUID(), AGENT_B, B_PATH)).acquired());
        await(() -> PredictionEventStore.recordedEvents(leaderRoot) == 2, 8);
    }

    /**
     * The leader record skips unreadable lines and names only the current members once the leader runs.
     */
    @Test
    void theLeadersRecordNamesOnlyCurrentMembersAndSkipsLinesItCannotRead() throws Exception {
        Files.writeString(leaderRoot.resolve(LeaderReplication.MEMBERS_FILE),
                "sl1-removed CONNECTED 2026-10-17T10:00:00Z\nsl1-garbled CONNECTED yesterday\nhalf-a-line\n");
        assertEquals(Map.of("sl1-removed", new LeaderReplication.MemberConnection(CONNECTED, Instant.parse("2026-10-17T10:00:00Z"))),
                LeaderReplication.recordedMembers(leaderRoot).orElseThrow());

        closing(new LeaderReplication(leaderRoot, project, Set.of(member.nodeId())));

        await(() -> recorded(member.nodeId()).isPresent(), 8);
        assertEquals(Set.of(member.nodeId()), LeaderReplication.recordedMembers(leaderRoot).orElseThrow().keySet());
    }

    /**
     * A held copy that differs from the leader log makes the member report diverged and place nothing more.
     */
    @Test
    void aCopyThatDiffersFromTheLeadersLogStopsThePullingLoudlyAndNothingMoreIsPlaced() throws Exception {
        var computers = new Computers(Set.of(member.nodeId()));
        computers.attach();
        var group = UUID.randomUUID();
        assertTrue(new WorkIntentService(store(leaderRoot), leader)
                .announce(lane(project, group, AGENT_A, A_PATH)).acquired());
        await(() -> PredictionEventStore.recordedEvents(memberRoot) == 2, 8);
        // The member's copy of the leader's second entry becomes another valid entry the leader never wrote.
        Path scratch = temp.resolve("scratch/coordination");
        Path copy = memberRoot.resolve("peers").resolve(leader.nodeId()).resolve(EVENTS_DIRECTORY);
        Files.createDirectories(scratch.resolve(EVENTS_DIRECTORY));
        var first = String.format(ENTRY_FILE_FORMAT, 1);
        var second = String.format(ENTRY_FILE_FORMAT, 2);
        Files.copy(copy.resolve(first), scratch.resolve(EVENTS_DIRECTORY).resolve(first));
        assertTrue(new WorkIntentService(new PredictionEventStore(scratch, project), leader)
                .announce(lane(project, group, "agt-z", "src/z.py")).acquired());
        Files.copy(scratch.resolve(EVENTS_DIRECTORY).resolve(second), copy.resolve(second),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        assertTrue(new WorkIntentService(store(leaderRoot), leader)
                .announce(lane(project, group, "agt-c", "src/c.py")).acquired());

        await(() -> computers.memberSide.state() == MemberReplication.State.DIVERGED, 8);

        assertEquals("DIVERGED", MemberReplication.recordedState(memberRoot).orElseThrow());
        assertEquals(LogExchange.State.DIVERGED, computers.memberSide.exchange().state(leader.nodeId()));
        assertEquals(2, PredictionEventStore.recordedEvents(memberRoot), "nothing more is placed in the diverged copy");
    }

    /**
     * Each side opens only from its own persisted role, and an unknown role fails.
     */
    @Test
    void eachSideIsOpenedFromItsOwnPersistedRoleAndFromNoOther() throws Exception {
        assertThrows(IOException.class, () -> LeaderReplication.open(memberRoot, project));
        assertThrows(IOException.class, () -> MemberReplication.open(leaderRoot, project));
        assertThrows(IOException.class, () -> MemberReplication.open(temp.resolve("none"), project));
        Files.writeString(leaderRoot.resolve(ReplicationSettings.FILE), "role=boss\n");
        assertThrows(IOException.class, () -> LeaderReplication.open(leaderRoot, project));
        ReplicationSettings.leader(Set.of(member.nodeId())).write(leaderRoot);

        LeaderReplication opened = closing(LeaderReplication.open(leaderRoot, project));
        assertTrue(opened.handler() != null);
    }

    /**
     * A member refuses a session to a node that is not its leader.
     */
    @Test
    void aSessionToANodeThatIsNotTheLeaderCannotBeAttachedToAMember() throws Exception {
        var computers = new Computers(Set.of(member.nodeId()));
        MemberReplication other = closing(new MemberReplication(memberRoot, project, "sl1-not-the-leader"));
        assertThrows(IllegalArgumentException.class, () -> other.attach(computers.memberSession));
        assertFalse(other.state() == MemberReplication.State.CONNECTED);
    }

    /**
     * The owner hook runs after member entries arrive and not for a pull that placed nothing.
     */
    @Test
    void theOwnersHookRunsAfterAMembersEntriesArrivedAndNotWhenNothingDid() throws Exception {
        var calls = new AtomicInteger();
        var computers = new Computers(Set.of(member.nodeId()), calls::incrementAndGet);
        computers.attach();
        await(() -> computers.leaderSide.exchange().state(member.nodeId()) == LogExchange.State.CONNECTED, 8);
        assertEquals(0, calls.get(), "a pull that placed nothing is not news");

        assertTrue(new WorkIntentService(store(memberRoot), member)
                .announce(lane(project, UUID.randomUUID(), AGENT_B, B_PATH)).acquired());

        await(() -> calls.get() >= 1, 10);
        assertEquals(2, PredictionEventStore.recordedEvents(leaderRoot));
    }

    /**
     * The owner code is told after every pull that reached the member even when nothing new came.
     */
    @Test
    void theOwnersCodeIsToldAfterEveryPullThatReachedTheMemberEvenWhenNothingNewCameSoALateCommitIsRetried() throws Exception {
        var told = new AtomicInteger();
        var computers = new Computers(Set.of(member.nodeId()));
        computers.leaderSide.whenPulled(told::incrementAndGet);
        computers.attach();
        await(() -> computers.leaderSide.exchange().state(member.nodeId()) == LogExchange.State.CONNECTED, 8);
        await(() -> told.get() >= 1, 10);
        int first = told.get();

        // No entry arrives, so only the periodic pull can tell the code again (the commit may be what is late).
        await(() -> told.get() > first, LogExchange.PULL_INTERVAL_SECONDS + 10);

        assertEquals(0, PredictionEventStore.recordedEvents(leaderRoot), "no entry was placed");
    }

    /**
     * A hook that fails does not undo the copy or stop the exchange.
     */
    @Test
    void aHookThatFailsDoesNotUndoTheCopyOrStopTheExchange() throws Exception {
        Computers computers = new Computers(Set.of(member.nodeId()), () -> {
            throw new IllegalStateException("the merge driver is down");
        });
        computers.attach();

        assertTrue(new WorkIntentService(store(memberRoot), member)
                .announce(lane(project, UUID.randomUUID(), AGENT_B, B_PATH)).acquired());

        await(() -> PredictionEventStore.recordedEvents(leaderRoot) == 2, 10);
        await(() -> applied(leaderRoot, 2), 10);
        assertEquals(LogExchange.State.CONNECTED, computers.leaderSide.exchange().state(member.nodeId()));
    }

    // endregion

    // region Helpers

    /** While {@code silent} is set, an end of the session hears every request and answers none: the path went silent, the session stays open. */
    private static PeerSession.ApplicationStreamHandler unlessSilent(AtomicBoolean silent, PeerSession.ApplicationStreamHandler handler) {
        return (remote, payload) -> silent.get() ? new CompletableFuture<>() : handler.handle(remote, payload);
    }

    /**
     * Registers a resource to be closed after the test and returns it.
     */
    private <T extends AutoCloseable> T closing(T resource) {
        toClose.add(resource);
        return resource;
    }

    /** A started loopback coordination server over a coordination folder, as the daemon runs one. */
    private CoordinationHttpServer server(Path root, NodeIdentity identity) throws Exception {
        CoordinationHttpServer server = closing(new CoordinationHttpServer(
                new CoordinationService(new PredictionEventStore(root, project), identity),
                new InetSocketAddress("127.0.0.1", 0), null, null, null));
        server.start();
        return server;
    }

    /**
     * Builds an announced lane in a group for a participant and a path.
     */
    private static WorkIntent lane(UUID project, UUID group, String participant, String path) {
        var intentId = UUID.randomUUID();
        return new WorkIntent(intentId, project, participant, "codex", UUID.randomUUID(), "Build a board",
                "CRUD and persistence", "base-commit", List.of(ResourceSelector.pathExact(path)), 1, group,
                WorkIntent.defaultAuthorityLineage(intentId), WorkIntent.Status.ANNOUNCED,
                WorkIntent.Role.PRODUCER, List.of());
    }

    /**
     * Opens a store on a project folder.
     */
    private PredictionEventStore store(Path root) throws Exception {
        return new PredictionEventStore(root, project);
    }

    /**
     * Polls a condition until it holds or the seconds run out, failing the test in that case.
     */
    private static void await(BooleanSupplier condition, int seconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(25);
        }
        assertTrue(condition.getAsBoolean(), "condition not reached in " + seconds + " s");
    }

    /** Whether a fresh store over the folder holds this many entries that took effect; false while it cannot open. */
    private boolean applied(Path root, int count) {
        try {
            return store(root).events().size() == count;
        } catch (Exception busy) {
            return false;
        }
    }

    /**
     * Returns the sorted hex of every event of a store.
     */
    private static List<String> encodedSet(PredictionEventStore store) {
        return store.events().stream().map(event -> java.util.HexFormat.of().formatHex(event.encoded())).sorted()
                .toList();
    }

    /**
     * Sends a request from the member session and decodes the answer.
     */
    private ReplicationMessage sendFromMember(Computers computers, ReplicationMessage request) throws Exception {
        return ReplicationCodec.decode(computers.memberSession.requestApplication(ReplicationCodec.encode(request))
                .toCompletableFuture().get(10, TimeUnit.SECONDS));
    }

    /**
     * Sends a request from the leader session and decodes the answer.
     */
    private ReplicationMessage sendFromLeader(Computers computers, ReplicationMessage request) throws Exception {
        return ReplicationCodec.decode(computers.leaderSession.requestApplication(ReplicationCodec.encode(request))
                .toCompletableFuture().get(10, TimeUnit.SECONDS));
    }

    /**
     * Builds the answer of a refused request with a code.
     */
    private static ReplicationMessage refused(String code) {
        return new ReplicationMessage.Outcome(new ProposalOutcome.Refused(code));
    }

    /**
     * Waits until the member is recorded in the given state.
     */
    private void awaitRecordedAs(LeaderReplication.MemberConnection.State state) throws InterruptedException {
        await(() -> recorded(member.nodeId()).filter(found -> found.state() == state).isPresent(), NOT_CONNECTED_WITHIN_SECONDS);
    }

    /**
     * Returns the recorded connection of a member node.
     */
    private Optional<LeaderReplication.MemberConnection> recorded(String nodeId) {
        return LeaderReplication.recordedMembers(leaderRoot).map(members -> members.get(nodeId));
    }

    // endregion

    // region Types

    /**
     * Both computers replication objects, started and joined by one Link session.
     */
    private final class Computers {

        // region Fields

        /**
         * Replication of the leader computer.
         */
        final LeaderReplication leaderSide;

        /**
         * Replication of the member computer.
         */
        final MemberReplication memberSide;

        /**
         * Link session as seen by the leader computer.
         */
        final PeerSession leaderSession;

        /**
         * Link session as seen by the member computer.
         */
        final PeerSession memberSession;

        /** Silences the first session. */
        final AtomicBoolean silent = new AtomicBoolean();

        // endregion

        // region Helpers

        /**
         * Starts both computers for a member set and joins them by one Link session.
         */
        Computers(Set<String> members) throws Exception {
            this(members, () -> {
            });
        }

        /**
         * Starts both computers with a hook that runs after entries arrive on the leader.
         */
        Computers(Set<String> members, Runnable afterArrivals) throws Exception {
            leaderSide = closing(new LeaderReplication(leaderRoot, project, members, afterArrivals));
            memberSide = closing(MemberReplication.open(memberRoot, project));
            server(leaderRoot, leader);
            memberSide.serve(server(memberRoot, member));
            PeerSession[] first = link(silent);
            leaderSession = first[0];
            memberSession = first[1];
        }

        /** A new Link session between the two computers, as a redial makes one: the leader's end, then the member's. */
        PeerSession[] link(AtomicBoolean silent) throws Exception {
            Onboarding.PreparedHost host = closing(new Onboarding(leaderProfile, ignored -> {
            }).createCompactInvitation(null, unlessSilent(silent, leaderSide.handler()), ignored -> {
            }));
            CompletableFuture<PeerSession> hosted = CompletableFuture.supplyAsync(() -> {
                try {
                    return host.awaitConnectionAndKeepAlive();
                } catch (Exception failure) {
                    throw new CompletionException(failure);
                }
            });
            Onboarding.PreparedJoin join = closing(new Onboarding(memberProfile, ignored -> {
            }).importInvitation(host.invitationLink(), unlessSilent(silent, memberSide.handler()), ignored -> {
            }));
            PeerSession fromMember = join.connectAndKeepAlive();
            PeerSession fromLeader = hosted.get(30, TimeUnit.SECONDS);
            closing(() -> fromMember.closeGracefully(SessionCloseReason.LOCAL_REQUEST));
            closing(() -> fromLeader.closeGracefully(SessionCloseReason.LOCAL_REQUEST));
            return new PeerSession[] {fromLeader, fromMember};
        }

        /**
         * Attaches both sessions to their replication.
         */
        void attach() {
            leaderSide.attach(leaderSession);
            memberSide.attach(memberSession);
        }

        // endregion
    }

    // endregion
}
