package org.synesis.workspace.application.agent.session;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.synesis.workspace.agent.AgentFailures;
import org.synesis.workspace.agent.AgentNextAction;
import org.synesis.workspace.agent.AgentReason;
import org.synesis.workspace.agent.AgentResponse;
import org.synesis.workspace.agent.AgentStatus;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.provider.ProviderApplicationService;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.application.provider.continuity.ManagedAttachmentRecord;
import org.synesis.workspace.application.provider.continuity.ManagedAttachmentService;
import org.synesis.workspace.application.provider.continuity.ProviderContinuityMode;
import org.synesis.workspace.application.workspace.WorkspaceReadinessService;
import org.synesis.workspace.lifecycle.RepositoryPortabilityService;

/**
 * Resolves and establishes provider session context ambiently for agent transports.
 *
 * <p>This service translates caller inputs (control project root, provider, connection-instance ID) into a verified,
 * project-scoped provider session binding with an allocated isolated worktree. Every check fails closed: a root that is
 * not a control checkout, a provider that is not admitted, a managed attachment that is not active, or a workspace that
 * fails the shared readiness predicate refuses the session. Internal diagnostic details (IDs, commit SHAs, worktree
 * paths) are retained in the internal {@link AgentSessionContext} and are strictly omitted from the concise
 * {@link AgentResponse}.</p>
 *
 * @since 1.0
 */
public final class AgentSessionService {

    // region Constants

    /**
     * The descriptor whose presence marks a Synesis control project root.
     */
    private static final String PROJECT_DESCRIPTOR = ".synesis/project.json";

    /**
     * The path segment of every assigned worktree, which must never be used as a control root.
     */
    private static final String ASSIGNED_WORKTREES = "/.synesis/local/worktrees/";

    /**
     * The readiness reason that has a public refusal of its own.
     */
    private static final String CONFIGURATION_CONFLICT = "PROVIDER_CONFIGURATION_CONFLICT";

    /**
     * The verification state of a worktree the binding service has verified.
     */
    private static final String VERIFIED = "VERIFIED";

    /**
     * Binding refusal code: the session has been terminalized.
     */
    private static final String SESSION_TERMINAL = "SESSION_TERMINAL";

    /**
     * Binding refusal code: the lane has ended but the session still holds open authority, listed comma-separated in
     * the message.
     */
    private static final String SESSION_AUTHORITY_OPEN = "SESSION_AUTHORITY_OPEN";

    /**
     * Binding refusal code: the worktree holds unpublished work and the control base moved.
     */
    private static final String WORKSPACE_STALE_DIRTY = "WORKSPACE_STALE_DIRTY";

    /**
     * The instruction shown with {@link #SESSION_AUTHORITY_OPEN}.
     */
    private static final String AUTHORITY_OPEN_INSTRUCTION = "This session's lane has ended, but it still holds what openAuthority lists. Call get_next_action and finish that first; "
            + "then call ensure_session again to start a fresh session for your next task.";

    /**
     * The instruction shown with {@link #WORKSPACE_STALE_DIRTY}. The refusal left the binding and its worktree exactly
     * as they were, and the lane is still the agent's to finish; sent to a person, the agent stopped (s5-run8).
     */
    private static final String STALE_DIRTY_INSTRUCTION = "Your worktree holds work that is not yet published, and this computer's main has moved where Synesis cannot carry that work across safely, "
            + "so your session, lane and worktree were left exactly as they were and nothing was lost. No person is needed. "
            + "Call get_next_action and follow the action it projects for your lane; call ensure_session again only once that lane has ended.";

    // endregion

    // region Fields

    /**
     * Locates the control project.
     */
    private final ProjectApplicationService projectService;

    /**
     * Decides whether the provider is admitted to work in the project.
     */
    private final ProviderApplicationService providerService;

    /**
     * Finds and ensures the exact provider session binding and its worktree.
     */
    private final ProviderSessionBindingService bindingService;

    /**
     * The shared readiness predicate, over the same binding service.
     */
    private final WorkspaceReadinessService readinessService;

    /**
     * Checks that the repository can be checked out into an isolated worktree.
     */
    private final RepositoryPortabilityService portabilityService;

    // endregion

    // region Constructors

    /**
     * Creates an agent session service using default application services.
     */
    public AgentSessionService() {
        this(new ProjectApplicationService(), new ProviderSessionBindingService());
    }

    /**
     * Creates an agent session service with explicit application services.
     *
     * @param projectService application service for project location and discovery
     * @param bindingService application service for provider session binding and worktrees
     */
    public AgentSessionService(ProjectApplicationService projectService, ProviderSessionBindingService bindingService) {
        this.projectService = Objects.requireNonNull(projectService, "projectService");
        this.providerService = new ProviderApplicationService();
        this.bindingService = Objects.requireNonNull(bindingService, "bindingService");
        this.readinessService = new WorkspaceReadinessService(this.bindingService);
        this.portabilityService = new RepositoryPortabilityService();
    }

    // endregion

    // region Public methods

    /**
     * Resolves and verifies the ambient session context internally.
     *
     * @param request session resolution parameters
     * @return verified internal session context
     * @throws Exception if project location, session binding, or worktree verification fails
     */
    public AgentSessionContext resolveSessionContext(SessionResolutionRequest request) throws Exception {
        Objects.requireNonNull(request, "request");
        var root = request.projectRoot().toAbsolutePath().normalize();
        if (!Files.exists(root) || !Files.isDirectory(root)) {
            throw new IllegalArgumentException("Project root path does not exist or is not a directory: " + root);
        }

        if (!Files.exists(root.resolve(PROJECT_DESCRIPTOR))) {
            throw new IllegalStateException("Not a Synesis project root: " + root);
        }

        if (root.toString().replace('\\', '/').contains(ASSIGNED_WORKTREES)) {
            throw new IllegalStateException("Assigned worktree path cannot be used as control project root");
        }

        if (Files.isRegularFile(root.resolve(".git"))) {
            throw new IllegalStateException("Linked Git worktree cannot be used as control project root");
        }

        var location = projectService.locate(root);
        if (!portabilityService.preflight(root).portable()) {
            throw AgentSessionFailure.of(AgentSessionFailure.Code.REPOSITORY_NOT_PORTABLE);
        }

        if (!providerService.assessWorkAdmission(location, request.provider()).admitted()) {
            throw AgentSessionFailure.of(AgentSessionFailure.Code.PROVIDER_INTEGRATION_REQUIRED);
        }

        if (request.managedAdmission()) {
            var managedBinding = bindingService.find(location, request.provider(), request.connectionInstanceId()).orElseThrow(() -> new IllegalStateException("managed_binding_missing"));
            var managed = ManagedAttachmentService.storeFor(location, managedBinding.sessionId()).read().orElseThrow(() -> new IllegalStateException("managed_attachment_missing"));
            if (managed.mode() != ProviderContinuityMode.MANAGED_CONTINUITY || managed.status() != ManagedAttachmentRecord.Status.ACTIVE) {
                throw new IllegalStateException("managed_attachment_not_active");
            }
        }

        var ensured = bindingService.ensure(location, request.provider(), request.connectionInstanceId()).binding();
        var readiness = bindingService.hasActiveNoChangeIntent(location, ensured) ? readinessService.assessNoChange(location, request.provider(), request.connectionInstanceId())
                : readinessService.assess(location, request.provider(), request.connectionInstanceId());
        if (!readiness.ready()) {
            if (CONFIGURATION_CONFLICT.equals(readiness.internalReason())) {
                throw AgentSessionFailure.of(AgentSessionFailure.Code.PROVIDER_CONFIGURATION_CONFLICT);
            }

            throw AgentSessionFailure.workspaceNotReady(readiness);
        }

        // A ready result always carries a BOUND binding: the readiness predicate refuses every other status
        var binding = readiness.binding();
        if (!VERIFIED.equalsIgnoreCase(binding.verificationState())) {
            throw new IllegalStateException("Worktree verification failed for session: " + binding.sessionId());
        }

        var worktreePath = binding.worktreePath() != null ? Path.of(binding.worktreePath()).toAbsolutePath().normalize() : null;
        var isolated = worktreePath != null && !worktreePath.equals(root);
        return new AgentSessionContext(binding.projectId(),
                binding.nodeId(),
                binding.sessionId(),
                binding.supervisorId(),
                binding.workerId(),
                worktreePath,
                binding.branch(),
                binding.baseCommit(),
                ensured.providerTrustState(),
                0,
                isolated,
                binding);
    }

    /**
     * Executes the {@code synesis.ensure_session} operation, returning a concise agent response.
     *
     * @param request session resolution parameters
     * @return concise agent response (status ready, retry_required, blocked, or failed)
     */
    public AgentResponse ensureSession(SessionResolutionRequest request) {
        try {
            var context = resolveSessionContext(request);
            var workspaceState = context.isIsolatedWorkspace() ? "isolated" : "ready";
            return context.worktreePath() == null ? AgentResponse.ready(workspaceState, context.pendingCount())
                    : AgentResponse.ready(workspaceState, context.pendingCount(), context.worktreePath().toString());
        } catch (IllegalArgumentException ex) {
            return AgentResponse.blocked(AgentReason.INVALID_PATH);
        } catch (AgentSessionFailure ex) {
            return failureResponse(ex);
        } catch (IllegalStateException ex) {
            return workspaceNotReady(null);
        } catch (ProviderSessionBindingService.BindingException ex) {
            return bindingRefusal(request, ex);
        } catch (Exception ex) {
            return AgentFailures.internal(request.projectRoot(), "session.ensure", ex, null);
        }
    }

    // endregion

    // region Refusals

    /**
     * Answers a binding refusal by its code.
     *
     * @param request the session request
     * @param ex      the refusal
     * @return the public answer
     */
    private static AgentResponse bindingRefusal(SessionResolutionRequest request, ProviderSessionBindingService.BindingException ex) {
        var code = ex.code();
        if (SESSION_TERMINAL.equals(code)) {
            return new AgentResponse(AgentStatus.COMPLETED, null, null, Map.of("state", SESSION_TERMINAL));
        }

        if (AgentResponse.SESSION_TERMINAL_STATE_UNAVAILABLE.equals(code)) {
            return AgentResponse.sessionTerminalStateUnavailable(ex);
        }

        if (SESSION_AUTHORITY_OPEN.equals(code)) {
            return new AgentResponse(AgentStatus.BLOCKED, AgentReason.POLICY_DENIED, AgentNextAction.RETRY, Map.of("reason", SESSION_AUTHORITY_OPEN, "openAuthority",
                    List.of(ex.getMessage().split(",")), "instruction", AUTHORITY_OPEN_INSTRUCTION));
        }

        if (WORKSPACE_STALE_DIRTY.equals(code)) {
            return new AgentResponse(AgentStatus.BLOCKED, AgentReason.WORKSPACE_STALE, AgentNextAction.RETRY, Map.of("reason", WORKSPACE_STALE_DIRTY, "instruction", STALE_DIRTY_INSTRUCTION));
        }

        // The code alone left nothing to diagnose when a session could not be bound once in a real run
        return AgentFailures.internal(request.projectRoot(), "session.bind", ex, Map.of("reason", code));
    }

    /**
     * Answers a refusal that has a public reason of its own.
     *
     * @param failure the refusal
     * @return the public answer
     */
    private static AgentResponse failureResponse(AgentSessionFailure failure) {
        return switch (failure.code()) {
            case REPOSITORY_NOT_PORTABLE -> new AgentResponse(AgentStatus.BLOCKED, AgentReason.REPOSITORY_NOT_PORTABLE, AgentNextAction.REQUEST_HUMAN_HELP, null);
            case PROVIDER_INTEGRATION_REQUIRED -> new AgentResponse(AgentStatus.BLOCKED, AgentReason.PROVIDER_INTEGRATION_REQUIRED, AgentNextAction.REQUEST_HUMAN_HELP, null);
            case PROVIDER_CONFIGURATION_CONFLICT -> new AgentResponse(AgentStatus.BLOCKED, AgentReason.PROVIDER_CONFIGURATION_CONFLICT, AgentNextAction.REQUEST_HUMAN_HELP, Map.of("diagnostic", CONFIGURATION_CONFLICT));
            case WORKSPACE_NOT_READY -> failure.answer() != null ? failure.answer() : workspaceNotReady(failure.diagnostic());
        };
    }

    /**
     * The answer for a workspace that is not ready: ensure the session again.
     *
     * @param diagnostic code-shaped diagnostic, or {@code null} for none
     * @return a retry response naming {@code ensure_session}
     */
    private static AgentResponse workspaceNotReady(String diagnostic) {
        return new AgentResponse(AgentStatus.RETRY_REQUIRED, AgentReason.WORKSPACE_NOT_READY, AgentNextAction.ENSURE_SESSION, diagnostic == null ? null : Map.of("diagnostic", diagnostic));
    }

    // endregion
}
