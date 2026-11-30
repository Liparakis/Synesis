package org.synesis.workspace.application.workspace;

import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import org.synesis.workspace.agent.AgentNextAction;
import org.synesis.workspace.agent.AgentReason;
import org.synesis.workspace.agent.AgentResponse;
import org.synesis.workspace.agent.AgentStatus;
import org.synesis.workspace.agent.AgentWorkspaceGuidance;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.provider.ProviderApplicationService;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;

/**
 * Provides the single authoritative readiness predicate shared by session, read, mutation, command,
 * and next-action operations.
 *
 * <p>The predicate resolves the exact provider connection binding before inspecting its worktree. It deliberately
 * never selects a newest binding, because concurrent provider connections may own different workers. Only a
 * {@code BOUND} binding whose worktree passed verification is ready, and every failure to decide is a refusal.</p>
 *
 * @since 1.0
 */
public final class WorkspaceReadinessService {

    // region Constants

    /**
     * The only binding status that may act.
     */
    private static final String BOUND = "BOUND";

    /**
     * The trust state of a worktree whose provider trust has already been verified.
     */
    private static final String TRUST_VERIFIED = "VERIFIED";

    /**
     * Internal reason: the worktree generation no longer matches the control checkout.
     */
    private static final String GENERATION_MISMATCH = "WORKSPACE_GENERATION_MISMATCH";

    /**
     * Internal reason: the provider's configuration conflicts with what the project expects.
     */
    private static final String CONFIGURATION_CONFLICT = "PROVIDER_CONFIGURATION_CONFLICT";

    /**
     * Internal reason: the binding was not active, or changed while its trust was being verified.
     */
    private static final String SESSION_NOT_ACTIVE = "SESSION_NOT_ACTIVE";

    /**
     * Internal reason: the binding could not be read again after its trust was verified.
     */
    private static final String BINDING_RELOAD_FAILED = "BINDING_RELOAD_FAILED";

    // endregion

    // region Fields

    /**
     * Finds the exact binding and verifies its worktree.
     */
    private final ProviderSessionBindingService bindingService;

    /**
     * Decides whether the provider is admitted to work in the project.
     */
    private final ProviderApplicationService providerService;

    // endregion

    // region Constructors

    /**
     * Creates a readiness service with the default binding service.
     */
    public WorkspaceReadinessService() {
        this(new ProviderSessionBindingService());
    }

    /**
     * Creates a readiness service with an explicit binding service.
     *
     * @param bindingService binding and worktree service
     */
    public WorkspaceReadinessService(ProviderSessionBindingService bindingService) {
        this.bindingService = Objects.requireNonNull(bindingService, "bindingService");
        this.providerService = new ProviderApplicationService();
    }

    // endregion

    // region Public methods

    /**
     * Builds the response for a project or session that is not ready to be inspected at all.
     *
     * @return retry response asking the caller to ensure its session
     */
    public static AgentResponse workspaceNotReady() {
        return new AgentResponse(AgentStatus.RETRY_REQUIRED, AgentReason.WORKSPACE_NOT_READY, AgentNextAction.ENSURE_SESSION, null);
    }

    /**
     * Builds the response for a target that exists in the control checkout but not in the assigned
     * worktree.
     *
     * @param controlRoot      control checkout
     * @param assignedWorktree assigned worktree
     * @return blocked response with relaunch guidance
     */
    public static AgentResponse workspaceMismatch(Path controlRoot, Path assignedWorktree) {
        return new AgentResponse(AgentStatus.BLOCKED,
                AgentReason.WORKSPACE_MISMATCH,
                null,
                new AgentWorkspaceGuidance(controlRoot.toString(),
                        assignedWorktree.toString(),
                        "The target exists in the control checkout, not this assigned worktree. Stop native mutations and relaunch the provider from assignedWorktree."));
    }

    /**
     * Resolves and verifies the workspace for one provider connection.
     *
     * @param location             initialized project location
     * @param provider             stable provider identifier
     * @param connectionInstanceId provider connection identity
     * @return readiness result containing the exact binding when ready
     */
    public ReadinessResult assess(ProjectLocation location, String provider, String connectionInstanceId) {
        return assess(location, provider, connectionInstanceId, false, false, null);
    }

    /**
     * Resolves a mutation workspace, permitting a stale control base only when the exact target is
     * still owned by this binding's active collaboration claim.
     *
     * @param location             initialized project location
     * @param provider             stable provider identifier
     * @param connectionInstanceId provider connection identity
     * @param relativePath         repository-relative mutation target
     * @return readiness result containing the exact binding when ready
     */
    public ReadinessResult assessMutation(ProjectLocation location, String provider, String connectionInstanceId, String relativePath) {
        return assess(location, provider, connectionInstanceId, false, false, Objects.requireNonNull(relativePath, "relativePath"));
    }

    /**
     * Resolves a no-change lane while allowing a clean control-base advance.
     *
     * <p>The ordinary readiness predicate remains fail-closed for mutation and command operations. A no-change
     * completion does not mutate the repository, so a clean assigned worktree can remain usable after another lane
     * advances the control checkout.</p>
     *
     * @param location             initialized project location
     * @param provider             stable provider identifier
     * @param connectionInstanceId provider connection identity
     * @return readiness result containing the exact binding when ready
     */
    public ReadinessResult assessNoChange(ProjectLocation location, String provider, String connectionInstanceId) {
        return assess(location, provider, connectionInstanceId, true, false, null);
    }

    /**
     * Resolves a completion-only lane whose clean worker HEAD may contain a committed descendant of
     * the admission base.
     *
     * <p>This path is intentionally narrower than ordinary readiness: it is used to project completion and publish an
     * immutable snapshot, while ordinary reads, patches, and commands remain generation-strict.</p>
     *
     * @param location             initialized project location
     * @param provider             stable provider identifier
     * @param connectionInstanceId provider connection identity
     * @return readiness result containing the exact binding when ready
     */
    public ReadinessResult assessCompletion(ProjectLocation location, String provider, String connectionInstanceId) {
        return assess(location, provider, connectionInstanceId, true, true, null);
    }

    // endregion

    // region Predicate

    /**
     * Runs the readiness predicate in one of its four strengths.
     *
     * @param location                 initialized project location
     * @param provider                 stable provider identifier
     * @param connectionInstanceId     provider connection identity
     * @param allowControlBaseAdvance  whether a clean worktree may stay on a base the control checkout has left
     * @param allowCommittedGeneration whether a clean committed descendant of the admission base is accepted
     * @param mutationPath             the mutation target whose active claim may carry a stale base, or {@code null}
     * @return readiness result containing the exact binding when ready
     */
    private ReadinessResult assess(ProjectLocation location, String provider, String connectionInstanceId, boolean allowControlBaseAdvance, boolean allowCommittedGeneration, String mutationPath) {
        try {
            var providerAdmission = providerService.assessWorkAdmission(location, provider);
            if (!providerAdmission.admitted()) {
                return unavailableProvider(provider, providerAdmission.status());
            }

            var found = bindingService.find(location, provider, connectionInstanceId);
            if (found.isEmpty()) {
                return unavailable(AgentReason.SESSION_NOT_READY, "SESSION_NOT_READY");
            }

            var binding = found.get();
            if (CONFIGURATION_CONFLICT.equals(binding.lastSeenState())) {
                return unavailable(AgentReason.PROVIDER_CONFIGURATION_CONFLICT, CONFIGURATION_CONFLICT);
            }

            if (binding.worktreePath() == null && binding.lastSeenDetail() != null) {
                return allocationNeedsPerson(binding);
            }

            if (!BOUND.equals(binding.status()) || binding.worktreePath() == null) {
                return unavailable(AgentReason.WORKSPACE_STALE, SESSION_NOT_ACTIVE);
            }

            var worktree = Path.of(binding.worktreePath()).toAbsolutePath().normalize();
            var workspaceCheck = allowCommittedGeneration ? bindingService.verifyCompletionWorkspace(location, binding, worktree)
                    : allowControlBaseAdvance ? bindingService.verifyNoChangeWorkspace(location, binding, worktree) : bindingService.verifyWorkspace(location, binding, worktree);
            // Unclaimed reads and commands remain subject to the current control-base check
            workspaceCheck = bindingService.continueAfterControlBaseAdvance(location, binding, worktree, workspaceCheck, mutationPath);
            if (!workspaceCheck.verified()) {
                return unavailable(AgentReason.WORKSPACE_STALE, workspaceCheck.code());
            }

            if (TRUST_VERIFIED.equals(binding.providerTrustState())) {
                return new ReadinessResult(true, binding, worktree, null, "WORKSPACE_VERIFIED");
            }

            var trust = bindingService.verifyWorkspaceTrust(location, provider, binding.sessionId(), worktree);
            if (!trust.verified()) {
                return unavailable(AgentReason.WORKSPACE_STALE, trust.code());
            }

            return reloaded(location, provider, connectionInstanceId, binding, worktree);
        } catch (Exception failure) {
            return unavailable(AgentReason.WORKSPACE_NOT_READY, "WORKSPACE_UNVERIFIED");
        }
    }

    /**
     * Reads the binding again after its trust was recorded, and accepts it only as the same live session on the same
     * worktree that was verified. A binding ended, replaced or moved in between was never verified, so it is refused.
     *
     * @param location             initialized project location
     * @param provider             stable provider identifier
     * @param connectionInstanceId provider connection identity
     * @param verified             the binding whose worktree was verified
     * @param worktree             the verified worktree
     * @return the ready result over the reloaded binding, or the refusal
     * @throws ProviderSessionBindingService.BindingException when the binding cannot be read
     */
    private ReadinessResult reloaded(ProjectLocation location, String provider, String connectionInstanceId, ProviderSessionBindingService.Binding verified, Path worktree)
            throws ProviderSessionBindingService.BindingException {
        var found = bindingService.find(location, provider, connectionInstanceId);
        if (found.isEmpty()) {
            return unavailable(AgentReason.WORKSPACE_STALE, BINDING_RELOAD_FAILED);
        }

        var binding = found.get();
        if (!BOUND.equals(binding.status()) || binding.worktreePath() == null || !binding.sessionId().equals(verified.sessionId())
                || !Path.of(binding.worktreePath()).toAbsolutePath().normalize().equals(worktree)) {
            return unavailable(AgentReason.WORKSPACE_STALE, SESSION_NOT_ACTIVE);
        }

        return new ReadinessResult(true, binding, worktree, null, "WORKSPACE_VERIFIED");
    }

    // endregion

    // region Refusals

    /**
     * A refusal that asks the caller to ensure its session again.
     *
     * @param reason         public reason
     * @param internalReason bounded internal classification
     * @return the unready result
     */
    private static ReadinessResult unavailable(AgentReason reason, String internalReason) {
        var shown = GENERATION_MISMATCH.equals(internalReason) ? AgentReason.WORKSPACE_GENERATION_CHANGED : reason;
        var response = new AgentResponse(AgentStatus.RETRY_REQUIRED, shown, AgentNextAction.ENSURE_SESSION, null);
        return new ReadinessResult(false, null, null, response, internalReason);
    }

    /**
     * A worktree that could not be allocated for a reason a person must fix, such as replication settings this computer
     * cannot read (ADR-0098). The next ensure retries the allocation, but retrying alone cannot succeed, so the agent is
     * told to stop and pass the detail on. No computer or mirror answering is not such a reason: the lane then starts
     * from this computer's own main.
     *
     * @param binding the binding whose allocation failed
     * @return the unready result naming the failure
     */
    private static ReadinessResult allocationNeedsPerson(ProviderSessionBindingService.Binding binding) {
        var code = Objects.requireNonNullElse(binding.lastSeenState(), "WORKSPACE_ALLOCATION_FAILED");
        var response = new AgentResponse(AgentStatus.BLOCKED, AgentReason.WORKSPACE_NOT_READY, AgentNextAction.REQUEST_HUMAN_HELP, Map.of("diagnostic", code, "detail", binding.lastSeenDetail()));
        return new ReadinessResult(false, null, null, response, code);
    }

    /**
     * A refusal for a provider that is not admitted to work in the project.
     *
     * @param provider provider identifier
     * @param status   the provider's admission status
     * @return the unready result
     */
    private static ReadinessResult unavailableProvider(String provider, String status) {
        var response = new AgentResponse(AgentStatus.BLOCKED, AgentReason.PROVIDER_INTEGRATION_REQUIRED, AgentNextAction.REQUEST_HUMAN_HELP, Map.of("provider", provider, "status", status));
        return new ReadinessResult(false, null, null, response, "PROVIDER_INTEGRATION_REQUIRED");
    }

    // endregion
}
