package org.synesis.workspace.application.agent.completion;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.synesis.coordination.application.WorkIntentService;
import org.synesis.coordination.domain.capability.CapabilityLifecycleState;
import org.synesis.coordination.domain.capability.CapabilityRequestPayload;
import org.synesis.coordination.domain.capability.CapabilityRequestRecord;
import org.synesis.coordination.domain.collaboration.Participant;
import org.synesis.coordination.domain.command.CoordinationCommand;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.domain.task.TaskCompletionState;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.workspace.agent.AgentFailures;
import org.synesis.workspace.agent.AgentNextAction;
import org.synesis.workspace.agent.AgentReason;
import org.synesis.workspace.agent.AgentResponse;
import org.synesis.workspace.agent.AgentStatus;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.agent.session.CallerAdmission;
import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.application.provider.session.SessionAuthorityResolver;

/**
 * Application service handling ambient lane cancellation requests for workers
 * ({@code synesis.cancel_lane}).
 *
 * <p>The caller is admitted on its exact active binding only; a completed session cannot cancel. A task that has
 * integrated is not cancellable, and a repeated cancellation succeeds without appending again.</p>
 *
 * @since 1.0
 */
public final class AgentTaskCancellationService {

    // region Constants

    /**
     * The longest cancellation reason accepted, in characters.
     */
    private static final int MAX_REASON = 1000;

    /**
     * The answer to a cancellation that took effect, or had already.
     */
    private static final AgentResponse CANCELLED = new AgentResponse(AgentStatus.COMPLETED, null, null, Map.of("task", "cancelled"));

    // endregion

    // region Fields

    /**
     * Locates the control project.
     */
    private final ProjectApplicationService projectService;

    /**
     * Resolves the caller's exact session binding.
     */
    private final SessionAuthorityResolver authorityResolver;

    // endregion

    // region Constructors

    /**
     * Creates an agent task cancellation service.
     */
    public AgentTaskCancellationService() {
        this.projectService = new ProjectApplicationService();
        this.authorityResolver = new SessionAuthorityResolver(new ProviderSessionBindingService());
    }

    // endregion

    // region Public methods

    /**
     * Executes ambient task cancellation authorization, event appends, dependency invalidation,
     * ownership release, and session finalization.
     *
     * @param request cancel task request
     * @return concise agent response payload
     */
    public AgentResponse cancelTask(CancelTaskRequest request) {
        Objects.requireNonNull(request, "request");

        if (request.reason() == null || request.reason().isBlank() || request.reason().length() > MAX_REASON) {
            return new AgentResponse(AgentStatus.BLOCKED, AgentReason.POLICY_DENIED, AgentNextAction.RETRY, null);
        }

        var admitted = new AtomicReference<CallerAdmission>();
        var recorded = CallerAdmission.underAppendLock(request.projectRoot(), projectService, authorityResolver, request.provider(), request.connectionInstanceId(), admission -> {
            admitted.set(admission);
            return recordCancellation(request, admission);
        });
        if (recorded != CANCELLED) {
            return recorded;
        }

        // The lane closes after the lock is released, because closing it takes the same lock, which is not reentrant.
        // A repeated cancel closes it too: an earlier attempt may have recorded the task and failed before this step.
        // A failure here fails the call: reporting success with the lane still open left the agent with a lane it had
        // been told was cancelled
        try {
            var admission = admitted.get();
            closeLane(admission.location().openCoordinationStore(), admission.identity(), admission.binding());
            return CANCELLED;
        } catch (Exception ex) {
            return AgentFailures.internal(request.projectRoot(), "lane.cancel", ex, null);
        }
    }

    // endregion

    // region Task

    /**
     * Records the caller's task as cancelled, under the project append lock, so that two concurrent cancels append it
     * once: the second finds the first's {@code TASK_CANCELLED} and records nothing.
     *
     * @param request   the request
     * @param admission the admitted caller
     * @return {@link #CANCELLED} when the task is now cancelled, or the refusal or failure
     */
    private static AgentResponse recordCancellation(CancelTaskRequest request, CallerAdmission admission) {
        var binding = admission.binding();
        var identity = admission.identity();
        var callerNodeId = identity.nodeId();
        var callerSupervisorId = binding.supervisorId();
        var callerWorkerId = binding.workerId();
        try {
            var store = admission.location().openCoordinationStore();
            var taskId = binding.taskId();
            // Only an integrated task is refused: one that is still integrating has no outcome yet
            if (store.taskCompletionProjection().taskState(taskId) == TaskCompletionState.INTEGRATED) {
                return new AgentResponse(AgentStatus.BLOCKED, AgentReason.TASK_NOT_READY, AgentNextAction.WAIT, Map.of("reason", "task_not_cancellable"));
            }

            if (isTaskCancelled(store, taskId)) {
                return CANCELLED;
            }

            List<CapabilityRequestRecord> ownRequests = store.capabilityRequestProjection().findAllForRequester(callerNodeId).stream()
                    .filter(req -> req.matchesRequester(callerNodeId, callerSupervisorId, callerWorkerId)).toList();
            var payload = request.reason().trim().getBytes(StandardCharsets.UTF_8);

            // 1. Append TASK_CANCELLATION_REQUESTED
            store.append(taskId, PredictionEventType.TASK_CANCELLATION_REQUESTED, callerNodeId, payload, identity);

            // 2. Append TASK_CANCELLED
            store.append(taskId, PredictionEventType.TASK_CANCELLED, callerNodeId, payload, identity);

            // 3. Withdraw this caller's bindings, in whatever state (ADR-0092). A consumer that
            //    is gone must not hold the owner: the owner's work is integrated when every
            //    binding that still counts has checked it, and this one no longer counts. A gate
            //    here used to refuse the cancellation until the consumer had validated, which a
            //    consumer that disagrees with the contract cannot do.
            for (CapabilityRequestRecord req : ownRequests) {
                if (req.state().bindsLanes()) {
                    var withdrawn = new CapabilityRequestPayload(req.handle(), req.capability(), req.requesterNodeId(), req.ownerNodeId(), req.authorityLineageId(), req.contract(),
                            CapabilityLifecycleState.SUPERSEDED, "REQUESTER_LANE_CANCELLED", req.contractRevision());
                    store.append(taskId, PredictionEventType.CAPABILITY_REQUEST_SUPERSEDED, callerNodeId, withdrawn.encode(), identity);
                }
            }

            // 4. Invalidate capability dependencies provided by this cancelled task
            store.append(taskId, PredictionEventType.DEPENDENCY_INVALIDATED, callerNodeId, ("invalidated:" + callerWorkerId).getBytes(StandardCharsets.UTF_8), identity);

            // 5. Release ownership claims if active
            var coordProj = store.coordinationProjection();
            for (var entry : coordProj.ownerships().entrySet()) {
                var claim = entry.getValue();
                if (callerNodeId.equals(claim.ownerNodeId()) && taskId.equals(claim.taskId())) {
                    CoordinationCommand relCmd = CoordinationCommand.create(UUID.randomUUID(),
                            store.projectId(),
                            claim.taskId(),
                            PredictionEventType.OWNERSHIP_RELEASED,
                            identity.nodeId(),
                            claim.encoded(),
                            identity);
                    store.append(taskId, PredictionEventType.OWNERSHIP_RELEASED, callerNodeId, relCmd.encoded(), identity);
                }
            }

            // 6. Finalize provider session with cancellation outcome
            store.append(taskId, PredictionEventType.SESSION_FINALIZED, callerNodeId, ("session_cancelled:" + binding.sessionId()).getBytes(StandardCharsets.UTF_8), identity);
            return CANCELLED;
        } catch (Exception ex) {
            return AgentFailures.internal(request.projectRoot(), "lane.cancel", ex, null);
        }
    }

    // endregion

    // region Lane

    /**
     * Cancels the lane of the admitted caller. A session that never announced a lane has none to
     * close, and a lane that is already cancelled is left as it is.
     *
     * @param store    the coordination store
     * @param identity this computer
     * @param binding  the caller's binding
     * @throws Exception when the cancellation cannot be appended
     */
    private static void closeLane(PredictionEventStore store, NodeIdentity identity, ProviderSessionBindingService.Binding binding) throws Exception {
        var participant = WorkspaceCollaborationService.participantHandle(binding.sessionId());
        var state = store.collaborationProjection().participantState(participant);
        if (state.isPresent() && state.get() != Participant.State.CANCELLED) {
            new WorkIntentService(store, identity).cancel(participant);
        }
    }

    /**
     * Tells whether the log records the task as cancelled.
     *
     * @param store  the coordination store
     * @param taskId the caller's task
     * @return whether a {@code TASK_CANCELLED} entry names the task
     */
    private static boolean isTaskCancelled(PredictionEventStore store, UUID taskId) {
        return store.events().stream().anyMatch(event -> event.predictionId().equals(taskId) && event.type() == PredictionEventType.TASK_CANCELLED);
    }

    // endregion

    // region Types

    /**
     * Request payload for ambient task cancellation.
     *
     * @param projectRoot          control project root path
     * @param provider             provider identifier
     * @param connectionInstanceId connection instance identifier
     * @param reason               cancellation reason string (bounded 1-1000 characters)
     */
    public record CancelTaskRequest(Path projectRoot, String provider, String connectionInstanceId, String reason) {

        /**
         * Validates non-null core parameters.
         */
        public CancelTaskRequest {
            Objects.requireNonNull(projectRoot, "projectRoot");
            Objects.requireNonNull(provider, "provider");
            Objects.requireNonNull(connectionInstanceId, "connectionInstanceId");
        }
    }

    // endregion
}

