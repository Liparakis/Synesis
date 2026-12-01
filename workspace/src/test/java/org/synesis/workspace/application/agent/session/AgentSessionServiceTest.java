package org.synesis.workspace.application.agent.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.synesis.coordination.application.WorkIntentService;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.persistence.PredictionEventStore;

import org.synesis.link.identity.IdentityBootstrap;

import org.synesis.workspace.agent.AgentNextAction;
import org.synesis.workspace.agent.AgentReason;
import org.synesis.workspace.agent.AgentResponse;
import org.synesis.workspace.agent.AgentStatus;
import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.provider.ProviderApplicationService;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.application.workspace.WorkspaceReadinessService;

/**
 * Exercises agent-session binding, renewal, and authority checks.
 */
class AgentSessionServiceTest {

    // region Fields

    /**
     * The session service under test.
     */
    private AgentSessionService sessionService;

    /**
     * The Git project root with a provider installed.
     */
    private Path tempRoot;

    /**
     * The launcher property before the test, restored afterwards.
     */
    private String previousLauncher;

    /**
     * The MCP launcher property before the test, restored afterwards.
     */
    private String previousMcpLauncher;

    // endregion

    // region Setup

    /**
     * Creates a Git project, initialises it, installs the Codex integration, and sets the launcher properties.
     */
    @BeforeEach
    void setUp() throws Exception {
        tempRoot = Files.createTempDirectory("synesis-session-test-");
        git(tempRoot, "init");
        git(tempRoot, "config", "user.name", "Test User");
        git(tempRoot, "config", "user.email", "test@example.com");
        Files.writeString(tempRoot.resolve("README.md"), "# Test Repo\n");
        git(tempRoot, "add", ".");
        git(tempRoot, "commit", "-m", "Initial commit");

        var projectService = new ProjectApplicationService();
        projectService.init(tempRoot);
        previousLauncher = System.getProperty("synesis.launcher");
        previousMcpLauncher = System.getProperty("synesis.mcp.launcher");
        System.setProperty("synesis.launcher", Files.createTempFile("synesis-test-launcher-", ".bat").toString());
        System.setProperty("synesis.mcp.launcher", Files.createTempFile("synesis-test-mcp-", ".exe").toString());
        var providerService = new ProviderApplicationService();
        var installed = providerService.install(projectService.locate(tempRoot), "codex");
        assertTrue(installed.values().containsKey("PROVIDER_INSTALL_RESULT"));
        sessionService = new AgentSessionService();
    }

    /**
     * Restores the launcher properties the test changed.
     */
    @org.junit.jupiter.api.AfterEach
    void restoreProviderLauncherProperties() {
        if (previousLauncher == null) {
            System.clearProperty("synesis.launcher");
        } else {
            System.setProperty("synesis.launcher", previousLauncher);
        }
        if (previousMcpLauncher == null) {
            System.clearProperty("synesis.mcp.launcher");
        } else {
            System.setProperty("synesis.mcp.launcher", previousMcpLauncher);
        }
    }

    // endregion

    // region Tests

    /**
     * A valid initialised project resolves to an isolated, verified session context with its identifiers.
     */
    @Test
    void testValidInitializedProjectResolvesSuccessfully() throws Exception {
        var request = new SessionResolutionRequest(tempRoot, "codex", "conn-instance-1", null, false);

        AgentSessionContext context = sessionService.resolveSessionContext(request);

        assertNotNull(context);
        assertNotNull(context.sessionId());
        assertNotNull(context.workerId());
        assertNotNull(context.supervisorId());
        assertNotNull(context.worktreePath());
        assertEquals("WORKSPACE_UNVERIFIED", context.providerTrustState());
        assertEquals("VERIFIED", context.binding().verificationState());
        assertTrue(context.isIsolatedWorkspace());
    }

    /**
     * The same connection instance resolves to the same session, worker, supervisor and worktree.
     */
    @Test
    void testSameConnectionInstanceResumesSameSession() throws Exception {
        var req1 = new SessionResolutionRequest(tempRoot, "codex", "conn-instance-same", null, false);
        var req2 = new SessionResolutionRequest(tempRoot, "codex", "conn-instance-same", null, false);

        AgentSessionContext ctx1 = sessionService.resolveSessionContext(req1);
        AgentSessionContext ctx2 = sessionService.resolveSessionContext(req2);

        assertEquals(ctx1.sessionId(), ctx2.sessionId());
        assertEquals(ctx1.workerId(), ctx2.workerId());
        assertEquals(ctx1.supervisorId(), ctx2.supervisorId());
        assertEquals(ctx1.worktreePath(), ctx2.worktreePath());
    }

    /**
     * A session with a lane and no changes recovers after the control base advances, keeping its worktree, while the
     * ordinary readiness check reports the advance.
     */
    @Test
    void activeNoChangeSessionRecoversAfterTheControlBaseAdvances() throws Exception {
        var connection = "read-only-after-control-advance";
        var location = new ProjectApplicationService().locate(tempRoot);
        var bindings = new ProviderSessionBindingService();
        var original = bindings.ensure(location, "codex", connection).binding();
        String participant = WorkspaceCollaborationService.participantHandle(original.sessionId());
        var identity = new IdentityBootstrap(location.profile().resolve("link")).loadOrCreate().identity();
        var store = new PredictionEventStore(location.root().resolve(".synesis/coordination"), location.projectId());
        var intent = new WorkIntent(UUID.randomUUID(),
                location.projectId(),
                participant,
                "codex",
                UUID.randomUUID(),
                "Review an immutable candidate",
                "No repository mutation is required for this responsibility",
                original.baseCommit(),
                List.of(ResourceSelector.pathExact("review_report.md")),
                1,
                UUID.randomUUID(),
                WorkIntent.Status.ANNOUNCED);
        assertTrue(new WorkIntentService(store, identity).announce(intent).acquired());

        Files.writeString(tempRoot.resolve("README.md"), "integrated sibling snapshot\n");
        git(tempRoot, "add", "README.md");
        git(tempRoot, "commit", "-m", "integrate sibling snapshot");

        var request = new SessionResolutionRequest(tempRoot, "codex", connection, null, false);
        AgentResponse ensured = sessionService.ensureSession(request);
        var recovered = sessionService.resolveSessionContext(request);
        var ordinary = new WorkspaceReadinessService(bindings).assess(location, "codex", connection);

        assertEquals(AgentStatus.READY, ensured.status());
        assertEquals(original.sessionId(), recovered.sessionId());
        assertEquals(Path.of(original.worktreePath()), recovered.worktreePath());
        assertEquals(original.baseCommit(), recovered.baseCommit());
        assertFalse(ordinary.ready());
        assertEquals("CONTROL_BASE_ADVANCED", ordinary.internalReason());
    }

    /**
     * Two connection instances get different sessions, workers and worktrees.
     */
    @Test
    void testTwoConnectionInstancesCreateDifferentSessionsWorkersAndWorktrees() throws Exception {
        var req1 = new SessionResolutionRequest(tempRoot, "codex", "conn-instance-A", null, false);
        var req2 = new SessionResolutionRequest(tempRoot, "codex", "conn-instance-B", null, false);

        AgentSessionContext ctx1 = sessionService.resolveSessionContext(req1);
        AgentSessionContext ctx2 = sessionService.resolveSessionContext(req2);

        assertNotEquals(ctx1.sessionId(), ctx2.sessionId());
        assertNotEquals(ctx1.workerId(), ctx2.workerId());
        assertNotEquals(ctx1.worktreePath(), ctx2.worktreePath());
    }

    /**
     * The same connection instance under Codex and Claude gets two distinct bindings.
     */
    @Test
    void testCodexAndClaudeBindingsRemainDistinct() throws Exception {
        new ProviderApplicationService().install(new ProjectApplicationService().locate(tempRoot), "claude");
        var codexReq = new SessionResolutionRequest(tempRoot, "codex", "conn-instance-shared-id", null, false);
        var agReq = new SessionResolutionRequest(tempRoot, "claude", "conn-instance-shared-id", null, false);

        AgentSessionContext codexCtx = sessionService.resolveSessionContext(codexReq);
        AgentSessionContext agCtx = sessionService.resolveSessionContext(agReq);

        assertNotEquals(codexCtx.sessionId(), agCtx.sessionId());
        assertEquals("codex", codexCtx.binding().provider());
        assertEquals("claude", agCtx.binding().provider());
    }

    /**
     * The answer to ensuring a session is short and contains no internal identifier or path.
     */
    @Test
    void testEnsureSessionOutputIsConciseAndContainsNoInternalIdsOrPaths() {
        var intent = new AgentTaskIntent("Implement feature", "Tests pass", List.of("catalog"), List.of());
        var req = new SessionResolutionRequest(tempRoot, "codex", "conn-instance-123", intent, false);

        AgentResponse response = sessionService.ensureSession(req);

        assertEquals(AgentStatus.READY, response.status());
        String json = response.toJson();

        assertTrue(json.contains("\"status\":\"ready\""));
        assertTrue(json.contains("\"workspace\":\"isolated\""));
        assertTrue(json.contains("\"pending\":0"));

        assertFalse(json.contains("sessionId"));
        assertFalse(json.contains("workerId"));
        assertFalse(json.contains("supervisorId"));
        assertFalse(json.contains("projectId"));
        assertFalse(json.contains("nodeId"));
        assertFalse(json.contains("worktreePath"));
        assertFalse(json.contains("conn-instance"));
        assertFalse(json.contains(tempRoot.toString()));
    }

    /**
     * A folder that is not an initialised project is answered with retry required and the workspace not ready.
     */
    @Test
    void testUninitializedProjectReturnsRetryRequiredResponse() throws Exception {
        Path uninit = Files.createTempDirectory("synesis-uninit-");
        var req = new SessionResolutionRequest(uninit, "codex", "conn-instance-1", null, false);

        AgentResponse response = sessionService.ensureSession(req);

        assertEquals(AgentStatus.RETRY_REQUIRED, response.status());
        assertEquals(AgentReason.WORKSPACE_NOT_READY, response.reason());
        assertEquals(AgentNextAction.ENSURE_SESSION, response.nextAction());
    }

    /**
     * An initialised project without the provider integration is blocked before any binding is made and asks for human
     * help.
     */
    @Test
    void initializedProjectWithoutProviderIntegrationIsBlockedBeforeBinding() throws Exception {
        Path uninstalled = Files.createTempDirectory("synesis-provider-required-");
        git(uninstalled, "init");
        git(uninstalled, "config", "user.name", "Test User");
        git(uninstalled, "config", "user.email", "test@example.com");
        Files.writeString(uninstalled.resolve("README.md"), "# Uninstalled provider\n");
        git(uninstalled, "add", ".");
        git(uninstalled, "commit", "-m", "Initial commit");
        new ProjectApplicationService().init(uninstalled);

        AgentResponse response = new AgentSessionService().ensureSession(new SessionResolutionRequest(uninstalled, "codex", "uninstalled-connection", null, false));

        assertEquals(AgentStatus.BLOCKED, response.status());
        assertEquals(AgentReason.PROVIDER_INTEGRATION_REQUIRED, response.reason());
        assertEquals(AgentNextAction.REQUEST_HUMAN_HELP, response.nextAction());
    }

    /**
     * A worktree given as the project root is refused with retry required.
     */
    @Test
    void testWorktreeAsProjectRootFailsClosed() throws Exception {
        var req = new SessionResolutionRequest(tempRoot, "codex", "conn-instance-1", null, false);
        AgentSessionContext ctx = sessionService.resolveSessionContext(req);

        Path worktreePath = ctx.worktreePath();
        var invalidReq = new SessionResolutionRequest(worktreePath, "codex", "conn-instance-2", null, false);

        AgentResponse response = sessionService.ensureSession(invalidReq);

        assertEquals(AgentStatus.RETRY_REQUIRED, response.status());
    }

    /**
     * A worktree that cannot be refreshed without risking its work sends the agent back to its lane, keeps the work and
     * the binding, and does not ask a person.
     */
    @Test
    void aWorktreeThatCannotBeRefreshedWithoutRiskingItsWorkSendsTheAgentToItsLaneNotToAPerson() throws Exception {
        var connection = "stale-dirty";
        var location = new ProjectApplicationService().locate(tempRoot);
        var original = new ProviderSessionBindingService().ensure(location, "codex", connection).binding();
        var identity = new IdentityBootstrap(location.profile().resolve("link")).loadOrCreate().identity();
        var store = new PredictionEventStore(location.root().resolve(".synesis/coordination"), location.projectId());
        assertTrue(new WorkIntentService(store, identity).announce(new WorkIntent(UUID.randomUUID(), location.projectId(), WorkspaceCollaborationService.participantHandle(original.sessionId()),
                "codex", UUID.randomUUID(), "Change the readme", "Readme changed", original.baseCommit(), List.of(ResourceSelector.pathExact("README.md")), 1,
                WorkIntent.Status.ANNOUNCED)).acquired());
        var worktree = Path.of(original.worktreePath());
        Files.writeString(worktree.resolve("README.md"), "unpublished work\n");
        // main moves under the claimed file, so carrying the work across could lose it.
        Files.writeString(tempRoot.resolve("README.md"), "integrated elsewhere\n");
        git(tempRoot, "commit", "-am", "integrated elsewhere");

        AgentResponse answer = sessionService.ensureSession(new SessionResolutionRequest(tempRoot, "codex", connection, null, false));

        assertEquals(AgentStatus.BLOCKED, answer.status(), "s5-run8 answered internal_failure with request_human_help: " + answer.toJson());
        assertEquals(AgentReason.WORKSPACE_STALE, answer.reason(), answer.toJson());
        assertEquals(AgentNextAction.RETRY, answer.nextAction(), answer.toJson());
        java.util.Map<?, ?> result = (java.util.Map<?, ?>) answer.result();
        assertEquals("WORKSPACE_STALE_DIRTY", result.get("reason"));
        assertTrue(String.valueOf(result.get("instruction")).contains("Call get_next_action"), answer.toJson());
        assertEquals("unpublished work\n", Files.readString(worktree.resolve("README.md")), "the work is kept");
        assertEquals(original.worktreePath(), new ProviderSessionBindingService().find(location, "codex", connection).orElseThrow().worktreePath());
    }

    /**
     * ADR-0098 step 5 item 53 (s11b-run1): the producer's published snapshot hit REPAIR_REQUIRED while its worktree
     * was stale and dirty. {@code ensure_session} sent it to {@code get_next_action}, which sent it back to
     * {@code ensure_session}, and the lane waited for nothing until the run's deadline.
     */
    @Test
    void aStaleDirtyProducerWhoseSnapshotNeedsRepairIsNotSentBackToEnsureSession() throws Exception {
        var connection = "stale-repair";
        var location = new ProjectApplicationService().locate(tempRoot);
        var original = new ProviderSessionBindingService().ensure(location, "codex", connection).binding();
        var identity = new IdentityBootstrap(location.profile().resolve("link")).loadOrCreate().identity();
        var store = new PredictionEventStore(location.root().resolve(".synesis/coordination"), location.projectId());
        List<ResourceSelector> selectors = List.of(ResourceSelector.pathExact("README.md"));
        var intent = new WorkIntent(UUID.randomUUID(), location.projectId(), WorkspaceCollaborationService.participantHandle(original.sessionId()),
                "codex", UUID.randomUUID(), "Change the readme", "Readme changed", original.baseCommit(), selectors, 1, WorkIntent.Status.ANNOUNCED);
        assertTrue(new WorkIntentService(store, identity).announce(intent).acquired());
        var worktree = Path.of(original.worktreePath());
        Files.writeString(worktree.resolve("README.md"), "unpublished work\n");
        var snapshot = new org.synesis.workspace.application.task.TaskSnapshotService().createSnapshot(new org.synesis.workspace.application.task.SnapshotRequest(intent.taskId(), "node",
                original.supervisorId(), original.workerId(), original.sessionId(), worktree, tempRoot, "readme", java.util.Optional.empty(), List.of(),
                org.synesis.workspace.application.task.SnapshotRequest.ClaimScope.unscoped(selectors),
                org.synesis.workspace.application.task.SnapshotRequest.Lane.of(intent.workGroupId(), intent.intentId(), intent.participant(), original.sessionId(), 1, List.of()),
                false, null, null));
        store.append(snapshot.taskId(), org.synesis.coordination.domain.prediction.PredictionEventType.TASK_SNAPSHOT_CREATED, identity.nodeId(),
                new org.synesis.coordination.domain.task.TaskSnapshotPayload(snapshot.taskId(), snapshot.snapshotId(), snapshot.nodeId(), snapshot.supervisorId(), snapshot.workerId(),
                        snapshot.providerSessionId(), snapshot.baseCommit(), snapshot.commitSha(), snapshot.changedPaths(), snapshot.capabilityDependencies(), snapshot.summary(),
                        snapshot.provenance(), false).encode(), identity);
        // main moves under the claimed file, so the session is stale and its worktree cannot be refreshed.
        Files.writeString(tempRoot.resolve("README.md"), "integrated elsewhere\n");
        git(tempRoot, "commit", "-am", "integrated elsewhere");
        String head = org.synesis.workspace.test.TestGit.output(tempRoot, "rev-parse", "HEAD").trim();
        var attempt = "repair-attempt-" + UUID.randomUUID();
        for (var step : List.of(new Object[] {org.synesis.coordination.domain.prediction.PredictionEventType.INTEGRATION_ATTEMPT_STARTED, "started", ""},
                new Object[] {org.synesis.coordination.domain.prediction.PredictionEventType.INTEGRATION_CONFLICTED, "conflict", "merge conflict"},
                new Object[] {org.synesis.coordination.domain.prediction.PredictionEventType.REPAIR_REQUIRED, "conflict", "merge conflict"})) {
            store.append(UUID.randomUUID(), (org.synesis.coordination.domain.prediction.PredictionEventType) step[0], identity.nodeId(),
                    new org.synesis.coordination.domain.integration.IntegrationAttemptPayload(attempt, location.projectId(), List.of(snapshot.snapshotId()), head, "", (String) step[1],
                            (String) step[2]).encode(), identity);
        }

        AgentResponse ensured = sessionService.ensureSession(new SessionResolutionRequest(tempRoot, "codex", connection, null, false));
        AgentResponse next = new org.synesis.workspace.application.agent.workflow.AgentNextActionService()
                .getNextAction(new org.synesis.workspace.application.agent.workflow.NextActionRequest(tempRoot, "codex", connection));

        assertEquals(AgentReason.WORKSPACE_STALE, ensured.reason(), ensured.toJson());
        assertNotEquals(AgentNextAction.ENSURE_SESSION, next.nextAction(), "ensure_session says to follow get_next_action, which said ensure_session: " + next.toJson());
        assertEquals(AgentNextAction.WAIT, next.nextAction(), next.toJson());
        assertTrue(next.toJson().contains(snapshot.snapshotId()), next.toJson());
        assertEquals("unpublished work\n", Files.readString(worktree.resolve("README.md")), "the stale session is not refreshed or mutated");
    }

    /**
     * ADR-0098 step 5 item 55 (s12a-run2): a lane holder with unpublished work in a stale worktree was answered
     * {@code ensure_session} by {@code get_next_action} and "follow get_next_action" by {@code ensure_session}, and was
     * resumed 15 times on it. It is told to publish instead, and publishing is projected to it.
     */
    @Test
    void aStaleDirtyLaneHolderWhoAskedForNothingIsToldToPublishNotSentToEnsureSession() throws Exception {
        var connection = "stale-publisher";
        var location = new ProjectApplicationService().locate(tempRoot);
        var original = new ProviderSessionBindingService().ensure(location, "codex", connection).binding();
        var identity = new IdentityBootstrap(location.profile().resolve("link")).loadOrCreate().identity();
        var store = new PredictionEventStore(location.root().resolve(".synesis/coordination"), location.projectId());
        assertTrue(new WorkIntentService(store, identity).announce(new WorkIntent(UUID.randomUUID(), location.projectId(), WorkspaceCollaborationService.participantHandle(original.sessionId()),
                "codex", UUID.randomUUID(), "Change the readme", "Readme changed", original.baseCommit(), List.of(ResourceSelector.pathExact("README.md")), 1,
                WorkIntent.Status.ANNOUNCED)).acquired());
        var worktree = Path.of(original.worktreePath());
        Files.writeString(worktree.resolve("README.md"), "unpublished work\n");
        Files.writeString(tempRoot.resolve("README.md"), "integrated elsewhere\n");
        git(tempRoot, "commit", "-am", "integrated elsewhere");
        var next = new org.synesis.workspace.application.agent.workflow.AgentNextActionService();

        AgentResponse asked = next.getNextAction(new org.synesis.workspace.application.agent.workflow.NextActionRequest(tempRoot, "codex", connection));
        AgentResponse completion = next.getNextAction(new org.synesis.workspace.application.agent.workflow.NextActionRequest(tempRoot, "codex", connection, true));

        assertNotEquals(AgentNextAction.ENSURE_SESSION, asked.nextAction(), "ensure_session says to follow get_next_action, which said ensure_session: " + asked.toJson());
        assertTrue(asked.toJson().contains("completionRequested"), asked.toJson());
        assertNotEquals(AgentNextAction.ENSURE_SESSION, completion.nextAction(), completion.toJson());
        assertEquals("unpublished work\n", Files.readString(worktree.resolve("README.md")), "the stale session is not refreshed or mutated");
    }

    /**
     * ADR-0098 step 5 item 56 (s14a-run1): a reviewer whose reviews were done held a lane with nothing in its worktree.
     * It was told its worktree "holds work you have not published" and not to call {@code ensure_session}, which would
     * have refreshed it; it obeyed and its lane stayed open to the deadline, so neither controller could end.
     */
    @Test
    void aStaleLaneHolderWhoseWorktreeIsCleanIsSentToEnsureSessionWhichRefreshesIt() throws Exception {
        var connection = "stale-clean";
        var location = new ProjectApplicationService().locate(tempRoot);
        var original = new ProviderSessionBindingService().ensure(location, "codex", connection).binding();
        var identity = new IdentityBootstrap(location.profile().resolve("link")).loadOrCreate().identity();
        var store = new PredictionEventStore(location.root().resolve(".synesis/coordination"), location.projectId());
        assertTrue(new WorkIntentService(store, identity).announce(new WorkIntent(UUID.randomUUID(), location.projectId(), WorkspaceCollaborationService.participantHandle(original.sessionId()),
                "codex", UUID.randomUUID(), "Review the readme", "Review recorded", original.baseCommit(), List.of(ResourceSelector.pathExact("reviews/readme.md")), 1,
                WorkIntent.Status.ANNOUNCED)).acquired());
        Files.writeString(tempRoot.resolve("README.md"), "integrated elsewhere\n");
        git(tempRoot, "commit", "-am", "integrated elsewhere");

        AgentResponse next = new org.synesis.workspace.application.agent.workflow.AgentNextActionService()
                .getNextAction(new org.synesis.workspace.application.agent.workflow.NextActionRequest(tempRoot, "codex", connection));
        AgentResponse ensured = sessionService.ensureSession(new SessionResolutionRequest(tempRoot, "codex", connection, null, false));

        assertEquals(AgentNextAction.ENSURE_SESSION, next.nextAction(), "a clean worktree has nothing to publish and is refreshed by ensure_session: " + next.toJson());
        assertFalse(next.toJson().contains("holds work you have not published"), next.toJson());
        assertEquals(AgentStatus.READY, ensured.status(), ensured.toJson());
    }

    /**
     * ADR-0098 step 5 item 56 left this unproved: a reviewer that wrote its notes and went stale holds a lane whose
     * worktree has work main did not touch. It is told to publish (item 55), and asking to finish projects the publication.
     */
    @Test
    void aStaleReviewerLaneWithUnpublishedNotesIsShownTheCompletionThatPublishesThem() throws Exception {
        var connection = "stale-dirty-reviewer";
        var location = new ProjectApplicationService().locate(tempRoot);
        var original = new ProviderSessionBindingService().ensure(location, "codex", connection).binding();
        var identity = new IdentityBootstrap(location.profile().resolve("link")).loadOrCreate().identity();
        var store = new PredictionEventStore(location.root().resolve(".synesis/coordination"), location.projectId());
        assertTrue(new WorkIntentService(store, identity).announce(new WorkIntent(UUID.randomUUID(), location.projectId(), WorkspaceCollaborationService.participantHandle(original.sessionId()),
                "codex", UUID.randomUUID(), "Review the readme", "Review recorded", original.baseCommit(), List.of(ResourceSelector.pathExact("reviews/readme.md")), 1,
                WorkIntent.Status.ANNOUNCED)).acquired());
        var worktree = Path.of(original.worktreePath());
        Files.createDirectories(worktree.resolve("reviews"));
        Files.writeString(worktree.resolve("reviews/readme.md"), "the readme reads well\n");
        Files.writeString(tempRoot.resolve("README.md"), "integrated elsewhere\n");
        git(tempRoot, "commit", "-am", "integrated elsewhere");
        var next = new org.synesis.workspace.application.agent.workflow.AgentNextActionService();

        AgentResponse asked = next.getNextAction(new org.synesis.workspace.application.agent.workflow.NextActionRequest(tempRoot, "codex", connection));
        AgentResponse completion = next.getNextAction(new org.synesis.workspace.application.agent.workflow.NextActionRequest(tempRoot, "codex", connection, true));

        assertTrue(asked.toJson().contains("completionRequested"), asked.toJson());
        assertTrue(completion.toJson().contains("finish_lane"), "the lane it was told to publish has a completion to follow: " + completion.toJson());
        assertEquals("the readme reads well\n", Files.readString(worktree.resolve("reviews/readme.md")), "the stale session is not refreshed or mutated");
    }

    /**
     * A task intent whose text is too long is refused.
     */
    @Test
    void testTaskIntentValidation() {
        assertThrows(IllegalArgumentException.class, () -> new AgentTaskIntent("a".repeat(4097), "ok", List.of(), List.of()));
    }

    // endregion

    // region Helpers

    /**
     * Runs a Git command in the repository.
     */
    private static void git(Path root, String... arguments) throws Exception {
        org.synesis.workspace.test.TestGit.run(root, arguments);
    }

    // endregion
}
