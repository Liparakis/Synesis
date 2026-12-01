package org.synesis.workspace.lifecycle.codex;

import org.synesis.workspace.lifecycle.codex.state.CodexLifecycleStateStore;

import org.synesis.workspace.lifecycle.codex.protocol.LifecycleControlRequestEnvelope;

import org.synesis.workspace.lifecycle.codex.protocol.LifecycleControlResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;

import org.synesis.coordination.domain.capability.CapabilityContract;
import org.synesis.coordination.domain.capability.CapabilityLifecycleState;
import org.synesis.coordination.domain.capability.CapabilityRequestRecord;
import org.synesis.coordination.domain.capability.SecureRandomCapabilityRequestHandleGenerator;
import org.synesis.coordination.domain.collaboration.CoordinationRequest;
import org.synesis.coordination.domain.collaboration.ResourceSelector;

import org.synesis.workspace.application.agent.session.AgentSessionContext;
import org.synesis.workspace.application.agent.session.AgentSessionService;
import org.synesis.workspace.application.agent.session.SessionResolutionRequest;
import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.test.ProviderTestSupport;
import org.synesis.workspace.test.TestGit;

/**
 * Tests exact dormant-participant wake admission and duplicate suppression.
 */
class CodexWakeAdmissionServiceTest {

    // region Constants

    /**
     * Provider name of the bindings and checkpoints under test.
     */
    private static final String PROVIDER = "codex";

    /**
     * Session id of the hand-built dormant binding.
     */
    private static final String SESSION_ID = "session-1";

    /**
     * Project id of the hand-built dormant binding.
     */
    private static final String PROJECT_ID = "project-1";

    /**
     * Thread id of the hand-built checkpoint.
     */
    private static final String THREAD_ID = "thread-1";

    /**
     * Turn id of the hand-built checkpoint.
     */
    private static final String TURN_ID = "turn-1";

    // endregion

    // region Fields

    /**
     * Temporary directory holding the project and the wake admission ledger.
     */
    @TempDir
    Path temp;

    // endregion

    // region Tests

    /**
     * Proves a dormant binding with a live attachment is admitted as a NOTIFY carrying its exact authority, thread and turn, and the admission key is recorded.
     */
    @Test
    void liveAttachmentUsesNotifyWithExactAuthorityAndThread() throws Exception {
        var dispatcher = new FakeDispatcher(true);
        var admissions = new MemoryAdmissionStore();
        var service = new CodexWakeAdmissionService(dispatcher, admissions);
        CodexWakeAdmissionService.WakeResult result = service.admit(candidate("request-1"));

        assertEquals(CodexWakeAdmissionService.Outcome.DISPATCHED, result.outcome());
        assertEquals(LifecycleControlRequestEnvelope.Operation.NOTIFY, result.operation());
        LifecycleControlRequestEnvelope request = dispatcher.requests.getFirst();
        assertEquals(THREAD_ID, request.expectedThreadId());
        assertEquals(TURN_ID, request.expectedTurnId());
        assertEquals(PROJECT_ID, request.authority().projectId());
        assertEquals(SESSION_ID, request.authority().bindingSessionId());
        assertEquals(WorkspaceCollaborationService.participantHandle(SESSION_ID), request.authority().participant());
        assertTrue(request.continuation());
        assertTrue(request.input().contains("get_next_action"));
        assertEquals(Set.of(result.admissionKey()), admissions.keys);
    }

    /**
     * Proves a dormant binding with no live attachment is admitted as a RESUME of the same thread and turn.
     */
    @Test
    void deadAttachmentUsesResumeAndPreservesExactThread() throws Exception {
        var dispatcher = new FakeDispatcher(false);
        var service = new CodexWakeAdmissionService(dispatcher, new MemoryAdmissionStore());

        CodexWakeAdmissionService.WakeResult result = service.admit(candidate("request-2"));

        assertEquals(CodexWakeAdmissionService.Outcome.DISPATCHED, result.outcome());
        assertEquals(LifecycleControlRequestEnvelope.Operation.RESUME, result.operation());
        assertEquals(THREAD_ID, dispatcher.requests.getFirst().expectedThreadId());
        assertEquals(TURN_ID, dispatcher.requests.getFirst().expectedTurnId());
    }

    /**
     * Proves a durable request from a peer lane makes a scan dispatch a RESUME for the addressed dormant binding only, not for the peer.
     */
    @Test
    void durablePeerRequestSelectsOnlyTheExactDormantBinding() throws Exception {
        var project = Files.createDirectories(temp.resolve("project"));
        TestGit.run(project, "init");
        TestGit.run(project, "config", "user.name", "Wake Test");
        TestGit.run(project, "config", "user.email", "wake@example.test");
        Files.writeString(project.resolve("README.md"), "wake fixture\n");
        TestGit.run(project, "add", ".");
        TestGit.run(project, "commit", "-m", "fixture");
        ProjectLocation location = new ProjectApplicationService().init(project).location();
        ProviderTestSupport.install(location, PROVIDER);

        var sessionService = new AgentSessionService();
        AgentSessionContext dormant = sessionService.resolveSessionContext(new SessionResolutionRequest(project, PROVIDER, "wake-dormant", null, false));
        AgentSessionContext peer = sessionService.resolveSessionContext(new SessionResolutionRequest(project, PROVIDER, "wake-peer", null, false));
        var bindingService = new ProviderSessionBindingService();
        bindingService.verifyWorkspaceTrust(location, PROVIDER, dormant.sessionId(), dormant.worktreePath());
        bindingService.verifyWorkspaceTrust(location, PROVIDER, peer.sessionId(), peer.worktreePath());
        ProviderSessionBindingService.Binding dormantBinding = bindingService.list(location, PROVIDER).stream().filter(binding -> binding.sessionId().equals(dormant.sessionId())).findFirst().orElseThrow();
        ProviderSessionBindingService.Binding peerBinding = bindingService.list(location, PROVIDER).stream().filter(binding -> binding.sessionId().equals(peer.sessionId())).findFirst().orElseThrow();

        var collaboration = new WorkspaceCollaborationService();
        var dormantIntent = collaboration.announce(project, PROVIDER, "wake-dormant", "dormant lane", "wake acceptance", List.of(ResourceSelector.pathExact("README.md")));
        collaboration.announce(project, PROVIDER, "wake-peer", "peer lane", "peer acceptance", List.of(ResourceSelector.pathExact("peer.txt")));
        collaboration.request(project, PROVIDER, "wake-peer", dormantIntent.intent().intentId(), CoordinationRequest.Kind.CONTRACT, "peer durable state changed");

        var stateStore = new CodexLifecycleStateStore(CodexWakeAdmissionService.runtimeRoot(location).resolve("bindings"));
        stateStore.write(new CodexLifecycleStateStore.Checkpoint(dormantBinding.sessionId(),
                location.projectId().toString(),
                PROVIDER,
                12L,
                CodexLifecycleStateStore.State.COMPLETED,
                "host-fixture",
                4L,
                5L,
                123L,
                6L,
                "codex.exe",
                "codex.exe --app-server",
                "thread-dormant",
                "turn-old",
                null,
                true,
                System.currentTimeMillis()));

        var dispatcher = new FakeDispatcher(false);
        var service = new CodexWakeAdmissionService(dispatcher, new MemoryAdmissionStore());
        List<CodexWakeAdmissionService.WakeResult> results = service.scan(project);

        assertEquals(1, results.size());
        assertEquals(CodexWakeAdmissionService.Outcome.DISPATCHED, results.getFirst().outcome());
        assertEquals(LifecycleControlRequestEnvelope.Operation.RESUME, results.getFirst().operation());
        LifecycleControlRequestEnvelope request = dispatcher.requests.getFirst();
        assertEquals(location.projectId().toString(), request.authority().projectId());
        assertEquals(dormantBinding.sessionId(), request.authority().bindingSessionId());
        assertEquals(WorkspaceCollaborationService.participantHandle(dormantBinding.sessionId()), request.authority().participant());
        assertEquals("thread-dormant", request.expectedThreadId());
        assertEquals("turn-old", request.expectedTurnId());
        assertTrue(request.input().contains("get_next_action"));
        assertFalse(peerBinding.sessionId().equals(request.authority().bindingSessionId()));
    }

    /**
     * Proves the file ledger at its 2048-entry bound refuses a new key rather than evicting an old one.
     */
    @Test
    void fileLedgerFailsClosedAtBoundInsteadOfEvictingExactIdentity() throws Exception {
        var file = temp.resolve("wake-admissions.json");
        List<String> entries = java.util.stream.IntStream.range(0, 2_048).mapToObj(index -> "key-" + index).toList();
        Files.writeString(file, org.synesis.workspace.infrastructure.json.ProviderJson.write(java.util.Map.of("entries", entries)));

        var store = new CodexWakeAdmissionService.FileAdmissionStore(file);

        assertTrue(store.contains("key-2047"));
        IOException failure = assertThrows(IOException.class, () -> store.record("key-new"));
        assertTrue(failure.getMessage().contains("exceeds bound"));
        assertFalse(store.contains("key-new"));
    }

    /**
     * Proves a repeated action is skipped as already admitted and a binding whose state is running is rejected as not dormant.
     */
    @Test
    void sameActionIsAdmittedOnceAndNonDormantStateIsRejected() throws Exception {
        var dispatcher = new FakeDispatcher(true);
        var admissions = new MemoryAdmissionStore();
        var service = new CodexWakeAdmissionService(dispatcher, admissions);

        CodexWakeAdmissionService.WakeResult first = service.admit(candidate("request-3"));
        CodexWakeAdmissionService.WakeResult duplicate = service.admit(candidate("request-3"));
        CodexWakeAdmissionService.WakeResult running = service.admit(candidate("request-4", CodexLifecycleStateStore.State.RUNNING));

        assertEquals(CodexWakeAdmissionService.Outcome.DISPATCHED, first.outcome());
        assertEquals(CodexWakeAdmissionService.Outcome.SKIPPED_ALREADY_ADMITTED, duplicate.outcome());
        assertEquals(CodexWakeAdmissionService.Outcome.NOT_DORMANT, running.outcome());
        assertEquals(1, dispatcher.requests.size());
    }

    /**
     * Proves an available capability request addresses only the requesting binding, and none addresses a binding of another supervisor or a request still awaiting its owner.
     */
    @Test
    void capabilityPublicationTargetsOnlyTheExactRequesterBinding() {
        CodexWakeAdmissionService.DormantBinding dormant = candidate("request-capability");
        ProviderSessionBindingService.Binding binding = dormant.binding();
        var contract = new CapabilityContract("inputs", "output", List.of("behavior"), List.of("acceptance"));
        var available = new CapabilityRequestRecord(new SecureRandomCapabilityRequestHandleGenerator().generate(),
                "tasktracker.domain.persistence",
                "node-1",
                "supervisor-1",
                "worker-1",
                "owner-node",
                "",
                "",
                UUID.randomUUID(),
                contract,
                CapabilityLifecycleState.IMPLEMENTATION_AVAILABLE,
                null,
                1L,
                2L);

        String participant = WorkspaceCollaborationService.participantHandle(binding.sessionId());
        CodexWakeAdmissionService.ActionableItem action = CodexWakeAdmissionService.capabilityAction(available, binding, participant);

        assertEquals("capability-request:" + available.handle().value(), action.key());
        assertEquals(participant, action.participant());
        assertEquals(null, CodexWakeAdmissionService.capabilityAction(available.withUpdate(CapabilityLifecycleState.AWAITING_OWNER, null, null, 3L), binding, participant));
        var otherBinding = new ProviderSessionBindingService.Binding(binding.schemaVersion(),
                binding.sessionId(),
                binding.projectId(),
                binding.nodeId(),
                binding.provider(),
                binding.providerInstanceFingerprint(),
                "other-supervisor",
                binding.workerId(),
                binding.worktreeId(),
                binding.worktreePath(),
                binding.controlCheckoutPath(),
                binding.branch(),
                binding.baseCommit(),
                binding.gitCommonDir(),
                binding.creationState(),
                binding.verificationState(),
                binding.lastSeenState(),
                binding.status(),
                binding.createdAtEpochMillis(),
                binding.lastSeenEpochMillis(),
                binding.lastVerifiedProjectSequence(),
                binding.providerTrustState(),
                binding.bindingVersion(),
                binding.completedAt());
        assertEquals(null, CodexWakeAdmissionService.capabilityAction(available, otherBinding, participant));
    }

    // endregion

    // region Helpers

    /**
     * Builds a dormant binding that completed its last turn, carrying an actionable item with the key.
     */
    private static CodexWakeAdmissionService.DormantBinding candidate(String actionKey) {
        return candidate(actionKey, CodexLifecycleStateStore.State.COMPLETED);
    }

    /**
     * Builds a dormant binding whose checkpoint is in the given state, carrying an actionable item with the key.
     */
    private static CodexWakeAdmissionService.DormantBinding candidate(String actionKey, CodexLifecycleStateStore.State state) {
        var binding = new ProviderSessionBindingService.Binding(2,
                SESSION_ID,
                PROJECT_ID,
                "node-1",
                PROVIDER,
                "fingerprint-1",
                "supervisor-1",
                "worker-1",
                "worktree-1",
                "C:/worktree-1",
                "C:/project-1",
                "synesis/codex/session-1",
                "0123456789012345678901234567890123456789",
                "C:/git",
                "ALLOCATED",
                "VERIFIED",
                "WORKTREE_VERIFIED",
                "BOUND",
                1L,
                2L,
                3L,
                "VERIFIED",
                1,
                null);
        var checkpoint = new CodexLifecycleStateStore.Checkpoint(SESSION_ID,
                PROJECT_ID,
                PROVIDER,
                7L,
                state,
                "host-1",
                2L,
                3L,
                42L,
                4L,
                "codex.exe",
                "codex.exe --app-server",
                THREAD_ID,
                TURN_ID,
                null,
                true,
                8L);
        String participant = WorkspaceCollaborationService.participantHandle(binding.sessionId());
        return new CodexWakeAdmissionService.DormantBinding(binding, checkpoint, "intent-1", 4L, new CodexWakeAdmissionService.ActionableItem(actionKey, participant));
    }

    // endregion

    // region Types

    /**
     * Records the lifecycle requests it receives and reports a fixed attachment liveness.
     */
    private static final class FakeDispatcher implements CodexWakeAdmissionService.LifecycleDispatcher {

        /**
         * Whether the attachment reports itself alive.
         */
        private final boolean live;

        /**
         * Lifecycle requests dispatched, in order.
         */
        private final List<LifecycleControlRequestEnvelope> requests = new ArrayList<>();

        /**
         * Creates a dispatcher whose attachments all report the given liveness.
         */
        private FakeDispatcher(boolean live) {
            this.live = live;
        }

@Override
        public String hostInstanceId() {
            return "host-1";
        }

@Override
        public boolean attachmentAlive(String bindingSessionId) {
            return live;
        }

@Override
        public LifecycleControlResponse dispatch(LifecycleControlRequestEnvelope request) {
            requests.add(request);
            return new LifecycleControlResponse(true, "continued", "RUNNING", 8L, request.expectedThreadId(), "turn-2", java.util.Map.of());
        }
    }

    /**
     * Holds admission keys in memory instead of a file.
     */
    private static final class MemoryAdmissionStore implements CodexWakeAdmissionService.AdmissionStore {

        /**
         * Admission keys recorded so far.
         */
        private final Set<String> keys = new HashSet<>();

@Override
        public boolean contains(String key) {
            return keys.contains(key);
        }

@Override
        public void record(String key) {
            keys.add(key);
        }
    }

    // endregion
}
