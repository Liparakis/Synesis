package org.synesis.mcp.application;

import org.synesis.workspace.lifecycle.cleanup.inventory.LifecycleInventoryService;

import org.synesis.workspace.lifecycle.cleanup.plan.CleanupEligibilityService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;

import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.domain.collaboration.Participant;
import org.synesis.coordination.persistence.PredictionEventStore;

import org.synesis.workspace.agent.AgentStatus;
import org.synesis.workspace.application.agent.session.AgentSessionService;
import org.synesis.workspace.application.agent.session.SessionResolutionRequest;
import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.provider.continuity.ManagedAttachmentRecord;
import org.synesis.workspace.application.provider.continuity.ManagedAttachmentService;
import org.synesis.workspace.application.provider.continuity.ProviderContinuityMode;
import org.synesis.workspace.application.provider.ProviderManualService;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.application.workspace.WorkspaceReadinessService;
import org.synesis.workspace.doctor.DoctorFindingCode;
import org.synesis.workspace.doctor.DoctorService;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.lifecycle.process.GitProcessRunner;
import org.synesis.workspace.lifecycle.lease.SessionLeaseService;
import org.synesis.workspace.lifecycle.lease.SessionLeaseStore;
import org.synesis.workspace.lifecycle.lease.SessionLeaseState;

/**
 * Verifies the explicit no-change completion workflow at the MCP boundary.
 */
final class McpSyn039NoChangeCompletionTest {

    // region Fields

    /**
     * The {@code user.home} value to restore after each test.
     */
    private String previousHome;

    // endregion

    // region Setup

    /**
     * Points {@code user.home} at a temporary directory so the provider manual is installed in isolation.
     */
    @BeforeEach
    void isolateProviderManual() throws Exception {
        previousHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createTempDirectory("synesis-syn039-home-").toString());
    }

    /**
     * Restores {@code user.home}.
     */
    @AfterEach
    void restoreProviderManualHome() {
        if (previousHome == null) {
            System.clearProperty("user.home");
        } else {
            System.setProperty("user.home", previousHome);
        }
    }

    // endregion

    // region Tests

    /**
     * Proves that the projected no-change finish completes the work group, releases the claims and leaves no
     * snapshot or integration to do.
     */
    @Test
    @SuppressWarnings("unchecked")
    void projectedNoChangeFinishReleasesClaimsAndCompletesGroup(@TempDir Path temp) throws Exception {
        Fixture fixture = prepare(temp, "syn039-no-change");

        Map<String, Object> projection = innerResult(fixture.handler.handleMessage(toolCall("get_next_action", "{\"completionRequested\":true}")));
        assertEquals("finish_lane", projection.get("nextAction"), projection.toString());
        var projectedResult = (Map<String, Object>) projection.get("result");
        assertEquals(true, projectedResult.get("noChangeCompletionAvailable"));
        var workflow = (Map<String, Object>) projectedResult.get("workflow");
        assertEquals("finish_lane", workflow.get("recommendedTool"));
        var finishArguments = (Map<String, Object>) workflow.get("arguments");
        assertEquals("no_change", finishArguments.get("outcome"));
        assertTrue(finishArguments.containsKey("intentId"), finishArguments.toString());
        assertTrue(finishArguments.containsKey("workGroupVersion"), finishArguments.toString());
        assertTrue(finishArguments.containsKey("expectedRevision"), finishArguments.toString());

        Map<String, Object> completed = innerResult(fixture.handler.handleMessage(toolCall("finish_lane", ProviderJson.write(finishArguments))));
        assertEquals("completed", completed.get("status"), completed.toString());
        var completionResult = (Map<String, Object>) completed.get("result");
        assertEquals("NO_CHANGE", completionResult.get("outcome"));
        assertEquals("NOT_REQUIRED", completionResult.get("snapshotState"));
        assertEquals("NOT_REQUIRED", completionResult.get("integrationState"));
        assertEquals(true, completionResult.get("claimsReleased"));

        PredictionEventStore store = fixture.store();
        assertTrue(store.collaborationProjection().activeIntents().isEmpty());
        assertEquals("COMPLETED", store.workGroupProjection().group(fixture.groupId()).orElseThrow().status().name());
        assertEquals(1, store.collaborationProjection().noChangeCompletions().size());
        assertEquals(1, store.events().stream().filter(event -> event.type() == PredictionEventType.WORK_INTENT_RELEASED).count());
        assertEquals(1, store.events().stream().filter(event -> event.type() == PredictionEventType.WORK_GROUP_STATUS_CHANGED).count());

        fixture.handler.close();
        assertEquals("COMPLETED", fixture.store().workGroupProjection().group(fixture.groupId()).orElseThrow().status().name());
    }

    /**
     * Proves that the closing next-action read after completion reports completion and not a request for a person,
     * while a later mutation stays refused.
     */
    @Test
    @SuppressWarnings("unchecked")
    void closingInboxReadAfterCompletionReportsCompletionWhileMutationStaysRefused(@TempDir Path temp) throws Exception {
        Fixture fixture = prepare(temp, "syn039-closing-read");
        Map<String, Object> projection = innerResult(fixture.handler.handleMessage(toolCall("get_next_action", "{\"completionRequested\":true}")));
        var finishArguments = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) projection.get("result")).get("workflow")).get("arguments");
        assertEquals("completed", innerResult(fixture.handler.handleMessage(toolCall("finish_lane", ProviderJson.write(finishArguments)))).get("status"));

        // An agent that follows the protocol reads its inbox once more after finishing. That read
        // must say the lane is done, not send the agent to a human over a missing active binding.
        Map<String, Object> closingRead = innerResult(fixture.handler.handleMessage(toolCall("get_next_action", "{}")));
        assertEquals("completed", closingRead.get("status"), closingRead.toString());
        assertNotEquals("request_human_help", closingRead.get("nextAction"), closingRead.toString());

        Map<String, Object> lateMutation = innerResult(fixture.handler.handleMessage(toolCall("apply_patch", "{\"path\":\"late.txt\",\"create\":true,\"content\":\"late\\n\"}")));
        assertEquals("blocked", lateMutation.get("status"), lateMutation.toString());
        fixture.handler.close();
    }

    /**
     * Overnight run across two computers, defect 4: an agent whose lane had been integrated asked, in
     * the same process, for a reviewer lane and was sent to a human (SESSION_RECOVERY_STATE_UNAVAILABLE)
     * while work remained. The completed session is not revived; ensure_session starts a fresh one on
     * the same connection, as it already does for a lane that ended elsewhere (commit 8b5f01e9).
     */
    @Test
    @SuppressWarnings("unchecked")
    void aConnectionWhoseLaneCompletedStartsAFreshSessionForItsNextTask(@TempDir Path temp) throws Exception {
        Fixture fixture = prepare(temp, "syn039-next-task");
        String firstParticipant = fixture.store().collaborationProjection().intent(fixture.intentId()).orElseThrow().participant();
        Map<String, Object> projection = innerResult(fixture.handler.handleMessage(toolCall("get_next_action", "{\"completionRequested\":true}")));
        var finishArguments = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) projection.get("result")).get("workflow")).get("arguments");
        assertEquals("completed", innerResult(fixture.handler.handleMessage(toolCall("finish_lane", ProviderJson.write(finishArguments)))).get("status"));

        Map<String, Object> task = new LinkedHashMap<>();
        task.put("goal", "Write the release notes");
        task.put("acceptance", "notes.md lists the change");
        task.put("claims", List.of(Map.of("kind", "path_exact", "path", "notes.md")));
        Map<String, Object> next = innerResult(fixture.handler.handleMessage(toolCall("ensure_session", ProviderJson.write(Map.of("task", task)))));

        assertEquals("ready", next.get("status"), next.toString());
        var lane = fixture.store().collaborationProjection().activeIntents().stream().filter(intent -> intent.goal().equals("Write the release notes")).findFirst().orElseThrow();
        assertNotEquals(firstParticipant, lane.participant(), "the completed session is not revived");
        assertEquals("COMPLETED", fixture.store().collaborationProjection().participantState(firstParticipant).orElseThrow().name());
        Map<String, Object> patched = innerResult(fixture.handler.handleMessage(toolCall("apply_patch", "{\"path\":\"notes.md\",\"create\":true,\"content\":\"notes\\n\"}")));
        assertEquals("completed", patched.get("status"), patched.toString());
        fixture.handler.close();
    }

    /**
     * Proves that acceptance which requires a mutation cannot be completed as no change and leaves the lane and
     * group active.
     */
    @Test
    @SuppressWarnings("unchecked")
    void mutationRequiredAcceptanceCannotCompleteAsNoChange(@TempDir Path temp) throws Exception {
        Fixture fixture = prepare(temp, "syn039-mutation-required-no-change", "AGENTS.md must be corrected and the issue tracker implementation must be verified.");
        Map<String, Object> projected = innerResult(fixture.handler.handleMessage(toolCall("get_next_action", "{\"completionRequested\":true}")));
        assertNotEquals("finish_lane", projected.get("nextAction"), projected.toString());

        var currentIntent = (Map<String, Object>) ((Map<String, Object>) projected.get("result")).get("currentIntent");
        PredictionEventStore store = fixture.store();
        Map<String, Object> finishArguments = new LinkedHashMap<>();
        finishArguments.put("outcome", "no_change");
        finishArguments.put("intentId", fixture.intentId().toString());
        finishArguments.put("workGroupId", fixture.groupId().toString());
        finishArguments.put("claimEpoch", ((Number) currentIntent.get("version")).longValue());
        finishArguments.put("workGroupVersion", store.workGroupProjection().group(fixture.groupId()).orElseThrow().version());
        finishArguments.put("expectedRevision", store.headSequence());
        finishArguments.put("participant", currentIntent.get("participant"));
        finishArguments.put("summary", "Verification completed without repository mutation");

        Map<String, Object> rejected = innerResult(fixture.handler.handleMessage(toolCall("finish_lane", ProviderJson.write(finishArguments))));
        assertEquals("blocked", rejected.get("status"), rejected.toString());
        assertEquals("task_not_ready", rejected.get("reason"), rejected.toString());
        assertEquals("NO_CHANGE_NOT_DECLARED", ((Map<String, Object>) rejected.get("result")).get("reason"));
        assertEquals("ACTIVE", store.workGroupProjection().group(fixture.groupId()).orElseThrow().status().name());
        assertTrue(store.collaborationProjection().intent(fixture.intentId()).isPresent());
        assertTrue(store.collaborationProjection().noChangeCompletions().isEmpty());
    }

    /**
     * Proves that finishing a no-change lane twice gives the same answer and records one completion.
     */
    @Test
    @SuppressWarnings("unchecked")
    void explicitNoChangeReplayIsStable(@TempDir Path temp) throws Exception {
        Fixture fixture = prepare(temp, "syn039-no-change-replay");
        Map<String, Object> projection = innerResult(fixture.handler.handleMessage(toolCall("get_next_action", "{\"completionRequested\":true}")));
        var workflow = (Map<String, Object>) ((Map<String, Object>) projection.get("result")).get("workflow");
        var finishArguments = (Map<String, Object>) workflow.get("arguments");

        Map<String, Object> first = innerResult(fixture.handler.handleMessage(toolCall("finish_lane", ProviderJson.write(finishArguments))));
        assertEquals("COMPLETED", new ProviderSessionBindingService().find(fixture.location, "codex", fixture.connection).orElseThrow().status());
        assertEquals(1, fixture.store().collaborationProjection().noChangeCompletions().size());
        Map<String, Object> second = innerResult(fixture.handler.handleMessage(toolCall("finish_lane", ProviderJson.write(finishArguments))));
        assertEquals("completed", first.get("status"), first.toString());
        assertEquals("completed", second.get("status"), second.toString());
        assertEquals(first.get("result"), second.get("result"));
        assertEquals(1, fixture.store().events().stream().filter(event -> event.type() == PredictionEventType.WORK_INTENT_RELEASED).count());
        assertEquals(1, fixture.store().events().stream().filter(event -> event.type() == PredictionEventType.WORK_GROUP_STATUS_CHANGED).count());
    }

    /**
     * Proves that sealing a session as terminal at finish makes a later abnormal disconnect history and not a stale
     * lease, and that a later probe leaves the lease record unchanged.
     */
    @Test
    @SuppressWarnings("unchecked")
    void packagedBoundaryTerminalSealClassifiesLaterAbnormalTransportAsHistory(@TempDir Path temp) throws Exception {
        Fixture fixture = prepare(temp, "syn041-terminal-boundary");
        Map<String, Object> projection = innerResult(fixture.handler.handleMessage(toolCall("get_next_action", "{\"completionRequested\":true}")));
        var workflow = (Map<String, Object>) ((Map<String, Object>) projection.get("result")).get("workflow");
        Map<String, Object> finishArguments = new LinkedHashMap<>((Map<String, Object>) workflow.get("arguments"));
        finishArguments.put("terminalSession", true);

        Map<String, Object> completed = innerResult(fixture.handler.handleMessage(toolCall("finish_lane", ProviderJson.write(finishArguments))));
        assertEquals("completed", completed.get("status"), completed.toString());
        var result = (Map<String, Object>) completed.get("result");
        assertEquals("SESSION_TERMINATED", result.get("sessionTermination"), result.toString());
        var terminalBinding = new ProviderSessionBindingService().find(fixture.location(), "codex", fixture.connection()).orElseThrow();
        assertTrue(fixture.store().collaborationProjection().isSessionTerminal(terminalBinding.sessionId()));

        var lease = new SessionLeaseStore().load(fixture.project, fixture.connection()).orElseThrow();
        var abnormal = new SessionLeaseService(new SessionLeaseStore(), _ -> java.util.Optional.empty()).evaluateLiveness(lease, new org.synesis.workspace.lifecycle.lease.SessionLeasePolicy());
        assertEquals(org.synesis.workspace.lifecycle.lease.SessionLeaseState.TERMINAL_DISCONNECTED, abnormal);

        var doctor = new DoctorService(new ProjectApplicationService(),
                new org.synesis.workspace.lifecycle.cleanup.inventory.LifecycleInventoryService(),
                new org.synesis.workspace.lifecycle.cleanup.plan.CleanupEligibilityService(),
                new SessionLeaseService(new SessionLeaseStore(), _ -> java.util.Optional.empty()),
                new SessionLeaseStore(),
                _ -> java.util.Optional.empty()).diagnose(fixture.project);
        assertTrue(doctor.findings().stream().noneMatch(f -> f.code() == DoctorFindingCode.STALE_SESSION_LEASE), doctor.findings().toString());

        long originalPid = lease.processIdentity().pid();
        assertTrue(new SessionLeaseService(new SessionLeaseStore(), _ -> java.util.Optional.empty()).markTerminalDisconnected(fixture.project, fixture.connection, originalPid));
        var abnormalHistory = new SessionLeaseStore().load(fixture.project, fixture.connection).orElseThrow();
        var rejectedProbe = new McpProtocolHandler(new AgentSessionService(), fixture.project, "codex", fixture.connection);
        Map<String, Object> rejectedEnsure = innerResult(rejectedProbe.handleMessage(toolCall("ensure_session", "{}")));
        assertEquals("completed", rejectedEnsure.get("status"), rejectedEnsure.toString());
        assertEquals("SESSION_TERMINAL", ((Map<?, ?>) rejectedEnsure.get("result")).get("state"));
        rejectedProbe.close();
        assertEquals(abnormalHistory, new SessionLeaseStore().load(fixture.project, fixture.connection).orElseThrow());
        var doctorAfterProbe = new DoctorService(new ProjectApplicationService(),
                new org.synesis.workspace.lifecycle.cleanup.inventory.LifecycleInventoryService(),
                new org.synesis.workspace.lifecycle.cleanup.plan.CleanupEligibilityService(),
                new SessionLeaseService(new SessionLeaseStore(), _ -> java.util.Optional.empty()),
                new SessionLeaseStore(),
                _ -> java.util.Optional.empty()).diagnose(fixture.project);
        assertTrue(doctorAfterProbe.findings().stream()
                        .noneMatch(f -> f.code() == DoctorFindingCode.STALE_SESSION_LEASE || f.code() == DoctorFindingCode.AMBIGUOUS_SESSION_LIVENESS || f.code() == DoctorFindingCode.DURABLE_STATE_AMBIGUOUS),
                doctorAfterProbe.findings().toString());
        fixture.handler.close();
    }

    /**
     * Proves that a provider exiting does not infer a no-change completion: the lane is held for recovery and the
     * group stays active.
     */
    @Test
    void providerExitDoesNotInferNoChangeCompletion(@TempDir Path temp) throws Exception {
        Fixture fixture = prepare(temp, "syn039-no-change-exit");
        fixture.handler.close();

        PredictionEventStore store = fixture.store();
        assertEquals(1, store.collaborationProjection().activeIntents().size());
        assertEquals(fixture.intentId(), store.collaborationProjection().activeIntents().getFirst().intentId());
        assertEquals(SessionLeaseState.CLOSED_CLEANLY,
                new SessionLeaseStore().load(fixture.project, fixture.connection).orElseThrow().leaseState());
        var binding = new ProviderSessionBindingService().find(fixture.location, "codex", fixture.connection).orElseThrow();
        String participant = WorkspaceCollaborationService.participantHandle(binding.sessionId());
        assertEquals(Participant.State.RECOVERY_HELD, store.collaborationProjection().participantState(participant).orElseThrow());
        assertTrue(store.collaborationProjection().recoverySnapshotReference(participant).isPresent());
        assertEquals("ACTIVE", store.workGroupProjection().group(fixture.groupId()).orElseThrow().status().name());
        assertTrue(store.collaborationProjection().noChangeCompletions().isEmpty());
        assertEquals(0, store.events().stream().filter(event -> event.type() == PredictionEventType.WORK_GROUP_STATUS_CHANGED).count());
    }

    /**
     * Proves that a no-change finish is refused, without releasing the lane, when the workspace holds uncommitted
     * changes.
     */
    @Test
    @SuppressWarnings("unchecked")
    void dirtyNoChangeLaneIsRejectedWithoutRelease(@TempDir Path temp) throws Exception {
        Fixture fixture = prepare(temp, "syn039-no-change-dirty");
        var binding = new ProviderSessionBindingService().find(fixture.location(), "codex", fixture.connection()).orElseThrow();
        assertNotNull(binding.worktreePath());
        var worktree = Path.of(binding.worktreePath());
        Map<String, Object> cleanProjection = innerResult(fixture.handler.handleMessage(toolCall("get_next_action", "{\"completionRequested\":true}")));
        var cleanWorkflow = (Map<String, Object>) ((Map<String, Object>) cleanProjection.get("result")).get("workflow");
        var finishArguments = (Map<String, Object>) cleanWorkflow.get("arguments");
        Files.writeString(worktree.resolve("unpublished.txt"), "mutation\n");

        Map<String, Object> rejected = innerResult(fixture.handler.handleMessage(toolCall("finish_lane", ProviderJson.write(finishArguments))));
        assertEquals("retry_required", rejected.get("status"), rejected.toString());
        assertEquals("task_not_ready", rejected.get("reason"), rejected.toString());
        assertEquals("NO_CHANGE_DIRTY_WORKSPACE", ((Map<String, Object>) rejected.get("result")).get("reason"));

        PredictionEventStore store = fixture.store();
        assertTrue(store.collaborationProjection().intent(fixture.intentId()).isPresent());
        assertEquals("ACTIVE", store.workGroupProjection().group(fixture.groupId()).orElseThrow().status().name());
        assertTrue(store.collaborationProjection().noChangeCompletions().isEmpty());
    }

    /**
     * Proves that a no-change finish is refused, without releasing the lane, when the worker's commit generation
     * changed since the lane began.
     */
    @Test
    @SuppressWarnings("unchecked")
    void staleWorkspaceGenerationIsRejectedWithoutRelease(@TempDir Path temp) throws Exception {
        Fixture fixture = prepare(temp, "syn039-no-change-generation");
        var binding = new ProviderSessionBindingService().find(fixture.location(), "codex", fixture.connection()).orElseThrow();
        var worktree = Path.of(binding.worktreePath());
        Map<String, Object> projection = innerResult(fixture.handler.handleMessage(toolCall("get_next_action", "{\"completionRequested\":true}")));
        var workflow = (Map<String, Object>) ((Map<String, Object>) projection.get("result")).get("workflow");
        var finishArguments = (Map<String, Object>) workflow.get("arguments");
        Files.writeString(worktree.resolve("committed-after-bind.txt"), "generation drift\n");
        git(worktree, "add", "committed-after-bind.txt");
        git(worktree, "commit", "-m", "advance worker generation");

        Map<String, Object> rejected = innerResult(fixture.handler.handleMessage(toolCall("finish_lane", ProviderJson.write(finishArguments))));
        assertEquals("retry_required", rejected.get("status"), rejected.toString());
        assertEquals("workspace_generation_changed", rejected.get("reason"), rejected.toString());

        PredictionEventStore store = fixture.store();
        assertTrue(store.collaborationProjection().intent(fixture.intentId()).isPresent());
        assertEquals("ACTIVE", store.workGroupProjection().group(fixture.groupId()).orElseThrow().status().name());
        assertTrue(store.collaborationProjection().noChangeCompletions().isEmpty());
    }

    /**
     * Proves that an active managed continuation stays ready when a sibling advances the control checkout.
     */
    @Test
    void activeManagedContinuationSurvivesSiblingControlAdvance(@TempDir Path temp) throws Exception {
        Fixture fixture = prepare(temp, "syn051-managed-control-advance");
        ProviderSessionBindingService.Binding binding = new ProviderSessionBindingService().find(fixture.location(), "codex", fixture.connection()).orElseThrow();
        ManagedAttachmentService.storeFor(fixture.location(), binding.sessionId()).write(new ManagedAttachmentRecord(1,
                fixture.location().projectId().toString(),
                "codex",
                ProviderContinuityMode.MANAGED_CONTINUITY,
                binding.sessionId(),
                "thread-managed",
                1,
                "a".repeat(64),
                "normal-provider-home",
                ManagedAttachmentRecord.Status.ACTIVE,
                1,
                System.currentTimeMillis()));

        Files.writeString(fixture.project.resolve("control-advance.txt"), "integrated elsewhere\n");
        git(fixture.project, "add", "control-advance.txt");
        git(fixture.project, "commit", "-m", "advance control checkout");

        var readiness = new WorkspaceReadinessService().assess(fixture.location, "codex", fixture.connection);
        assertTrue(readiness.ready(), readiness.toString());
        assertEquals(binding.worktreePath(), readiness.worktree().toString());

        var response = new AgentSessionService().ensureSession(new SessionResolutionRequest(fixture.project, "codex", fixture.connection, null, true));
        assertEquals(AgentStatus.READY, response.status(), response.toString());
    }

    /**
     * Proves that a clean no-change lane whose control base advanced is refreshed, projected again, and then
     * completes.
     */
    @Test
    @SuppressWarnings("unchecked")
    void cleanNoChangeLaneCompletesAfterControlBaseAdvances(@TempDir Path temp) throws Exception {
        Fixture fixture = prepare(temp, "syn039-no-change-control-advance");
        innerResult(fixture.handler.handleMessage(toolCall("get_next_action", "{}")));
        Files.writeString(fixture.project.resolve("control-advance.txt"), "integrated elsewhere\n");
        git(fixture.project, "add", "control-advance.txt");
        git(fixture.project, "commit", "-m", "advance control checkout");

        var stale = new WorkspaceReadinessService().assess(fixture.location, "codex", fixture.connection());
        assertFalse(stale.ready());
        assertEquals("CONTROL_BASE_ADVANCED", stale.internalReason());

        Map<String, Object> refreshed = innerResult(fixture.handler.handleMessage(toolCall("get_next_action", "{\"completionRequested\":true}")));
        assertEquals("finish_lane", refreshed.get("nextAction"), refreshed.toString());
        var refreshedResult = (Map<String, Object>) refreshed.get("result");
        assertEquals(true, refreshedResult.get("noChangeCompletionAvailable"));
        var refreshedWorkflow = (Map<String, Object>) refreshedResult.get("workflow");
        var finishArguments = (Map<String, Object>) refreshedWorkflow.get("arguments");

        Map<String, Object> completed = innerResult(fixture.handler.handleMessage(toolCall("finish_lane", ProviderJson.write(finishArguments))));
        assertEquals("completed", completed.get("status"), completed.toString());
        assertEquals("NO_CHANGE", ((Map<String, Object>) completed.get("result")).get("outcome"));
        assertTrue(fixture.store().collaborationProjection().activeIntents().isEmpty());
        assertEquals("COMPLETED", fixture.store().workGroupProjection().group(fixture.groupId()).orElseThrow().status().name());
    }

    /**
     * Proves that the no-change outcome is offered only by the server-projected finish action, not by an ordinary
     * read or an explicit false request.
     */
    @Test
    @SuppressWarnings("unchecked")
    void noChangeOutcomeRequiresTheServerProjectedFinishAction(@TempDir Path temp) throws Exception {
        Fixture fixture = prepare(temp, "syn039-snapshot-contract");
        Map<String, Object> ordinary = innerResult(fixture.handler.handleMessage(toolCall("get_next_action", "{}")));
        assertFalse("finish_lane".equals(ordinary.get("nextAction")), ordinary.toString());
        Map<String, Object> explicitFalse = innerResult(fixture.handler.handleMessage(toolCall("get_next_action", "{\"completionRequested\":false}")));
        assertFalse("finish_lane".equals(explicitFalse.get("nextAction")), explicitFalse.toString());

        Map<String, Object> projection = innerResult(fixture.handler.handleMessage(toolCall("get_next_action", "{\"completionRequested\":true}")));
        assertEquals("finish_lane", projection.get("nextAction"), projection.toString());
        var result = (Map<String, Object>) projection.get("result");
        var workflow = (Map<String, Object>) result.get("workflow");
        var arguments = (Map<String, Object>) workflow.get("arguments");
        assertEquals("no_change", arguments.get("outcome"), arguments.toString());
        assertEquals("completed", innerResult(fixture.handler.handleMessage(toolCall("finish_lane", ProviderJson.write(arguments)))).get("status"));
    }

    /**
     * Proves that the removed completion mode is refused at admission as an invalid task intent.
     */
    @Test
    void removedCompletionModeIsRejectedAtAdmission(@TempDir Path temp) throws Exception {
        Fixture fixture = prepare(temp, "syn039-removed-completion-mode");
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("goal", "Verify the repository");
        task.put("acceptance", "Verification succeeds");
        task.put("claims", List.of(Map.of("kind", "path_exact", "path", "verification.txt")));
        task.put("completionMode", "snapshot_required");

        Map<String, Object> rejected = innerResult(fixture.handler.handleMessage(toolCall("ensure_session", ProviderJson.write(Map.of("task", task)))));
        assertEquals("blocked", rejected.get("status"), rejected.toString());
        assertEquals("policy_denied", rejected.get("reason"), rejected.toString());
        assertEquals("INVALID_TASK_INTENT", ((Map<?, ?>) rejected.get("result")).get("reason"));
        assertTrue(fixture.store().collaborationProjection().intent(fixture.intentId()).isPresent());
    }

    /**
     * Proves that a no-change finish naming a participant other than the bound one is refused naming that field,
     * with a retry and no completion recorded.
     */
    @Test
    @SuppressWarnings("unchecked")
    void malformedParticipantRemainsFailClosed(@TempDir Path temp) throws Exception {
        Fixture fixture = prepare(temp, "syn039-no-change-participant");
        Map<String, Object> projection = innerResult(fixture.handler.handleMessage(toolCall("get_next_action", "{\"completionRequested\":true}")));
        var workflow = (Map<String, Object>) ((Map<String, Object>) projection.get("result")).get("workflow");
        Map<String, Object> finishArguments = new LinkedHashMap<>((Map<String, Object>) workflow.get("arguments"));
        finishArguments.put("participant", "agt_not_the_bound_participant");

        Map<String, Object> rejected = innerResult(fixture.handler.handleMessage(toolCall("finish_lane", ProviderJson.write(finishArguments))));
        assertEquals("blocked", rejected.get("status"), rejected.toString());
        assertEquals("policy_denied", rejected.get("reason"), rejected.toString());
        assertEquals("NO_CHANGE_COMPLETION_EVIDENCE_MISMATCH", ((Map<String, Object>) rejected.get("result")).get("reason"));
        assertEquals("participant", ((Map<String, Object>) rejected.get("result")).get("field"), "the refusal names what to correct");
        assertEquals(workflow.get("arguments") instanceof Map<?, ?> projected ? projected.get("participant") : null, ((Map<String, Object>) rejected.get("result")).get("expected"));
        assertEquals("retry", rejected.get("nextAction"), "a mistyped argument needs no human");
        assertTrue(fixture.store().collaborationProjection().intent(fixture.intentId()).isPresent());
        assertTrue(fixture.store().collaborationProjection().noChangeCompletions().isEmpty());
    }

    // endregion

    // region Helpers

    /**
     * Builds a tools/call request line from a tool name and raw JSON arguments.
     */
    private static String toolCall(String name, String arguments) {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\"," + "\"params\":{\"name\":\"" + name + "\",\"arguments\":" + arguments + "}}";
    }

    /**
     * Unwraps the JSON a tool returned as the text content of a JSON-RPC response.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> innerResult(String json) {
        var outer = (Map<String, Object>) ProviderJson.parse(json);
        var rpcResult = (Map<String, Object>) outer.get("result");
        var content = (List<Map<String, Object>>) rpcResult.get("content");
        return (Map<String, Object>) ProviderJson.parse((String) content.getFirst().get("text"));
    }

    /**
     * Runs a Git command in the given directory and fails when it exits non-zero.
     */
    private static void git(Path root, String... arguments) throws Exception {
        GitProcessRunner.run(root, arguments);
    }

    /**
     * Starts a lane that claims verification.txt, with acceptance that a no-change completion satisfies.
     */
    private Fixture prepare(Path temp, String connection) throws Exception {
        return prepare(temp, connection, "Verification succeeds without repository mutation");
    }

    /**
     * Starts a lane that claims verification.txt, with the given acceptance, and returns the fixture that addresses
     * it.
     */
    private Fixture prepare(Path temp, String connection, String acceptance) throws Exception {
        Path project = temp.resolve("project");
        Files.createDirectories(project);
        git(project, "init");
        git(project, "config", "user.name", "SYN-039 Test");
        git(project, "config", "user.email", "syn039@example.test");
        Files.writeString(project.resolve("verification.txt"), "baseline\n");
        git(project, "add", ".");
        git(project, "commit", "-m", "baseline");
        ProjectLocation location = new ProjectApplicationService().init(project).location();
        McpProviderTestSupport.install(location, "codex");
        new ProviderManualService().install("codex");
        var handler = new McpProtocolHandler(new AgentSessionService(), project, "codex", connection);
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("goal", "Verify the repository");
        task.put("acceptance", acceptance);
        task.put("claims", List.of(Map.of("kind", "path_exact", "path", "verification.txt")));
        Map<String, Object> ensure = new LinkedHashMap<>();
        ensure.put("task", task);
        Map<String, Object> response = innerResult(handler.handleMessage(toolCall("ensure_session", ProviderJson.write(ensure))));
        assertEquals("ready", response.get("status"), response.toString());
        var store = new PredictionEventStore(location.root().resolve(".synesis/coordination"), location.projectId());
        var intent = store.collaborationProjection().activeIntents().stream().findFirst().orElseThrow();
        return new Fixture(project, location, connection, handler, intent.intentId(), intent.workGroupId());
    }

    // endregion

    // region Types

    /**
     * Holds the isolated project and exact session identity for a no-change test.
     */
    private record Fixture(Path project, ProjectLocation location, String connection, McpProtocolHandler handler, UUID intentId, UUID groupId) {

        /**
         * Reopens the coordination event store, replaying its log.
         */
        private PredictionEventStore store() {
            try {
                return new PredictionEventStore(location.root().resolve(".synesis/coordination"), location.projectId());
            } catch (java.io.IOException | java.security.GeneralSecurityException exception) {
                throw new IllegalStateException("Unable to reopen the coordination store", exception);
            }
        }
    }

    // endregion
}
