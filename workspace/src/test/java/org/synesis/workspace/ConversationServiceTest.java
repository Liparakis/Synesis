package org.synesis.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.coordination.application.WorkIntentService;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.domain.conversation.ConversationMessage;
import org.synesis.coordination.domain.operator.OperatorRequest;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.coordination.persistence.ReplicationSettings;

import org.synesis.link.identity.IdentityBootstrap;

import org.synesis.workspace.agent.AgentReason;
import org.synesis.workspace.agent.AgentResponse;
import org.synesis.workspace.agent.AgentStatus;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.agent.completion.CompleteTaskRequest;
import org.synesis.workspace.application.agent.completion.CompletionOutcome;
import org.synesis.workspace.application.agent.run.AgentRunController;
import org.synesis.workspace.application.agent.run.EventLogObserver;
import org.synesis.workspace.application.agent.session.AgentSessionService;
import org.synesis.workspace.application.agent.session.SessionResolutionRequest;
import org.synesis.workspace.application.agent.workflow.AgentNextActionService;
import org.synesis.workspace.application.agent.workflow.AgentTaskCompletionService;
import org.synesis.workspace.application.agent.workflow.NextActionRequest;
import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import org.synesis.workspace.application.conversation.ConversationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.lifecycle.recovery.RecoverySnapshotService;
import org.synesis.workspace.test.ProviderTestSupport;

/**
 * Exercises what lanes with real session bindings may say to each other, who is handed it, and
 * that saying it changes nothing a lane may do (ADR-0093).
 */
@SuppressWarnings("unchecked")
class ConversationServiceTest {

    // region Constants

    /**
     * The provider whose sessions the tests use.
     */
    private static final String PROVIDER = "codex";

    /**
     * The first connection, which claims {@code src/A.java}.
     */
    private static final String A = "inst-1";

    /**
     * The second connection, which claims {@code src/B.java}.
     */
    private static final String B = "inst-2";

    /**
     * The third connection, which claims {@code src/C.java}.
     */
    private static final String C = "inst-3";

    /**
     * The acceptance text of a lane that is expected to finish without changing any file.
     */
    private static final String NO_CHANGE = "Verification succeeds without repository mutation";

    // endregion

    // region Fields

    /**
     * The temporary directory that holds the project of a test.
     */
    @TempDir
    Path tempDir;

    /**
     * The project's control checkout.
     */
    private Path projectRoot;

    /**
     * The service that initialises and locates the project.
     */
    private ProjectApplicationService projectService;

    /**
     * The service that holds the session bindings of the lanes.
     */
    private ProviderSessionBindingService bindingService;

    /**
     * The conversation service under test.
     */
    private ConversationService conversations;

    /**
     * The next-action service used to compare what a lane is told before and after a message.
     */
    private AgentNextActionService nextActionService;

    /**
     * The work group that the first claim of a test created.
     */
    private UUID workGroup;

    // endregion

    // region Setup

    /**
     * Creates a Git project with Synesis and Codex, three connected lanes with claims, and the services under test.
     */
    @BeforeEach
    void setUp() throws Exception {
        projectRoot = tempDir.resolve("test-project");
        Files.createDirectories(projectRoot);
        org.synesis.workspace.test.TestGit.run(projectRoot, "init");
        org.synesis.workspace.test.TestGit.run(projectRoot, "config", "user.name", "Test User");
        org.synesis.workspace.test.TestGit.run(projectRoot, "config", "user.email", "test@example.com");
        Files.writeString(projectRoot.resolve("README.md"), "# Test Project\n");
        org.synesis.workspace.test.TestGit.run(projectRoot, "add", ".");
        org.synesis.workspace.test.TestGit.run(projectRoot, "commit", "-m", "Initial commit");

        projectService = new ProjectApplicationService();
        projectService.init(projectRoot);
        ProviderTestSupport.install(projectService.locate(projectRoot), PROVIDER);
        bindingService = new ProviderSessionBindingService();
        conversations = new ConversationService();
        nextActionService = new AgentNextActionService();

        claim(A, "src/A.java");
        claim(B, "src/B.java");
        claim(C, "src/C.java");
    }

    // endregion

    // region Tests

    /**
     * Proves that a member named by a file it claims or by its handle gives the same conversation.
     */
    @Test
    void aMemberIsNamedByAFileItClaimsOrByItsHandleAndBothGiveTheSameConversation() throws Exception {
        UUID byFile = conversationOf(send(A, List.of("src/B.java"), "does listing create the store?"));
        UUID byHandle = conversationOf(send(A, List.of(handle(B)), "I mean the store file"));

        assertEquals(byFile, byHandle);
        assertEquals(ConversationMessage.conversationOf(List.of(lineage(A), lineage(B))), byFile);
        assertEquals(2, unread(B).messages().size());
    }

    /**
     * Proves that an unknown name is refused with the open lanes listed and nothing recorded.
     */
    @Test
    void anUnknownNameIsRefusedWithTheOpenLanesAndNothingIsRecorded() throws Exception {
        AgentResponse unknown = send(A, List.of("src/Nobody.java"), "anyone?");

        assertEquals(AgentStatus.BLOCKED, unknown.status(), unknown.toJson());
        assertEquals("MESSAGE_MEMBER_NOT_FOUND", result(unknown).get("reason"));
        assertEquals(List.of("src/Nobody.java"), result(unknown).get("notFound"));
        List<Map<String, Object>> open = (List<Map<String, Object>>) result(unknown).get("openLanes");
        assertEquals(List.of(List.of("src/B.java"), List.of("src/C.java")), open.stream().map(lane -> lane.get("claims")).toList());
        assertTrue(store().conversationProjection().messages().isEmpty());
    }

    /**
     * Proves that a caller naming only its own file or handle has no one to write to.
     */
    @Test
    void aCallerNamingOnlyItsOwnFileOrHandleHasNoOneToWriteTo() throws Exception {
        assertEquals("MESSAGE_MEMBER_NOT_FOUND", result(send(A, List.of("src/A.java"), "to myself")).get("reason"));
        assertEquals("MESSAGE_MEMBER_NOT_FOUND", result(send(A, List.of(handle(A)), "to myself")).get("reason"));
        assertTrue(store().conversationProjection().messages().isEmpty());
    }

    /**
     * Proves that a non-member can neither write to nor read a conversation.
     */
    @Test
    void aNonMemberCannotWriteToOrReadAConversation() throws Exception {
        UUID conversation = conversationOf(send(A, List.of("src/B.java"), "between us"));

        AgentResponse intruder = sendTo(C, conversation, "let me in");
        AgentResponse nonexistent = sendTo(C, UUID.randomUUID(), "let me in");

        assertEquals(AgentStatus.BLOCKED, intruder.status(), intruder.toJson());
        assertEquals("CONVERSATION_NOT_FOUND", result(intruder).get("reason"));
        assertEquals(result(nonexistent).get("reason"), result(intruder).get("reason"), "that it exists is not shown to a non-member");
        assertTrue(conversations.history(projectRoot, PROVIDER, C).isEmpty());
        assertTrue(unread(C).messages().isEmpty());
        assertEquals(1, store().conversationProjection().messages().size());
    }

    /**
     * Proves that a message is handed over again until the next call acknowledges the batch.
     */
    @Test
    void aMessageIsHandedOverAgainUntilTheBatchIsAcknowledgedByTheNextCall() throws Exception {
        send(A, List.of("src/B.java"), "first");

        ConversationService.Unread handed = unread(B);
        assertEquals(1, handed.messages().size());
        assertEquals("first", handed.messages().getFirst().get("text"));
        assertEquals(1, unread(B).messages().size(), "a connection that never calls again leaves the batch unread");
        assertEquals(1, store().conversationProjection().unread(lineage(B)).size());

        ConversationService.Unread acknowledged = unread(B, handed.cursor());
        assertTrue(acknowledged.messages().isEmpty());
        assertTrue(store().conversationProjection().unread(lineage(B)).isEmpty(), "the durable mark moved");
        assertTrue(unread(B).messages().isEmpty(), "a connection that knows nothing is handed nothing more");

        send(A, List.of("src/B.java"), "second");
        assertEquals(List.of("second"), unread(B).messages().stream().map(message -> message.get("text")).toList());
    }

    /**
     * Proves that a successor lane reads its predecessor's conversations and is handed what was unread.
     */
    @Test
    void aSuccessorLaneReadsItsPredecessorsConversationsAndIsHandedWhatWasUnread() throws Exception {
        UUID conversation = conversationOf(send(A, List.of("src/B.java"), "A asks"));
        send(B, List.of("src/A.java"), "B answers");
        assertEquals("B answers", unread(A).messages().getFirst().get("text"));

        ProjectLocation location = projectService.locate(projectRoot);
        var binding = bindingService.find(location, PROVIDER, A).orElseThrow();
        WorkIntent claim = laneOf(A);
        RecoverySnapshotService.Snapshot snapshot = new RecoverySnapshotService().materialize(location, binding.sessionId());
        var intents = new WorkIntentService(store(), new IdentityBootstrap(location.profile().resolve("link")).loadOrCreate().identity());
        intents.suspend(claim.participant());
        intents.holdRecovery(claim.participant(), snapshot.root().toString() + "#" + snapshot.contentHash());
        var successor = "inst-4";
        session(successor);
        new WorkspaceCollaborationService().continueLane(projectRoot, PROVIDER, successor, null, claim.intentId(), claim.version());

        assertEquals(lineage(successor), claim.authorityLineageId(), "the successor holds the predecessor's lane");
        List<Map<String, Object>> history = conversations.history(projectRoot, PROVIDER, successor);
        assertEquals(1, history.size());
        assertEquals(conversation.toString(), history.getFirst().get("conversation"));
        assertEquals(List.of("A asks", "B answers"), ((List<Map<String, Object>>) history.getFirst().get("messages")).stream().map(message -> message.get("text")).toList());
        assertEquals(List.of("B answers"), unread(successor).messages().stream().map(message -> message.get("text")).toList(), "what the predecessor never acknowledged");
        assertEquals(conversation, conversationOf(sendTo(successor, conversation, "the successor speaks")));
        assertEquals(1, unread(B).messages().stream().filter(message -> message.get("text").equals("the successor speaks")).count());
    }

    /**
     * Proves that at most ten unread messages are handed over at a time and the rest are counted.
     */
    @Test
    void atMostTenUnreadMessagesAreHandedOverAtATimeAndTheRestAreCounted() throws Exception {
        for (int number = 1; number <= 12; number++) {
            send(A, List.of("src/B.java"), "message " + number);
        }

        ConversationService.Unread first = unread(B);
        assertEquals(10, first.messages().size());
        assertEquals(2, first.moreUnread());
        assertEquals("message 1", first.messages().getFirst().get("text"));

        ConversationService.Unread second = unread(B, first.cursor());
        assertEquals(List.of("message 11", "message 12"), second.messages().stream().map(message -> message.get("text")).toList());
        assertEquals(0, second.moreUnread());
    }

    /**
     * Proves that the message after the per-lane limit and an overlong message are refused.
     */
    @Test
    void theFiftyFirstMessageOfALaneAndAnOverlongMessageAreRefused() throws Exception {
        for (int number = 1; number <= ConversationService.MAX_MESSAGES_PER_LANE; number++) {
            AgentResponse sent = send(A, List.of("src/B.java"), "message " + number);
            assertEquals(AgentStatus.COMPLETED, sent.status(), sent.toJson());
        }

        AgentResponse over = send(A, List.of("src/B.java"), "one too many");

        assertEquals(AgentStatus.BLOCKED, over.status(), over.toJson());
        assertEquals("MESSAGE_LIMIT_REACHED", result(over).get("reason"));
        assertEquals(50L, ((Number) result(over).get("sent")).longValue());
        assertEquals(50, ((Number) result(over).get("limit")).intValue());
        assertEquals(50, store().conversationProjection().sentBy(lineage(A)));
        assertEquals(AgentStatus.COMPLETED, send(B, List.of("src/A.java"), "another lane still may").status(), "the bound is the lane's own");

        assertEquals(AgentStatus.COMPLETED, send(C, List.of("src/A.java"), "x".repeat(ConversationService.MAX_MESSAGE_CHARS)).status());
        AgentResponse long2001 = send(C, List.of("src/A.java"), "x".repeat(ConversationService.MAX_MESSAGE_CHARS + 1));
        assertEquals("MESSAGE_TEXT_OUT_OF_BOUNDS", result(long2001).get("reason"), long2001.toJson());
        assertEquals("MESSAGE_TEXT_OUT_OF_BOUNDS", result(send(C, List.of("src/A.java"), "   ")).get("reason"));
    }

    /**
     * Proves that an address must be members or a conversation and that the operator is addressed alone.
     */
    @Test
    void anAddressMustBeMembersOrAConversationAndTheOperatorIsAddressedAlone() throws Exception {
        UUID conversation = conversationOf(send(A, List.of("src/B.java"), "hello"));

        assertEquals("MESSAGE_ADDRESS_REQUIRED", result(send(A, List.of(), "to nobody")).get("reason"));
        assertEquals("MESSAGE_ADDRESS_REQUIRED", result(conversations.send(new ConversationService.SendRequest(projectRoot, PROVIDER, A, List.of("src/B.java"), conversation, "both", ConversationService.Cursor.START))).get("reason"));
        assertEquals("OPERATOR_IS_ADDRESSED_ALONE", result(send(A, List.of("operator", "src/B.java"), "both")).get("reason"));
        assertEquals(1, store().conversationProjection().messages().size());
    }

    /**
     * Proves that a message to the operator becomes an operator request and changes nothing the lane may do.
     */
    @Test
    void aMessageToTheOperatorIsAnOperatorRequestThatChangesNothingTheLaneMayDo() throws Exception {
        List<Object> before = view(A);

        AgentResponse asked = send(A, List.of("operator"), "Which license should the new file carry?");

        assertEquals(AgentStatus.COMPLETED, asked.status(), asked.toJson());
        Optional<OperatorRequest> open = laneRequests().stream().findFirst();
        assertTrue(open.isPresent());
        assertEquals("Which license should the new file carry?", open.get().summary());
        assertEquals(lineage(A).toString(), open.get().raisedBy());
        assertEquals(result(asked).get("operatorRequest"), open.get().id());
        assertEquals(before, view(A), "the lane's next action is what it was");
        assertTrue(store().conversationProjection().messages().isEmpty(), "the question is a request, not a conversation");

        AgentResponse again = send(A, List.of("operator"), "Ask twice");
        assertEquals("OPERATOR_ALREADY_ASKED", result(again).get("reason"), again.toJson());
        assertEquals(1, store().operatorRequestProjection().open().size());
        assertEquals(AgentStatus.COMPLETED, send(B, List.of("operator"), "another lane may ask").status());
    }

    /**
     * Proves that the operator can close a request a lane raised and cannot close one that Synesis raised.
     */
    @Test
    void theOperatorClosesARequestALaneRaisedAndCannotCloseOneSynesisRaised() throws Exception {
        String lane = (String) result(send(A, List.of("operator"), "Which license?")).get("operatorRequest");
        ProjectLocation location = projectService.locate(projectRoot);
        PredictionEventStore store = store();
        var identity = location.loadOrCreateIdentity();
        var synesis = OperatorRequest.raised("opr_synesis000000001", OperatorRequest.BOUND_CONSUMER_ABSENT, "a consumer is absent", "");
        store.append(UUID.randomUUID(), PredictionEventType.OPERATOR_REQUEST_RAISED, identity.nodeId(), synesis.encodeRaised(), identity);

        Optional<String> refused = conversations.closeOperatorRequest(location, synesis.id(), "closing by hand");
        assertTrue(refused.isPresent());
        assertTrue(store().operatorRequestProjection().open().stream().anyMatch(request -> request.id().equals(synesis.id())), "a block that still holds stays open");

        assertEquals(Optional.empty(), conversations.closeOperatorRequest(location, lane, "answered by phone"));
        assertTrue(laneRequests().isEmpty());
        assertTrue(conversations.closeOperatorRequest(location, lane, "again").isPresent(), "an unknown or closed request is refused");
        assertEquals(AgentStatus.COMPLETED, send(A, List.of("operator"), "a new question once it is closed").status());
    }

    /**
     * Proves that adding only messages to the log changes no lane's next action.
     */
    @Test
    void addingOnlyMessagesToTheLogChangesNoLanesNextAction() throws Exception {
        List<List<Object>> before = List.of(view(A), view(B), view(C));

        send(A, List.of("src/B.java"), "question");
        send(B, List.of("src/A.java"), "answer");
        send(A, List.of("src/B.java", "src/C.java"), "to all");
        ConversationService.Unread handed = unread(B);
        unread(B, handed.cursor());

        assertEquals(1, deliveryMarks(), "the step acknowledged something real");
        assertTrue(store().conversationProjection().unread(lineage(B)).isEmpty());
        assertEquals(before, List.of(view(A), view(B), view(C)));
    }

    /**
     * Proves that a message between two lanes does not make a third lane's projected finish stale.
     */
    @Test
    void aMessageBetweenTwoLanesDoesNotMakeAThirdLanesProjectedFinishStale() throws Exception {
        WorkIntent third = laneOf(C);
        var worktree = Path.of(bindingService.find(projectService.locate(projectRoot), PROVIDER, C).orElseThrow().worktreePath());
        Files.createDirectories(worktree.resolve("src"));
        Files.writeString(worktree.resolve("src/C.java"), "final class C {}\n");
        AgentResponse projection = nextActionService.getNextAction(new NextActionRequest(projectRoot, PROVIDER, C, true));
        Map<String, Object> arguments = (Map<String, Object>) ((Map<String, Object>) result(projection).get("workflow")).get("arguments");
        assertEquals(third.intentId().toString(), arguments.get("intentId"), projection.toJson());

        send(A, List.of("src/B.java"), "question");
        send(B, List.of("src/A.java"), "answer");

        AgentResponse finished = new AgentTaskCompletionService().completeTask(new CompleteTaskRequest(projectRoot, PROVIDER, C, (String) arguments.get("summary"), null,
                UUID.fromString((String) arguments.get("intentId")), UUID.fromString((String) arguments.get("workGroupId")), ((Number) arguments.get("claimEpoch")).longValue(),
                ((Number) arguments.get("workGroupVersion")).longValue(), ((Number) arguments.get("expectedRevision")).longValue(), (String) arguments.get("participant"), false));

        assertFalse(finished.toJson().toLowerCase().contains("evidence_stale"), finished.toJson());
        assertEquals("integrated", ((Map<String, Object>) result(finished).get("completion")).get("task"), finished.toJson());
    }

    /** An FYI to the operator is kept and shown but is not a request a run stops for; a question still is. */
    @Test
    void aNonBlockingNoteToTheOperatorIsKeptButDoesNotCountAsABlockingRequest() throws Exception {
        var observer = new EventLogObserver(projectService.locate(projectRoot));

        AgentResponse noted = sendNote(A, "I kept X, as told");

        assertEquals(AgentStatus.COMPLETED, noted.status(), noted.toJson());
        OperatorRequest note = store().operatorRequestProjection().open().getFirst();
        assertEquals(OperatorRequest.LANE_NOTES_OPERATOR, note.condition());
        assertFalse(note.blocking());
        assertEquals(lineage(A).toString(), note.raisedBy());
        AgentRunController.Observation seen = observer.observe();
        assertTrue(seen.operatorRequests().isEmpty(), seen.operatorRequests().toString());
        assertEquals(1, seen.operatorNotes().size());

        AgentResponse asked = send(A, List.of("operator"), "Which license?");

        assertEquals(AgentStatus.COMPLETED, asked.status(), "a note does not use up the lane's one standing question: " + asked.toJson());
        assertEquals(1, observer.observe().operatorRequests().size());
        assertEquals("OPERATOR_ALREADY_ASKED", result(sendNote(A, "another")).get("reason"));
    }

    /**
     * Proves that the run observer sees the newest message addressed to a connection's lane and no progress in it.
     */
    @Test
    void theRunObserverSeesTheNewestMessageAddressedToAConnectionsLaneAndNoProgressInIt() throws Exception {
        var observer = new EventLogObserver(projectService.locate(projectRoot));
        AgentRunController.Observation before = observer.observe();
        assertTrue(before.newestUnreadMessageFor(PROVIDER, B).isEmpty());

        send(A, List.of("src/B.java"), "one");
        send(A, List.of("src/B.java", "src/C.java"), "two");
        List<ConversationMessage> said = store().conversationProjection().messages();
        AgentRunController.Observation after = observer.observe();
        assertFalse(after.progressedSince(before.headSequence()), "messages are not work");
        send(A, List.of("operator"), "a question");
        after = observer.observe();
        assertEquals(said.get(1).sequence(), after.newestUnreadMessageFor(PROVIDER, B).getAsLong());
        assertEquals(said.get(1).sequence(), after.newestUnreadMessageFor(PROVIDER, C).getAsLong());
        assertTrue(after.newestUnreadMessageFor(PROVIDER, A).isEmpty(), "a sender is not sent its own message");
        assertTrue(after.newestUnreadMessageFor(PROVIDER, "inst-unknown").isEmpty());
        assertEquals(1, after.operatorRequests().size());
        assertTrue(after.operatorRequests().getFirst().endsWith("CONDITION=lane_asks_operator"), after.operatorRequests().toString());
    }

    /**
     * Proves that the run observer says, for each connection, whether its own lane is still open.
     */
    @Test
    void theRunObserverSaysOfEachConnectionWhetherItsOwnLaneIsStillOpen() throws Exception {
        var observer = new EventLogObserver(projectService.locate(projectRoot));
        assertTrue(observer.observe().holdsOpenLane(PROVIDER, A));
        assertTrue(observer.observe().holdsOpenLane(PROVIDER, B));

        AgentResponse cancelled = new org.synesis.workspace.application.agent.completion.AgentTaskCancellationService()
                .cancelTask(new org.synesis.workspace.application.agent.completion.AgentTaskCancellationService.CancelTaskRequest(projectRoot, PROVIDER, A, "Not needed after all"));
        assertEquals(AgentStatus.COMPLETED, cancelled.status(), cancelled.toJson());

        AgentRunController.Observation after = observer.observe();
        assertFalse(after.holdsOpenLane(PROVIDER, A), "its own lane ended");
        assertTrue(after.hasOpenLane(PROVIDER), "the provider still has open lanes, which is no reason to resume the one whose lane ended");
        assertTrue(after.holdsOpenLane(PROVIDER, B), "another connection of the provider keeps its lane");
        assertFalse(after.holdsOpenLane(PROVIDER, "inst-unknown"), "a connection nobody used holds no lane");
        assertFalse(after.holdsOpenLane(PROVIDER, null));
    }

    /**
     * Proves that an open lane of an active participant that the controller did not start keeps the run going, and
     * that a suspended holder does not.
     */
    @Test
    void anOpenLaneOfAnActiveParticipantTheControllerDidNotStartKeepsTheRunGoingAndASuspendedHolderDoesNot() throws Exception {
        var observer = new EventLogObserver(projectService.locate(projectRoot));
        ProjectLocation location = projectService.locate(projectRoot);
        List<AgentRunController.Observation.Connection> onlyA = List.of(new AgentRunController.Observation.Connection(PROVIDER, A));
        List<AgentRunController.Observation.Connection> all = List.of(onlyA.getFirst(), new AgentRunController.Observation.Connection(PROVIDER, B), new AgentRunController.Observation.Connection(PROVIDER, C));

        assertTrue(observer.observe().foreignActiveLaneOpen(onlyA), "B and C hold open lanes and are not ours");
        assertFalse(observer.observe().foreignActiveLaneOpen(all), "every lane is ours");

        var intents = new WorkIntentService(store(), new IdentityBootstrap(location.profile().resolve("link")).loadOrCreate().identity());
        intents.suspend(laneOf(B).participant());
        intents.suspend(laneOf(C).participant());

        assertFalse(observer.observe().foreignActiveLaneOpen(onlyA), "a suspended holder will not progress, so nothing is waited for");
    }

    /**
     * Proves that the run observer sees another computer as connected only when it is a peer of the project and the
     * replication record says it is connected.
     */
    @Test
    void theRunObserverSeesAnotherComputerConnectedOnlyWhenItIsAPeerOfTheProjectAndTheReplicationSidesRecordSaysItIsConnected() throws Exception {
        ProjectLocation location = projectService.locate(projectRoot);
        var observer = new EventLogObserver(location);
        java.nio.file.Path record = location.coordinationDirectory().resolve(org.synesis.coordination.replication.LeaderReplication.MEMBERS_FILE);
        java.nio.file.Files.writeString(record, "sl1-stranger CONNECTED " + java.time.Instant.now() + "\n");
        assertFalse(observer.observe().otherComputerConnected(), "an unshared project has no other computer, whatever the record says");

        ReplicationSettings.leader(java.util.Set.of("sl1-member")).write(location.coordinationDirectory());
        assertFalse(observer.observe().otherComputerConnected(), "a node that is not a member counts for nothing");
        java.time.Instant connected = java.time.Instant.now();
        java.nio.file.Files.writeString(record, "sl1-member CONNECTED " + connected + "\n");
        assertTrue(observer.observe().otherComputerConnected());
        assertEquals(connected.toEpochMilli(), observer.observe().otherComputerConnectedSince().orElseThrow(), "when the member's connection began, from the record");
        // A session Link still holds open behind a silent path is recorded not connected, and the run stops waiting for it.
        java.nio.file.Files.writeString(record, "sl1-member DISCONNECTED " + java.time.Instant.now() + "\n");
        assertFalse(observer.observe().otherComputerConnected(), "the member's exchange went unanswered");
        assertTrue(observer.observe().otherComputerConnectedSince().isEmpty(), "a computer that is away has no connection to resume anyone for");

        ReplicationSettings.member("sl1-stranger").write(location.coordinationDirectory());
        java.nio.file.Files.writeString(record, "sl1-stranger CONNECTED " + java.time.Instant.now() + "\n");
        assertTrue(observer.observe().otherComputerConnected(), "a member sees its leader");

        java.nio.file.Files.writeString(location.coordinationDirectory().resolve("replication.properties"), "role=neither\n");
        assertFalse(observer.observe().otherComputerConnected(), "an unreadable role file only stops the waiting; it does not end the run");
    }

    /**
     * Proves that the run observer knows another computer from the project settings, whether it is connected or away.
     */
    @Test
    void theRunObserverKnowsAnotherComputerFromTheProjectSettingsWhetherItIsConnectedOrAway() throws Exception {
        ProjectLocation location = projectService.locate(projectRoot);
        var observer = new EventLogObserver(location);
        assertFalse(observer.observe().otherComputerKnown(), "an unshared project has no other computer");

        ReplicationSettings.leader(java.util.Set.of("sl1-member")).write(location.coordinationDirectory());
        assertTrue(observer.observe().otherComputerKnown(), "a member that never connected is still known");
        assertFalse(observer.observe().otherComputerConnected());

        ReplicationSettings.member("sl1-leader").write(location.coordinationDirectory());
        assertTrue(observer.observe().otherComputerKnown(), "a member knows its leader");

        java.nio.file.Files.writeString(location.coordinationDirectory().resolve("replication.properties"), "role=neither\n");
        assertFalse(observer.observe().otherComputerKnown(), "unreadable settings fail closed to a run that does not wait");
    }

    /**
     * Proves that a suspended holder still holds its open lane and that a lane continued by another session is no
     * longer its own.
     */
    @Test
    void aSuspendedHolderStillHoldsItsOpenLaneAndALaneContinuedByAnotherSessionIsNoLongerItsOwn() throws Exception {
        var observer = new EventLogObserver(projectService.locate(projectRoot));
        ProjectLocation location = projectService.locate(projectRoot);
        WorkIntent claim = laneOf(A);
        RecoverySnapshotService.Snapshot snapshot = new RecoverySnapshotService().materialize(location, bindingService.find(location, PROVIDER, A).orElseThrow().sessionId());
        var intents = new WorkIntentService(store(), new IdentityBootstrap(location.profile().resolve("link")).loadOrCreate().identity());
        intents.suspend(claim.participant());
        intents.holdRecovery(claim.participant(), snapshot.root().toString() + "#" + snapshot.contentHash());

        assertTrue(observer.observe().holdsOpenLane(PROVIDER, A), "a suspended holder's lane is still open under its connection");

        var successor = "inst-4";
        session(successor);
        new WorkspaceCollaborationService().continueLane(projectRoot, PROVIDER, successor, null, claim.intentId(), claim.version());

        AgentRunController.Observation after = observer.observe();
        assertFalse(after.holdsOpenLane(PROVIDER, A), "another session continued it");
        assertTrue(after.holdsOpenLane(PROVIDER, successor));
    }

    /**
     * Proves that a message the lane already acknowledged wakes nobody.
     */
    @Test
    void aMessageTheLaneAlreadyAcknowledgedWakesNobody() throws Exception {
        var observer = new EventLogObserver(projectService.locate(projectRoot));
        send(A, List.of("src/B.java", "src/C.java"), "one");
        assertTrue(observer.observe().newestUnreadMessageFor(PROVIDER, B).isPresent());

        ConversationService.Unread handed = unread(B);
        assertTrue(observer.observe().newestUnreadMessageFor(PROVIDER, B).isPresent(), "handed but not yet acknowledged is still unread");
        unread(B, handed.cursor());

        assertTrue(observer.observe().newestUnreadMessageFor(PROVIDER, B).isEmpty());
        assertTrue(observer.observe().newestUnreadMessageFor(PROVIDER, C).isPresent(), "another lane's mark is its own");
    }

    /**
     * Proves that raising an operator request and the operator closing it are not progress.
     */
    @Test
    void aLaneRaisingAnOperatorRequestAndTheOperatorClosingItAreNotProgress() throws Exception {
        var observer = new EventLogObserver(projectService.locate(projectRoot));
        long beforeAsking = observer.observe().headSequence();

        String request = (String) result(send(A, List.of("operator"), "Which license?")).get("operatorRequest");
        AgentRunController.Observation asked = observer.observe();
        assertFalse(asked.progressedSince(beforeAsking));

        assertEquals(Optional.empty(), conversations.closeOperatorRequest(projectService.locate(projectRoot), request, "answered by phone"));
        assertFalse(observer.observe().progressedSince(asked.headSequence()), "closing it resumes nobody");
        assertFalse(observer.observe().progressedSince(beforeAsking));
    }

    /**
     * Proves that an operator request raised by Synesis counts as progress.
     */
    @Test
    void anOperatorRequestSynesisRaisedIsProgress() throws Exception {
        var observer = new EventLogObserver(projectService.locate(projectRoot));
        long before = observer.observe().headSequence();
        var identity = projectService.locate(projectRoot).loadOrCreateIdentity();
        var synesis = OperatorRequest.raised("opr_synesis000000001", OperatorRequest.BOUND_CONSUMER_ABSENT, "a consumer is absent", "");
        store().append(UUID.randomUUID(), PredictionEventType.OPERATOR_REQUEST_RAISED, identity.nodeId(), synesis.encodeRaised(), identity);

        assertTrue(observer.observe().progressedSince(before));
    }

    /**
     * Proves that a lane that has ended is still named as it was in what it said.
     */
    @Test
    void aLaneThatHasEndedIsStillNamedAsItWasInWhatItSaid() throws Exception {
        String speaker = handle(A);
        UUID lineage = lineage(A);
        List<String> claims = laneOf(A).selectors().stream().map(ResourceSelector::value).toList();
        conversationOf(send(A, List.of(handle(B)), "The store keeps one file per project."));

        AgentResponse cancelled = new org.synesis.workspace.application.agent.completion.AgentTaskCancellationService()
                .cancelTask(new org.synesis.workspace.application.agent.completion.AgentTaskCancellationService.CancelTaskRequest(projectRoot, PROVIDER, A, "Not needed after all"));
        assertEquals(AgentStatus.COMPLETED, cancelled.status(), cancelled.toJson());

        // Whoever reads the conversation afterwards has to be able to tell who said what.
        Map<String, Object> ended = ConversationService.memberMap(store().collaborationProjection(), lineage);
        assertEquals(speaker, ended.get("participant"));
        assertEquals(claims, ended.get("claims"));
        assertEquals("ended", ended.get("lane"));
        assertFalse(ConversationService.memberMap(store().collaborationProjection(), lineage(B)).containsKey("lane"), "an open lane is not marked as ended");
        assertEquals(Map.of("lane", "ended"), ConversationService.memberMap(store().collaborationProjection(), UUID.randomUUID()), "a lineage no lane ever had says only that");
    }

    /**
     * Proves that a message and its delivery mark do not make a no-change finish stale.
     */
    @Test
    void aMessageAndItsDeliveryMarkDoNotMakeANoChangeFinishStale() throws Exception {
        claim("inst-4", "src/D.java", NO_CHANGE);
        Map<String, Object> arguments = projectedNoChangeFinish("inst-4");

        send(A, List.of("src/B.java"), "question");
        unread(B, unread(B).cursor());
        assertEquals(1, deliveryMarks());

        AgentResponse finished = finishNoChange("inst-4", arguments);

        assertEquals(AgentStatus.COMPLETED, finished.status(), finished.toJson());
        assertFalse(finished.toJson().toLowerCase().contains("evidence_stale"), finished.toJson());
    }

    /**
     * Proves that a lane's own poll before its no-change finish does not make it stale.
     */
    @Test
    void aLanesOwnPollBeforeItsNoChangeFinishDoesNotMakeItStale() throws Exception {
        claim("inst-4", "src/D.java", NO_CHANGE);
        send(A, List.of("src/D.java"), "ping");
        ConversationService.Unread handed = unread("inst-4");
        assertEquals(List.of("ping"), texts(handed));
        Map<String, Object> arguments = projectedNoChangeFinish("inst-4");

        unread("inst-4", handed.cursor());
        assertEquals(1, deliveryMarks(), "the poll appended the lane's own mark");

        AgentResponse finished = finishNoChange("inst-4", arguments);

        assertEquals(AgentStatus.COMPLETED, finished.status(), finished.toJson());
        assertFalse(finished.toJson().toLowerCase().contains("evidence_stale"), finished.toJson());
    }

    /**
     * Proves that a lane that finished without a change is still named as it was in what it said.
     */
    @Test
    void aLaneThatFinishedWithNoChangeIsStillNamedAsItWasInWhatItSaid() throws Exception {
        WorkIntent lane = claim("inst-4", "src/D.java", NO_CHANGE);
        send("inst-4", List.of("src/A.java"), "nothing to change here");
        AgentResponse finished = finishNoChange("inst-4", projectedNoChangeFinish("inst-4"));
        assertEquals(AgentStatus.COMPLETED, finished.status(), finished.toJson());

        Map<String, Object> ended = ConversationService.memberMap(store().collaborationProjection(), lane.authorityLineageId());

        assertEquals(lane.participant(), ended.get("participant"));
        assertEquals(List.of("src/D.java"), ended.get("claims"));
        assertEquals("ended", ended.get("lane"));
    }

    /**
     * Proves that a cursor reached in another lane does not mark this lane's older messages delivered.
     */
    @Test
    void aCursorReachedInAnotherLaneDoesNotMarkThisLanesOlderMessagesDelivered() throws Exception {
        send(B, List.of("src/A.java"), "older, for A");
        send(A, List.of("src/B.java"), "newer, for B");
        ConversationService.Cursor elsewhere = unread(B).cursor();
        assertEquals(lineage(B), elsewhere.lineageId());
        assertEquals(store().conversationProjection().messages().getLast().sequence(), elsewhere.through());

        ConversationService.Unread own = unread(A, elsewhere);

        assertEquals(List.of("older, for A"), texts(own), "a position reached in lane B says nothing of lane A");
        assertEquals(lineage(A), own.cursor().lineageId());
        assertEquals(0, deliveryMarks());
        assertEquals(1, store().conversationProjection().unread(lineage(A)).size());
    }

    /**
     * Proves that more than fifteen other lanes in one address are refused as too many.
     */
    @Test
    void moreThanFifteenOtherLanesInOneAddressAreRefusedAsTooMany() throws Exception {
        List<String> others = new java.util.ArrayList<>(List.of("src/B.java", "src/C.java"));
        for (int number = 1; number <= 14; number++) {
            claim("inst-" + (10 + number), "src/Extra" + number + ".java");
            others.add("src/Extra" + number + ".java");
        }

        assertEquals(AgentStatus.COMPLETED, send(A, others.subList(0, 15), "fifteen others and the caller are sixteen").status());
        AgentResponse tooMany = send(A, others, "sixteen others");

        assertEquals(AgentStatus.BLOCKED, tooMany.status(), tooMany.toJson());
        assertEquals("CONVERSATION_HAS_TOO_MANY_MEMBERS", result(tooMany).get("reason"), tooMany.toJson());
        assertEquals(1, store().conversationProjection().messages().size());
    }

    /**
     * Proves that a session without an open lane is refused and handed nothing.
     */
    @Test
    void aSessionWithoutAnOpenLaneIsRefusedAndHandedNothing() throws Exception {
        session("inst-5");

        AgentResponse refused = send("inst-5", List.of("src/B.java"), "hello");

        assertEquals(AgentStatus.BLOCKED, refused.status(), refused.toJson());
        assertEquals(AgentReason.COORDINATION_INTENT_REQUIRED, refused.reason());
        assertTrue(unread("inst-5").messages().isEmpty());
        assertTrue(conversations.history(projectRoot, PROVIDER, "inst-5").isEmpty());
    }

    // endregion

    // region Helpers

    /**
     * Returns the result of {@code response} as a map.
     */
    private static Map<String, Object> result(AgentResponse response) {
        return (Map<String, Object>) response.result();
    }

    /**
     * Opens the session of {@code instance} and verifies the trust of its worktree.
     */
    private void session(String instance) throws Exception {
        ProjectLocation location = projectService.locate(projectRoot);
        new AgentSessionService().ensureSession(new SessionResolutionRequest(projectRoot, PROVIDER, instance, null, false));
        var binding = bindingService.find(location, PROVIDER, instance).orElseThrow();
        bindingService.verifyWorkspaceTrust(location, PROVIDER, binding.sessionId(), Path.of(binding.worktreePath()));
    }

    /**
     * Announces a lane for {@code instance} on {@code file} with a default acceptance.
     */
    private WorkIntent claim(String instance, String file) throws Exception {
        return claim(instance, file, "Passes its tests");
    }

    /**
     * Announces a lane for {@code instance} on {@code file} with {@code acceptance}, in the work group of the first
     * claim.
     */
    private WorkIntent claim(String instance, String file, String acceptance) throws Exception {
        session(instance);
        var collaboration = new WorkspaceCollaborationService();
        var claimed = workGroup == null
                ? collaboration.announce(projectRoot, PROVIDER, instance, "Build " + file, acceptance, List.of(ResourceSelector.pathExact(file)))
                : collaboration.announce(projectRoot, PROVIDER, instance, "Build " + file, acceptance, List.of(ResourceSelector.pathExact(file)), workGroup);
        workGroup = claimed.intent().workGroupId();
        return claimed.intent();
    }

    /**
     * Opens the project's coordination store.
     */
    private PredictionEventStore store() throws Exception {
        ProjectLocation location = projectService.locate(projectRoot);
        return new PredictionEventStore(location.root().resolve(".synesis/coordination"), location.projectId());
    }

    /**
     * Returns the participant handle of {@code instance}.
     */
    private String handle(String instance) throws Exception {
        return WorkspaceCollaborationService.participantHandle(bindingService.find(projectService.locate(projectRoot), PROVIDER, instance).orElseThrow().sessionId());
    }

    /**
     * Returns the open lane of {@code instance}.
     */
    private WorkIntent laneOf(String instance) throws Exception {
        String handle = handle(instance);
        return store().collaborationProjection().activeIntents().stream().filter(intent -> intent.participant().equals(handle)).findFirst().orElseThrow();
    }

    /**
     * Returns the authority lineage of the lane of {@code instance}.
     */
    private UUID lineage(String instance) throws Exception {
        return laneOf(instance).authorityLineageId();
    }

    /**
     * Returns the open operator requests that a lane raised.
     */
    private List<OperatorRequest> laneRequests() throws Exception {
        return store().operatorRequestProjection().open().stream().filter(request -> request.condition().equals(OperatorRequest.LANE_ASKS_OPERATOR)).toList();
    }

    /**
     * Sends {@code text} from {@code from} to the members {@code to} and returns the response.
     */
    private AgentResponse send(String from, List<String> to, String text) {
        return conversations.send(new ConversationService.SendRequest(projectRoot, PROVIDER, from, to, null, text, ConversationService.Cursor.START));
    }

    /**
     * Sends {@code text} from {@code from} to the operator.
     */
    private AgentResponse sendNote(String from, String text) {
        return conversations.send(new ConversationService.SendRequest(projectRoot, PROVIDER, from, List.of("operator"), null, text, ConversationService.Cursor.START, false));
    }

    /**
     * Sends {@code text} from {@code from} into an existing conversation.
     */
    private AgentResponse sendTo(String from, UUID conversation, String text) {
        return conversations.send(new ConversationService.SendRequest(projectRoot, PROVIDER, from, List.of(), conversation, text, ConversationService.Cursor.START));
    }

    /**
     * Asserts that {@code sent} completed and returns the conversation it names.
     */
    private UUID conversationOf(AgentResponse sent) {
        assertEquals(AgentStatus.COMPLETED, sent.status(), sent.toJson());
        return UUID.fromString((String) result(sent).get("conversation"));
    }

    /**
     * Reads the unread messages of {@code instance} from the start.
     */
    private ConversationService.Unread unread(String instance) {
        return unread(instance, ConversationService.Cursor.START);
    }

    /**
     * Reads the unread messages of {@code instance} from the cursor {@code handed}.
     */
    private ConversationService.Unread unread(String instance, ConversationService.Cursor handed) {
        return conversations.unread(projectRoot, PROVIDER, instance, handed);
    }

    /**
     * Counts the delivery marks in the event log.
     */
    private long deliveryMarks() throws Exception {
        return store().events().stream().filter(event -> event.type() == PredictionEventType.CONVERSATION_MESSAGES_DELIVERED).count();
    }

    /**
     * Returns the texts of the messages in {@code unread}.
     */
    private static List<Object> texts(ConversationService.Unread unread) {
        return unread.messages().stream().map(message -> message.get("text")).toList();
    }

    /** The finish a lane with no changes is shown, as the typed arguments of {@code finish_lane}. */
    private Map<String, Object> projectedNoChangeFinish(String instance) {
        AgentResponse projection = nextActionService.getNextAction(new NextActionRequest(projectRoot, PROVIDER, instance, true));
        Map<String, Object> workflow = (Map<String, Object>) result(projection).get("workflow");
        assertEquals("finish_lane", workflow.get("recommendedTool"), projection.toJson());
        return (Map<String, Object>) workflow.get("arguments");
    }

    /**
     * Finishes the lane of {@code instance} with no change, using the projected finish arguments.
     */
    private AgentResponse finishNoChange(String instance, Map<String, Object> arguments) {
        return new AgentTaskCompletionService().completeTask(new CompleteTaskRequest(projectRoot, PROVIDER, instance, (String) arguments.get("summary"), CompletionOutcome.NO_CHANGE,
                UUID.fromString((String) arguments.get("intentId")), UUID.fromString((String) arguments.get("workGroupId")), ((Number) arguments.get("claimEpoch")).longValue(),
                ((Number) arguments.get("workGroupVersion")).longValue(), ((Number) arguments.get("expectedRevision")).longValue(), (String) arguments.get("participant"), false));
    }

    /**
     * Returns what the next-action service tells {@code instance}: status, reason, next action and action id.
     */
    private List<Object> view(String instance) {
        AgentResponse response = nextActionService.getNextAction(new NextActionRequest(projectRoot, PROVIDER, instance));
        Object actionId = Optional.ofNullable(result(response)).map(map -> map.get("workflow")).map(workflow -> ((Map<String, Object>) workflow).get("actionId")).orElse(null);
        return java.util.Arrays.asList(response.status(), response.reason(), response.nextAction(), actionId);
    }

    // endregion
}
