package org.synesis.workspace.application.provider.session;

import java.util.Objects;
import java.util.function.Predicate;

import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.provider.ProviderBindingStatus;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.infrastructure.digest.Sha256;

/**
 * Resolves one exact provider connection to its authenticated session binding. A connection matches only by the
 * fingerprint of its connection evidence, never by session ID or recency: a session ID is written into the lane's
 * worktree marker and binding files, so accepting it as a connection would let anyone who read it act as that session.
 * A session with a terminal fence in the log is refused whatever its binding file says.
 */
public final class SessionAuthorityResolver {

    // region Fields

    /**
     * The bindings sessions are resolved from.
     */
    private final ProviderSessionBindingService bindingService;

    // endregion

    // region Constructors

    /**
     * Creates a resolver backed by the supplied binding service.
     *
     * @param bindingService binding service
     */
    public SessionAuthorityResolver(ProviderSessionBindingService bindingService) {
        this.bindingService = Objects.requireNonNull(bindingService, "bindingService");
    }

    // endregion

    // region Public methods

    /**
     * Resolves an exact active binding; never falls back to a latest provider binding.
     *
     * @param location             project location
     * @param provider             provider ID
     * @param connectionInstanceId exact connection ID
     * @return active binding
     * @throws Exception when the binding cannot be resolved
     */
    public ProviderSessionBindingService.Binding resolve(ProjectLocation location, String provider, String connectionInstanceId) throws Exception {
        return resolveExact(location, provider, connectionInstanceId, status -> status == ProviderBindingStatus.BOUND);
    }

    /**
     * Resolves an exact terminal completed binding for an idempotent completion retry. This never
     * grants mutation authority; it only permits the caller that owns the recorded connection to
     * retrieve its durable result.
     *
     * @param location             project location
     * @param provider             provider ID
     * @param connectionInstanceId exact connection ID
     * @return completed binding
     * @throws Exception when no exact completed binding exists
     */
    public ProviderSessionBindingService.Binding resolveCompleted(ProjectLocation location, String provider, String connectionInstanceId) throws Exception {
        return resolveExact(location, provider, connectionInstanceId, status -> status == ProviderBindingStatus.COMPLETED);
    }

    /**
     * Resolves an exact binding for review-only coordination authority.
     *
     * <p>A completed lane may still act on a grant targeted to its stable
     * participant so it can review a sibling lane in the same WorkGroup.  This method does not reopen
     * the lane for workspace reads or mutations; the consuming operation must still enforce the grant
     * participant, intent, and epoch.</p>
     *
     * @param location             initialized project
     * @param provider             provider ID
     * @param connectionInstanceId exact connection evidence
     * @return exact bound or completed binding
     * @throws Exception when no exact review authority exists
     */
    public ProviderSessionBindingService.Binding resolveReview(ProjectLocation location, String provider, String connectionInstanceId) throws Exception {
        return resolveExact(location, provider, connectionInstanceId, ProviderBindingStatus::isBoundOrCompleted);
    }

    /**
     * Reloads an active binding by its exact session ID, for an in-process caller that already authenticated the
     * session another way (a provider hook's own evidence, an operator's CLI, or a connection resolved through
     * {@link #resolve}). A value taken from MCP or HTTP input must never reach this method.
     *
     * @param location  project location
     * @param provider  provider ID
     * @param sessionId exact session ID
     * @return active binding
     * @throws Exception {@code SESSION_NOT_FOUND} or {@code SESSION_TERMINAL}, or when state cannot be read
     */
    public ProviderSessionBindingService.Binding resolveAuthenticatedSession(ProjectLocation location, String provider, String sessionId) throws Exception {
        Objects.requireNonNull(sessionId, "sessionId");
        return resolveMatching(location, provider, candidate -> sessionId.equals(candidate.sessionId()), status -> status == ProviderBindingStatus.BOUND);
    }

    // endregion

    // region Helpers

    /**
     * The connection evidence is hashed as given (no trimming and no fallback nonce, unlike
     * {@code ProviderSessionBindingService.ensure}), and the status is compared ignoring case, as
     * every resolver here always has.
     *
     * @param location             the project
     * @param provider             the provider ID
     * @param connectionInstanceId the exact connection ID
     * @param acceptedStatus       which binding states this resolution accepts
     * @return the binding
     * @throws Exception {@code SESSION_NOT_FOUND} or {@code SESSION_TERMINAL}, or when state cannot be read
     */
    private ProviderSessionBindingService.Binding resolveExact(ProjectLocation location, String provider, String connectionInstanceId, Predicate<ProviderBindingStatus> acceptedStatus) throws Exception {
        Objects.requireNonNull(connectionInstanceId, "connectionInstanceId");
        var fingerprint = Sha256.hex(connectionInstanceId);
        return resolveMatching(location, provider, candidate -> fingerprint.equals(candidate.providerInstanceFingerprint()), acceptedStatus);
    }

    /**
     * Returns the first binding of the provider that the identity names and that is in an accepted state, refusing a
     * session fenced as terminal.
     *
     * @param location       the project
     * @param provider       the provider ID
     * @param identity       which binding the caller names
     * @param acceptedStatus which binding states this resolution accepts
     * @return the binding
     * @throws Exception {@code SESSION_NOT_FOUND} or {@code SESSION_TERMINAL}, or when state cannot be read
     */
    private ProviderSessionBindingService.Binding resolveMatching(ProjectLocation location, String provider, Predicate<ProviderSessionBindingService.Binding> identity, Predicate<ProviderBindingStatus> acceptedStatus) throws Exception {
        Objects.requireNonNull(location, "location");
        Objects.requireNonNull(provider, "provider");
        var binding = bindingService.list(location, provider).stream()
                .filter(identity)
                .filter(candidate -> acceptedStatus.test(ProviderBindingStatus.parseIgnoreCase(candidate.status()))).findFirst().orElseThrow(() -> new IllegalStateException("SESSION_NOT_FOUND"));

        if (bindingService.isSessionTerminal(location, binding.sessionId())) {
            throw new IllegalStateException("SESSION_TERMINAL");
        }

        return binding;
    }

    // endregion
}
