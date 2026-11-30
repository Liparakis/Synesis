package org.synesis.workspace.application.provider;

import java.io.IOException;
import java.io.Serial;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.synesis.coordination.persistence.ProjectAppendLock;

import org.synesis.link.identity.NodeIdentity;

import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.provider.session.ProviderSessionTerminalizationService;
import org.synesis.workspace.lifecycle.lease.SessionSuccessions;
import org.synesis.workspace.lifecycle.RepositoryPrivateStateService;

import static org.synesis.workspace.application.provider.ProviderBindingFile.fallbackEvidence;
import static org.synesis.workspace.application.provider.ProviderBindingFile.bindingPath;
import static org.synesis.workspace.application.provider.ProviderBindingFile.fingerprint;
import static org.synesis.workspace.application.provider.ProviderBindingFile.read;
import static org.synesis.workspace.application.provider.ProviderBindingFile.requireText;
import static org.synesis.workspace.application.provider.ProviderBindingFile.sessionsDirectory;
import static org.synesis.workspace.application.provider.ProviderBindingFile.write;
import static org.synesis.workspace.application.provider.ProviderSessionCoordinationFacts.authorizedRecoveryContinuation;
import static org.synesis.workspace.application.provider.ProviderSessionCoordinationFacts.laneEnded;
import static org.synesis.workspace.application.provider.ProviderSessionCoordinationFacts.hasActiveManagedAttachment;
import static org.synesis.workspace.application.provider.ProviderWorkspaceRefresh.controlAdvancedWithoutUnintegratedWorkerWork;
import static org.synesis.workspace.application.provider.ProviderWorkspaceRefresh.reallocatePreservingSession;
import static org.synesis.workspace.application.provider.ProviderWorkspaceRefresh.refreshClaimedDirtyWorkspace;
import static org.synesis.workspace.application.provider.ProviderWorkspaceRefresh.workspaceGenerationFresh;
import static org.synesis.workspace.application.provider.ProviderWorktreeAllocation.withWorktree;
import static org.synesis.workspace.application.provider.ProviderWorktreeGitFacts.currentCommit;
import static org.synesis.workspace.application.provider.ProviderWorktreeGitFacts.isWorktreeClean;
import static org.synesis.workspace.application.provider.ProviderWorktreeGitFacts.sameFilesystemObject;
import static org.synesis.workspace.application.provider.ProviderWorktreeGitFacts.verifyBinding;

/**
 * Creates and resumes project-scoped provider session bindings.
 *
 * <p>The binding is local, durable, and deliberately contains no private key,
 * provider credential, or conversation content. Provider-instance evidence is hashed before
 * persistence. An absent provider session identifier uses one project/provider fallback nonce and
 * is reported as a degraded fallback so it is not mistaken for independent chat identity.
 *
 * <p>This class owns the binding lifecycle and its public contract. The durable file format,
 * worktree allocation, Git facts, coordination facts, stale-workspace refresh, and workspace
 * verification are separate package-private classes ({@code ProviderBindingFile},
 * {@code ProviderWorktreeAllocation}, {@code ProviderWorktreeGitFacts},
 * {@code ProviderSessionCoordinationFacts}, {@code ProviderWorkspaceRefresh}, and
 * {@code ProviderWorkspaceVerification}); the public methods that expose them stay here so callers
 * keep one entry point. Every lookup is by exact identity: no operation falls back to the newest binding.
 *
 * @since 1.0
 */
public final class ProviderSessionBindingService {

    // region Constants

    /**
     * The binding schema this build writes.
     */
    static final int SCHEMA_VERSION = 2;

    /**
     * The length of a UUID's text form, which a session ID ends with when it carries its task identity.
     */
    private static final int UUID_TEXT_LENGTH = 36;

    // endregion

    // region Constructors

    /**
     * Creates a session binding service.
     */
    public ProviderSessionBindingService() {
    }

    // endregion

    // region Lifecycle

    /**
     * Ensures one idempotent binding for a provider instance.
     *
     * @param location         initialized project location
     * @param provider         stable provider identifier
     * @param instanceEvidence provider session/conversation key, or {@code null}
     * @return durable binding result
     * @throws BindingException when project identity or local state is invalid
     */
    public synchronized BindingResult ensure(ProjectLocation location, String provider, String instanceEvidence) throws BindingException {
        Objects.requireNonNull(location, "location");
        requireText(provider, "provider");
        try {
            // Runtime exclusions must exist before session-local state or a lane worktree can be created. Git visibility
            // is not ownership of any provider configuration file
            RepositoryPrivateStateService.ensure(location.root());
            var identity = location.loadOrCreateIdentity();
            var fingerprint = evidenceFingerprint(location, provider, instanceEvidence);
            var bindingPath = bindingPath(location, provider, fingerprint);
            var fallback = isBlank(instanceEvidence);
            if (Files.exists(bindingPath)) {
                var resumed = resumeExisting(location, identity, provider, fingerprint, bindingPath);
                if (resumed.isPresent()) {
                    return new BindingResult(resumed.get(), fallback);
                }
            }

            var fresh = persist(bindingPath, withWorktree(location, newBinding(location, identity, provider, fingerprint)));
            recordContinuation(location, provider, instanceEvidence, fresh);
            return new BindingResult(fresh, fallback);
        } catch (BindingException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new BindingException("SESSION_BINDING_FAILED", "Could not establish provider session", failure);
        }
    }

    /**
     * Records that a session's worktree was moved to the base of the combine lane it takes (ADR-0098 step 5, designer
     * item 26): while the lane is open the worktree is judged against that base, the other copy of {@code main}, and
     * not against this computer's control head. Written only once the worktree is there, so a refused move leaves the
     * binding as it was; a repeated call changes nothing.
     *
     * @param location initialized project location
     * @param binding  the session's binding
     * @param base     the combine's base, where the worktree now is
     * @throws BindingException when the binding is not bound to a worktree at {@code base}
     */
    public synchronized void recordCombineBase(ProjectLocation location, Binding binding, String base) throws BindingException {
        try {
            var bindingPath = bindingPath(location, binding.provider(), binding.providerInstanceFingerprint());
            var current = read(bindingPath);
            if (!current.sessionId().equals(binding.sessionId()) || current.state() != ProviderBindingStatus.BOUND || current.worktreePath() == null
                    || !base.equals(currentCommit(Path.of(current.worktreePath())))) {
                throw new BindingException("COMBINE_BINDING_NOT_READY", "The session's worktree is not at the combine's base");
            }

            if (!current.baseCommit().equals(base)) {
                persist(bindingPath, current.withBaseCommit(base));
            }
        } catch (BindingException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new BindingException("SESSION_BINDING_FAILED", "Could not record the combine's base", failure);
        }
    }

    /**
     * Marks one exact provider connection binding complete while preserving its worktree and audit
     * record. Resolution is by the caller's connection evidence; no provider-wide or latest-binding
     * fallback is permitted.
     *
     * @param location         initialized control project
     * @param provider         stable provider identifier
     * @param instanceEvidence exact provider connection identity
     * @return {@code true} when the binding was transitioned or was already complete
     * @throws BindingException when the exact binding cannot be read or persisted
     */
    public synchronized boolean complete(ProjectLocation location, String provider, String instanceEvidence) throws BindingException {
        Objects.requireNonNull(location, "location");
        requireText(provider, "provider");
        try {
            var bindingPath = bindingPath(location, provider, evidenceFingerprint(location, provider, instanceEvidence));
            if (!Files.isRegularFile(bindingPath)) {
                return false;
            }

            return completeIfIdle(location, read(bindingPath), bindingPath, null);
        } catch (Exception failure) {
            throw new BindingException("SESSION_COMPLETE_FAILED", "Could not complete provider connection binding", failure);
        }
    }

    /**
     * Marks one exact provider binding complete by its durable session ID.
     *
     * <p>This lookup is used after integration, when the immutable snapshot
     * carries the session identity but the original transient connection evidence is no longer
     * available. It never selects a latest or provider-wide binding.</p>
     *
     * @param location  initialized control project
     * @param provider  stable provider identifier
     * @param sessionId exact durable session identifier
     * @return {@code true} when the binding was transitioned or already complete
     * @throws BindingException when a matching binding is malformed or cannot be persisted
     */
    @SuppressWarnings("UnusedReturnValue")
    public synchronized boolean completeBySessionId(ProjectLocation location, String provider, String sessionId) throws BindingException {
        return completeBySessionId(location, provider, sessionId, null);
    }

    /**
     * Completes an exact binding under the integration caller's held project append lock.
     *
     * @param location   initialized project
     * @param provider   exact provider
     * @param sessionId  exact session
     * @param appendLock held project lock, or null to acquire it here
     * @return true only when the session has no remaining owned intents and is complete
     * @throws BindingException when state or locking cannot be verified
     */
    public synchronized boolean completeBySessionId(ProjectLocation location, String provider, String sessionId, ProjectAppendLock appendLock) throws BindingException {
        Objects.requireNonNull(location, "location");
        requireText(provider, "provider");
        requireText(sessionId, "sessionId");
        try {
            var binding = findBySessionId(location, provider, sessionId);
            if (binding.isEmpty()) {
                return false;
            }

            if (!provider.equals(binding.get().provider())) {
                throw new BindingException("SESSION_IDENTITY_MISMATCH", "Stored provider binding does not match the requested provider");
            }

            var bindingPath = bindingPath(location, provider, binding.get().providerInstanceFingerprint());
            if (!Files.isRegularFile(bindingPath)) {
                return false;
            }

            return completeIfIdle(location, binding.get(), bindingPath, appendLock);
        } catch (BindingException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new BindingException("SESSION_COMPLETE_FAILED", "Could not complete provider connection binding", failure);
        }
    }

    /**
     * Marks one exact provider binding as terminal after its event-log fence commits.
     *
     * @param location  initialized control project
     * @param provider  provider identifier
     * @param sessionId exact durable session identifier
     * @return true when marked or already terminal
     * @throws BindingException when stored state cannot be read or persisted
     */
    @SuppressWarnings("UnusedReturnValue")
    public synchronized boolean terminalizeBySessionId(ProjectLocation location, String provider, String sessionId) throws BindingException {
        Objects.requireNonNull(location, "location");
        requireText(provider, "provider");
        requireText(sessionId, "sessionId");
        try {
            var found = findBySessionId(location, provider, sessionId);
            if (found.isEmpty()) {
                return false;
            }

            var binding = found.get();
            if (binding.state() == ProviderBindingStatus.TERMINAL) {
                return true;
            }

            if (!binding.state().isBoundOrCompleted()) {
                return false;
            }

            var bindingPath = bindingPath(location, provider, binding.providerInstanceFingerprint());
            if (!Files.isRegularFile(bindingPath)) {
                return false;
            }

            write(bindingPath, binding.terminalize());
            return true;
        } catch (BindingException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new BindingException("SESSION_TERMINALIZE_FAILED", "Could not persist provider session terminal marker", failure);
        }
    }

    /**
     * Revokes all sessions for a provider while preserving their audit records.
     *
     * @param location initialized project location
     * @param provider provider identifier
     * @throws BindingException when a binding cannot be read or persisted
     */
    synchronized void revoke(ProjectLocation location, String provider) throws BindingException {
        try {
            for (var path : bindingFiles(location, provider)) {
                write(path, read(path).revoke());
            }
        } catch (Exception failure) {
            throw new BindingException("SESSION_REVOKE_FAILED", "Could not revoke provider sessions", failure);
        }
    }

    // endregion

    // region Lookup

    /**
     * Finds the active provider binding that owns an assigned worktree.
     *
     * @param location initialized control project
     * @param provider stable provider identifier
     * @param worktree assigned worktree path
     * @return matching binding, or empty when the worktree is not bound
     * @throws BindingException when stored bindings are malformed
     */
    public synchronized Optional<Binding> findByWorktree(ProjectLocation location, String provider, Path worktree) throws BindingException {
        var normalized = Objects.requireNonNull(worktree, "worktree").toAbsolutePath().normalize();
        return list(location, provider).stream().filter(binding -> binding.state() == ProviderBindingStatus.BOUND && binding.worktreePath() != null)
                .filter(binding -> sameFilesystemObject(normalized, Path.of(binding.worktreePath()).toAbsolutePath().normalize())).findFirst();
    }

    /**
     * Loads all valid bindings for one provider.
     *
     * @param location initialized project location
     * @param provider provider identifier
     * @return bindings, oldest first, possibly empty
     * @throws BindingException when a binding file is malformed
     */
    public synchronized List<Binding> list(ProjectLocation location, String provider) throws BindingException {
        try {
            var result = new ArrayList<Binding>();
            for (var path : bindingFiles(location, provider)) {
                result.add(read(path));
            }
            result.sort(Comparator.comparing(Binding::createdAtEpochMillis));
            return List.copyOf(result);
        } catch (Exception failure) {
            throw new BindingException("SESSION_BINDING_READ_FAILED", "Could not read provider sessions", failure);
        }
    }

    /**
     * Resolves the durable binding for one exact provider connection instance.
     *
     * <p>Operations must never fall back to the newest provider binding: a single
     * project can legitimately contain several concurrent workers. The same evidence normalization
     * and fingerprinting used by
     * {@link #ensure(ProjectLocation, String, String)} is therefore applied
     * here.
     *
     * @param location         initialized project location
     * @param provider         stable provider identifier
     * @param instanceEvidence provider connection identity
     * @return the matching binding, or empty when this connection has not been ensured
     * @throws BindingException when the binding is malformed or identity-mismatched
     */
    public synchronized Optional<Binding> find(ProjectLocation location, String provider, String instanceEvidence) throws BindingException {
        Objects.requireNonNull(location, "location");
        requireText(provider, "provider");
        try {
            var instanceFingerprint = evidenceFingerprint(location, provider, instanceEvidence);
            var bindingPath = bindingPath(location, provider, instanceFingerprint);
            if (!Files.isRegularFile(bindingPath)) {
                return Optional.empty();
            }

            var binding = read(bindingPath);
            var identity = location.loadOrCreateIdentity();
            if (!matchesIdentity(location, identity, provider, instanceFingerprint, binding)) {
                throw new BindingException("SESSION_IDENTITY_MISMATCH", "Stored provider binding does not match this project or connection");
            }

            return Optional.of(binding);
        } catch (BindingException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new BindingException("SESSION_BINDING_READ_FAILED", "Could not resolve provider connection binding", failure);
        }
    }

    /**
     * Resolves one binding by its persisted provider-instance fingerprint.
     *
     * <p>This path is used only by the provider lifecycle owner when a durable
     * wake association intentionally carries the stored fingerprint rather than raw provider
     * connection evidence. It never falls back to the newest binding. The fingerprint names the binding's file, so
     * the file is read directly and two bindings cannot share one.</p>
     *
     * @param location    initialized control project
     * @param provider    stable provider identifier
     * @param fingerprint exact persisted fingerprint
     * @return matching binding, or empty when absent
     * @throws BindingException when the stored binding is malformed
     */
    public synchronized Optional<Binding> findByFingerprint(ProjectLocation location, String provider, String fingerprint) throws BindingException {
        Objects.requireNonNull(location, "location");
        requireText(provider, "provider");
        requireText(fingerprint, "fingerprint");
        try {
            var bindingPath = bindingPath(location, provider, fingerprint);
            if (!Files.isRegularFile(bindingPath)) {
                return Optional.empty();
            }

            return Optional.of(read(bindingPath)).filter(binding -> fingerprint.equals(binding.providerInstanceFingerprint()));
        } catch (Exception failure) {
            throw new BindingException("SESSION_BINDING_READ_FAILED", "Could not read provider sessions", failure);
        }
    }

    // endregion

    // region Coordination facts

    /**
     * Returns whether the exact provider session has an active intent that explicitly requires no
     * repository mutation.
     *
     * @param location initialized project location
     * @param binding  exact provider binding
     * @return whether a matching announced intent permits no-change session readiness
     * @throws Exception when durable coordination state cannot be read
     */
    public boolean hasActiveNoChangeIntent(ProjectLocation location, Binding binding) throws Exception {
        return ProviderSessionCoordinationFacts.hasActiveNoChangeIntent(location, binding);
    }

    /**
     * Checks fresh ownership for this exact session without transferring or releasing claims.
     *
     * @param location initialized project
     * @param binding  exact authenticated binding
     * @return whether any announced intent still belongs to this binding's participant
     * @throws Exception when authoritative coordination state cannot be read or authenticated
     */
    public boolean hasActiveIntent(ProjectLocation location, Binding binding) throws Exception {
        var participant = WorkspaceCollaborationService.participantHandle(binding.sessionId());
        return location.openCoordinationStore().collaborationProjection().activeIntents().stream()
                .anyMatch(intent -> intent.participant().equals(participant));
    }

    /**
     * Reports whether the assigned worktree has confirmed user changes that must not be discarded by
     * stale-workspace recovery.
     *
     * @param binding exact provider binding whose worktree is inspected
     * @return {@code true} only when a non-managed uncommitted change is observed
     */
    public boolean hasConfirmedUncommittedWork(Binding binding) {
        return ProviderWorktreeGitFacts.hasConfirmedUncommittedWork(binding);
    }

    /**
     * Returns the event-log terminal fence for an exact binding session.
     *
     * @param location  initialized control project
     * @param sessionId exact durable session identifier
     * @return true when terminalized
     * @throws BindingException when the event log is unreadable
     */
    public boolean isSessionTerminal(ProjectLocation location, String sessionId) throws BindingException {
        try {
            return ProviderSessionTerminalizationService.isSessionTerminal(location, sessionId);
        } catch (Exception failure) {
            throw new BindingException("SESSION_TERMINAL_STATE_UNAVAILABLE", "Could not verify provider session terminal state", failure);
        }
    }

    /**
     * Determines whether a binding was created from the provider fallback nonce.
     *
     * @param location initialized project location
     * @param provider provider identifier
     * @param binding  binding to classify
     * @return {@code true} when the binding fingerprint matches the fallback nonce
     * @throws BindingException when the fallback record cannot be read
     */
    synchronized boolean isFallbackEvidence(ProjectLocation location, String provider, Binding binding) throws BindingException {
        return ProviderBindingFile.isFallbackEvidence(location, provider, binding);
    }

    // endregion

    // region Workspace verification

    /**
     * Verifies that a provider event is executing in its assigned worktree.
     *
     * @param location project location
     * @param binding  session binding
     * @param cwd      provider event working directory
     * @return workspace verification result
     */
    public synchronized WorkspaceCheck verifyWorkspace(ProjectLocation location, Binding binding, Path cwd) {
        return ProviderWorkspaceVerification.verifyWorkspace(location, binding, cwd);
    }

    /**
     * Verifies a clean no-change lane without requiring the control checkout to remain at its base.
     *
     * <p>A no-change participant performs no repository mutation. Once another
     * lane has integrated, its clean read-only worktree may therefore have a stale control base while
     * its own binding, branch, generation, and Git ancestry remain verifiable. Ordinary mutation and
     * command callers must continue using
     * {@link #verifyWorkspace(ProjectLocation, Binding, Path)}.
     *
     * @param location project location
     * @param binding  session binding
     * @param cwd      provider event working directory
     * @return workspace verification result
     */
    public synchronized WorkspaceCheck verifyNoChangeWorkspace(ProjectLocation location, Binding binding, Path cwd) {
        return ProviderWorkspaceVerification.verifyNoChangeWorkspace(location, binding, cwd);
    }

    /**
     * Lets a provider continue after a sibling lane advanced the control base, when the failed
     * check was exactly {@code CONTROL_BASE_ADVANCED}.
     *
     * <p>A sibling lane may publish and integrate an immutable snapshot while a live managed
     * provider remains attached to its own clean isolated worktree; the exact active attachment
     * permits it to continue. A mutation target that stays inside the binding's active
     * collaboration claim has the same boundary, and the collaboration service applies its
     * completion and publication fences. A changed worker generation, another worktree, or a
     * target outside the claim is not permitted. An ordinary or inactive binding keeps the strict
     * current-control-base result.</p>
     *
     * @param location     initialized project location
     * @param binding      exact provider binding
     * @param cwd          provider event working directory
     * @param check        result of the strict verification
     * @param mutationPath claimed mutation target, or {@code null} for reads and commands
     * @return {@code check}, or the verified continuation result
     */
    public synchronized WorkspaceCheck continueAfterControlBaseAdvance(ProjectLocation location, Binding binding, Path cwd, WorkspaceCheck check, String mutationPath) {
        if (check.verified() || !"CONTROL_BASE_ADVANCED".equals(check.code())) {
            return check;
        }

        var managed = ProviderWorkspaceVerification.verifyManagedContinuationWorkspace(location, binding, cwd);
        if (managed.verified()) {
            return managed;
        }

        if (mutationPath != null) {
            var claimed = ProviderWorkspaceVerification.verifyClaimedMutationContinuationWorkspace(location, binding, cwd, mutationPath);
            if (claimed.verified()) {
                return claimed;
            }
        }

        return check;
    }

    /**
     * Verifies a clean producer lane whose HEAD is a committed descendant of its admission base
     * without authorizing ordinary workspace mutation.
     *
     * <p>Completion only needs to inspect and publish the immutable committed
     * delta. It therefore permits the worker HEAD to advance while retaining the exact assigned
     * worktree, branch, Git ancestry, and common repository checks. Ordinary reads, patches, and
     * commands continue to use the strict generation check in
     * {@link #verifyWorkspace(ProjectLocation, Binding, Path)}.</p>
     *
     * @param location project location
     * @param binding  session binding
     * @param cwd      provider event working directory
     * @return workspace verification result
     */
    public synchronized WorkspaceCheck verifyCompletionWorkspace(ProjectLocation location, Binding binding, Path cwd) {
        return ProviderWorkspaceVerification.verifyCompletionWorkspace(location, binding, cwd);
    }

    /**
     * Performs strict, idempotent workspace verification inspecting the real filesystem and Git
     * repository state. On success, transitions providerTrustState to VERIFIED and records evidence.
     *
     * @param location  initialized project location
     * @param provider  provider identifier
     * @param sessionId exact session identifier; {@code null} is rejected to prevent cross-chat
     *                  authority
     * @param cwd       provider's declared active working directory
     * @return structured workspace verification result
     */
    public synchronized WorkspaceVerificationResult verifyWorkspaceTrust(ProjectLocation location, String provider, String sessionId, Path cwd) {
        return ProviderWorkspaceVerification.verifyWorkspaceTrust(this, location, provider, sessionId, cwd);
    }

    // endregion

    // region Ensure helpers

    /**
     * Resumes, replaces or refuses the binding already stored at a connection's path.
     *
     * @param location    the project
     * @param identity    this computer's node identity
     * @param provider    the provider
     * @param fingerprint the connection's fingerprint
     * @param bindingPath the stored binding's file
     * @return the binding to use, or empty when a fresh binding must be made
     * @throws Exception when the stored binding does not match, is terminal, or cannot be resumed
     */
    private Optional<Binding> resumeExisting(ProjectLocation location, NodeIdentity identity, String provider, String fingerprint, Path bindingPath) throws Exception {
        var binding = read(bindingPath);
        requireStoredIdentity(location, identity, provider, fingerprint, binding);
        if (binding.state() == ProviderBindingStatus.TERMINAL || isSessionTerminal(location, binding.sessionId())) {
            throw new BindingException("SESSION_TERMINAL", "The exact provider session has an irreversible terminal fence");
        }

        if (laneEnded(location, binding) && !hasActiveManagedAttachment(location, binding)) {
            // The fresh binding replaces this one at the connection's path, so a session that still holds a grant, a
            // request or a command would lose it (ADR-0099, amendment)
            var open = ProviderSessionTerminalizationService.openAuthority(location, binding);
            if (!open.isEmpty()) {
                throw new BindingException("SESSION_AUTHORITY_OPEN", String.join(",", open));
            }

            return Optional.of(replaceSession(location, bindingPath, binding, withWorktree(location, newBinding(location, identity, provider, fingerprint)).touch()));
        }

        if (binding.state().resumesOnEnsure()) {
            return Optional.of(resumeBound(location, identity, provider, fingerprint, bindingPath, binding));
        }

        return Optional.empty();
    }

    /**
     * Refuses a stored binding made for another project, computer, provider or connection.
     *
     * @param location    the project
     * @param identity    this computer's node identity
     * @param provider    the provider
     * @param fingerprint the connection's fingerprint
     * @param binding     the stored binding
     * @throws BindingException {@code SESSION_IDENTITY_MISMATCH} naming both identities
     */
    private static void requireStoredIdentity(ProjectLocation location, NodeIdentity identity, String provider, String fingerprint, Binding binding) throws BindingException {
        if (!matchesIdentity(location, identity, provider, fingerprint, binding)) {
            throw new BindingException("SESSION_IDENTITY_MISMATCH",
                    "Stored provider binding does not match this project: " + binding.projectId() + "/" + binding.nodeId() + "/" + binding.provider() + "/" + binding.providerInstanceFingerprint() + " expected "
                            + location.projectId() + "/" + identity.nodeId() + "/" + provider + "/" + fingerprint);
        }
    }

    /**
     * Whether a stored binding belongs to this project, computer, provider and connection.
     *
     * @param location    the project
     * @param identity    this computer's node identity
     * @param provider    the provider
     * @param fingerprint the connection's fingerprint
     * @param binding     the stored binding
     * @return whether all four identities match
     */
    private static boolean matchesIdentity(ProjectLocation location, NodeIdentity identity, String provider, String fingerprint, Binding binding) {
        return binding.projectId().equals(location.projectId().toString()) && binding.nodeId().equals(identity.nodeId()) && binding.provider().equals(provider)
                && binding.providerInstanceFingerprint().equals(fingerprint);
    }

    /**
     * Resumes a bound or suspended binding: allocates its worktree when it has none, verifies it when its generation is
     * fresh, and otherwise handles a stale workspace.
     *
     * @param location    the project
     * @param identity    this computer's node identity
     * @param provider    the provider
     * @param fingerprint the connection's fingerprint
     * @param bindingPath the binding's file
     * @param binding     the stored binding
     * @return the resumed binding
     * @throws Exception when the workspace cannot be allocated, verified or refreshed
     */
    private Binding resumeBound(ProjectLocation location, NodeIdentity identity, String provider, String fingerprint, Path bindingPath, Binding binding) throws Exception {
        if (binding.worktreePath() == null) {
            return persist(bindingPath, withWorktree(location, binding).touch());
        }

        if (workspaceGenerationFresh(location, binding)) {
            return persist(bindingPath, verifyBinding(location.root(), binding).touch());
        }

        return resumeStale(location, identity, provider, fingerprint, bindingPath, binding);
    }

    /**
     * Resumes a binding whose workspace generation is behind the control head: refreshes a dirty claimed workspace,
     * moves a clean idle one forward, replaces an idle session, or keeps a session that still holds an open lane.
     *
     * @param location    the project
     * @param identity    this computer's node identity
     * @param provider    the provider
     * @param fingerprint the connection's fingerprint
     * @param bindingPath the binding's file
     * @param binding     the stored binding
     * @return the binding to use
     * @throws Exception when the workspace cannot be refreshed or the coordination log cannot be read
     */
    private Binding resumeStale(ProjectLocation location, NodeIdentity identity, String provider, String fingerprint, Path bindingPath, Binding binding) throws Exception {
        var authorizedContinuation = authorizedRecoveryContinuation(location, binding);
        var worktreeClean = isWorktreeClean(binding);
        if (!worktreeClean && !authorizedContinuation) {
            return refreshClaimedDirtyWorkspace(this, location, binding, bindingPath);
        }

        if (!worktreeClean) {
            // A session that continued a lane needs what its peers integrate as much as any other: a requester cannot
            // read or test against a dependency that exists only on the new control head. The refresh keeps the
            // session, its claims, and its uncommitted work. Where it cannot do so safely, the recovered worktree stays
            // as it is, which is what a continuation always got before
            try {
                return refreshClaimedDirtyWorkspace(this, location, binding, bindingPath);
            } catch (BindingException keepRecoveredWorktree) {
                // Falls through to retaining the existing worktree
            }
        }

        var activeManagedAttachment = hasActiveManagedAttachment(location, binding);
        var activeNoChangeIntent = hasActiveNoChangeIntent(location, binding);
        if (controlAdvancedWithoutUnintegratedWorkerWork(location, binding) && !activeManagedAttachment && !activeNoChangeIntent && worktreeClean) {
            return persist(bindingPath, reallocatePreservingSession(location, binding).touch());
        }

        // A session that holds an open lane keeps its binding, private commits and all: a fresh binding would leave the
        // lane with a participant nobody speaks for, and a kept controller session is resumed on this connection to
        // continue exactly that lane (ADR-0099, amendment)
        if (!activeManagedAttachment && !authorizedContinuation && !activeNoChangeIntent && !hasActiveIntent(location, binding)) {
            return replaceSession(location, bindingPath, binding, withWorktree(location, newBinding(location, identity, provider, fingerprint)).touch());
        }

        return persist(bindingPath, binding.touch());
    }

    /**
     * When a run controller started this connection to go on with an agent's earlier one
     * ({@link SessionSuccessions#continueConnection}), its first session is that agent's next session: what the earlier
     * session was owed, or barred from, passes to it, as when a session replaces another at one path. A connection
     * that continues nothing, or whose earlier session cannot be read, records nothing.
     *
     * @param location         the project
     * @param provider         the provider
     * @param instanceEvidence the connection's evidence, or {@code null}
     * @param fresh            the binding just made
     * @throws IOException when the succession cannot be recorded
     */
    private void recordContinuation(ProjectLocation location, String provider, String instanceEvidence, Binding fresh) throws IOException {
        if (isBlank(instanceEvidence)) {
            return;
        }

        var earlier = SessionSuccessions.continuedFrom(location.root(), instanceEvidence);
        if (earlier.isEmpty()) {
            return;
        }

        Optional<Binding> previous;
        try {
            previous = find(location, provider, earlier.get());
        } catch (BindingException unreadable) {
            return;
        }

        if (previous.isPresent()) {
            SessionSuccessions.record(location.root(), previous.get().sessionId(), fresh.sessionId());
        }
    }

    /**
     * Puts a fresh session at the connection's path in place of {@code replaced}, recording first that the two are one
     * agent's ({@link SessionSuccessions}): what the old session was owed, or barred from, passes to the new one.
     *
     * @param location    the project
     * @param bindingPath the connection's binding file
     * @param replaced    the session replaced
     * @param fresh       the session that replaces it
     * @return the fresh binding, as written
     * @throws IOException when the succession or the binding cannot be written
     */
    private static Binding replaceSession(ProjectLocation location, Path bindingPath, Binding replaced, Binding fresh) throws IOException {
        SessionSuccessions.record(location.root(), replaced.sessionId(), fresh.sessionId());
        return persist(bindingPath, fresh);
    }

    /**
     * Makes a new, unassigned binding for a connection.
     *
     * @param location    the project
     * @param identity    this computer's node identity
     * @param provider    the provider
     * @param fingerprint the connection's fingerprint
     * @return a bound binding with fresh session, supervisor and worker IDs and no worktree yet
     */
    private static Binding newBinding(ProjectLocation location, NodeIdentity identity, String provider, String fingerprint) {
        var now = System.currentTimeMillis();
        return new Binding(SCHEMA_VERSION,
                "session-" + UUID.randomUUID(),
                location.projectId().toString(),
                identity.nodeId(),
                provider,
                fingerprint,
                "supervisor-" + UUID.randomUUID(),
                "worker-" + UUID.randomUUID(),
                null,
                null,
                location.root().toString(),
                null,
                currentCommit(location.root()),
                null,
                "UNASSIGNED",
                "UNVERIFIED",
                "BOOTSTRAPPED",
                "BOUND",
                now,
                now,
                0L,
                "WORKSPACE_UNVERIFIED",
                1,
                null);
    }

    // endregion

    // region Storage helpers

    /**
     * Writes a binding and hands it back, so a resume path can return what it persisted.
     *
     * @param bindingPath the binding's file
     * @param binding     the binding
     * @return {@code binding}
     * @throws IOException when the file cannot be written
     */
    private static Binding persist(Path bindingPath, Binding binding) throws IOException {
        write(bindingPath, binding);
        return binding;
    }

    /**
     * Normalizes the caller's connection evidence (trimmed, or the project/provider fallback nonce
     * when absent) and hashes it into the fingerprint that names the binding file.
     *
     * @param location         the project
     * @param provider         the provider
     * @param instanceEvidence the connection's evidence, or {@code null}
     * @return the fingerprint
     * @throws IOException when the fallback nonce cannot be read or made
     */
    private static String evidenceFingerprint(ProjectLocation location, String provider, String instanceEvidence) throws IOException {
        return fingerprint(isBlank(instanceEvidence) ? fallbackEvidence(location, provider) : instanceEvidence.trim());
    }

    /**
     * Whether connection evidence is absent.
     *
     * @param instanceEvidence the evidence, or {@code null}
     * @return whether it is {@code null} or blank
     */
    private static boolean isBlank(String instanceEvidence) {
        return instanceEvidence == null || instanceEvidence.isBlank();
    }

    /**
     * Lists the binding files of exactly one provider.
     *
     * @param location the project
     * @param provider the provider
     * @return the files, empty when the sessions folder does not exist
     * @throws IOException when the folder cannot be listed
     */
    private static List<Path> bindingFiles(ProjectLocation location, String provider) throws IOException {
        var directory = sessionsDirectory(location);
        if (!Files.isDirectory(directory)) {
            return List.of();
        }

        try (var paths = Files.list(directory)) {
            return paths.filter(item -> ProviderBindingFile.isBindingOf(item, provider)).toList();
        }
    }

    /**
     * Finds the binding of one exact session among a provider's bindings.
     *
     * @param location  the project
     * @param provider  the provider
     * @param sessionId the session
     * @return the binding, or empty when no binding has that session
     * @throws BindingException when a binding file is malformed
     */
    private Optional<Binding> findBySessionId(ProjectLocation location, String provider, String sessionId) throws BindingException {
        return list(location, provider).stream().filter(candidate -> sessionId.equals(candidate.sessionId())).findFirst();
    }

    /**
     * Completes a binding once no announced intent belongs to it, under the project append lock so an intent cannot
     * be announced between the check and the write.
     *
     * @param location    the project
     * @param binding     the binding to complete
     * @param bindingPath its file
     * @param appendLock  the held lock, or {@code null} to acquire it here
     * @return whether the binding is complete afterwards
     * @throws Exception when the lock is not held, the binding changed session, or state cannot be read
     */
    private boolean completeIfIdle(ProjectLocation location, Binding binding, Path bindingPath, ProjectAppendLock appendLock) throws Exception {
        if (appendLock == null) {
            try (var acquired = ProjectAppendLock.acquire(location.coordinationDirectory())) {
                return completeIfIdle(location, binding, bindingPath, acquired);
            }
        }

        if (!appendLock.isHeld()) {
            throw new IOException("event append lock unavailable");
        }

        var current = read(bindingPath);
        if (!current.sessionId().equals(binding.sessionId())) {
            throw new IOException("SESSION_IDENTITY_MISMATCH");
        }

        if (hasActiveIntent(location, current)) {
            return false;
        }

        if (current.state() == ProviderBindingStatus.COMPLETED) {
            return true;
        }

        if (!current.state().isBoundOrSuspended()) {
            return false;
        }

        write(bindingPath, current.complete());
        return true;
    }

    // endregion

    // region Types

    /**
     * Result of workspace trust verification.
     *
     * @param verified       whether workspace verification succeeded
     * @param code           stable status code
     * @param evidenceDigest evidence SHA-256 digest on success, or {@code null}
     * @param binding        updated session binding, or {@code null}
     */
    public record WorkspaceVerificationResult(boolean verified, String code, String evidenceDigest, Binding binding) {

        /**
         * Validates result shape.
         */
        public WorkspaceVerificationResult {
            Objects.requireNonNull(code, "code");
        }
    }

    /**
     * Immutable durable provider session binding.
     *
     * @param schemaVersion               record schema version
     * @param sessionId                   session identity
     * @param projectId                   project identity
     * @param nodeId                      project node identity
     * @param provider                    provider identifier
     * @param providerInstanceFingerprint hashed provider-instance evidence
     * @param supervisorId                supervisor actor identity
     * @param workerId                    worker actor identity
     * @param worktreeId                  assigned worktree identity, when allocated
     * @param worktreePath                assigned worktree path, when allocated
     * @param controlCheckoutPath         canonical control checkout path
     * @param branch                      assigned branch, when allocated
     * @param baseCommit                  Git base commit
     * @param gitCommonDir                Git common directory identity
     * @param creationState               worktree creation state
     * @param verificationState           worktree verification state
     * @param lastSeenState               last-seen binding state
     * @param status                      lifecycle status
     * @param createdAtEpochMillis        creation timestamp
     * @param lastSeenEpochMillis         last-seen timestamp
     * @param lastVerifiedProjectSequence last verified project sequence
     * @param providerTrustState          provider trust state
     * @param bindingVersion              binding version
     * @param completedAt                 terminal timestamp, when complete
     * @param lastSeenDetail              what a person can do about a failed worktree allocation, or {@code null}; set only
     *                                    with the {@code lastSeenState} it explains (a code-remote refusal) and cleared with it
     */
    public record Binding(int schemaVersion, String sessionId, String projectId, String nodeId, String provider, String providerInstanceFingerprint, String supervisorId, String workerId, String worktreeId,
                          String worktreePath, String controlCheckoutPath, String branch, String baseCommit, String gitCommonDir, String creationState, String verificationState, String lastSeenState, String status,
                          long createdAtEpochMillis, long lastSeenEpochMillis, long lastVerifiedProjectSequence, String providerTrustState, int bindingVersion, String completedAt, String lastSeenDetail) {

        // region Constructors

        /**
         * Creates a binding with no failure detail, as every binding was before {@link #lastSeenDetail()} existed.
         *
         * @param schemaVersion               binding schema version
         * @param sessionId                   session identity
         * @param projectId                   project identity
         * @param nodeId                      project node identity
         * @param provider                    provider identifier
         * @param providerInstanceFingerprint hashed provider-instance evidence
         * @param supervisorId                supervisor actor identity
         * @param workerId                    worker actor identity
         * @param worktreeId                  assigned worktree identity, when allocated
         * @param worktreePath                assigned worktree path, when allocated
         * @param controlCheckoutPath         canonical control checkout path
         * @param branch                      assigned branch, when allocated
         * @param baseCommit                  Git base commit
         * @param gitCommonDir                Git common directory identity
         * @param creationState               worktree creation state
         * @param verificationState           worktree verification state
         * @param lastSeenState               last-seen binding state
         * @param status                      lifecycle status
         * @param createdAtEpochMillis        creation timestamp
         * @param lastSeenEpochMillis         last-seen timestamp
         * @param lastVerifiedProjectSequence last verified project sequence
         * @param providerTrustState          provider trust state
         * @param bindingVersion              binding version
         * @param completedAt                 terminal timestamp, when complete
         */
        public Binding(int schemaVersion, String sessionId, String projectId, String nodeId, String provider, String providerInstanceFingerprint, String supervisorId, String workerId, String worktreeId,
                       String worktreePath, String controlCheckoutPath, String branch, String baseCommit, String gitCommonDir, String creationState, String verificationState, String lastSeenState, String status,
                       long createdAtEpochMillis, long lastSeenEpochMillis, long lastVerifiedProjectSequence, String providerTrustState, int bindingVersion, String completedAt) {
            this(schemaVersion, sessionId, projectId, nodeId, provider, providerInstanceFingerprint, supervisorId, workerId, worktreeId, worktreePath, controlCheckoutPath, branch, baseCommit, gitCommonDir,
                    creationState, verificationState, lastSeenState, status, createdAtEpochMillis, lastSeenEpochMillis, lastVerifiedProjectSequence, providerTrustState, bindingVersion, completedAt, null);
        }

        // endregion

        // region Public methods

        /**
         * Returns the typed lifecycle status; stored text this build does not know reads as
         * {@link ProviderBindingStatus#UNKNOWN} while {@link #status()} keeps it verbatim.
         *
         * @return typed status
         */
        public ProviderBindingStatus state() {
            return ProviderBindingStatus.parse(status);
        }

        /**
         * Returns the task identity of this session: the trailing 36 characters of the session ID
         * when they are a UUID, otherwise a name-based UUID of the whole session ID.
         *
         * @return task identity derived from the session ID
         */
        public UUID taskId() {
            Objects.requireNonNull(sessionId, "sessionId");
            if (sessionId.length() >= UUID_TEXT_LENGTH) {
                try {
                    return UUID.fromString(sessionId.substring(sessionId.length() - UUID_TEXT_LENGTH));
                } catch (IllegalArgumentException notUuid) {
                    // Falls through to the name-based identity
                }
            }

            return UUID.nameUUIDFromBytes(sessionId.getBytes(StandardCharsets.UTF_8));
        }

        /**
         * Returns a refreshed binding with an updated last-seen timestamp.
         *
         * @return refreshed binding
         */
        public Binding touch() {
            return withState(status, lastSeenState, System.currentTimeMillis(), providerTrustState, completedAt);
        }

        /**
         * Returns a terminal revoked binding.
         *
         * @return revoked binding
         */
        public Binding revoke() {
            return ended(ProviderBindingStatus.REVOKED, "REVOKED");
        }

        /**
         * Returns a terminal completed binding while preserving its worktree.
         *
         * @return completed binding
         */
        public Binding complete() {
            return ended(ProviderBindingStatus.COMPLETED, providerTrustState);
        }

        /**
         * Returns an irreversible terminal binding marker while preserving audit fields.
         *
         * @return terminal binding
         */
        public Binding terminalize() {
            return ended(ProviderBindingStatus.TERMINAL, providerTrustState);
        }

        // endregion

        // region Package methods

        /**
         * Returns this binding with its worktree released and no failure detail.
         *
         * @param controlCheckoutPath the control checkout
         * @param baseCommit          the new base commit
         * @param creationState       the new creation state
         * @param lastSeenState       the new last-seen state
         * @return the released binding, unverified
         */
        Binding withoutWorktree(String controlCheckoutPath, String baseCommit, String creationState, String lastSeenState) {
            return withoutWorktree(controlCheckoutPath, baseCommit, creationState, lastSeenState, null);
        }

        /**
         * Returns this binding with its worktree released.
         *
         * @param controlCheckoutPath the control checkout
         * @param baseCommit          the new base commit
         * @param creationState       the new creation state
         * @param lastSeenState       the new last-seen state
         * @param detail              what a person can do about the failure, or {@code null}
         * @return the released binding, unverified
         */
        Binding withoutWorktree(String controlCheckoutPath, String baseCommit, String creationState, String lastSeenState, String detail) {
            return withWorkspace(SCHEMA_VERSION, null, null, controlCheckoutPath, null, baseCommit, gitCommonDir, creationState, "UNVERIFIED", lastSeenState, detail, System.currentTimeMillis(),
                    "WORKSPACE_UNVERIFIED");
        }

        /**
         * Returns this binding with a newly allocated worktree.
         *
         * @param worktreeId          the worktree's identity
         * @param controlCheckoutPath the control checkout
         * @param worktreePath        the worktree's path
         * @param branch              the worktree's branch
         * @param baseCommit          the commit it starts at
         * @return the allocated binding, unverified
         */
        Binding withAllocatedWorktree(String worktreeId, String controlCheckoutPath, String worktreePath, String branch, String baseCommit) {
            return withWorkspace(SCHEMA_VERSION, worktreeId, worktreePath, controlCheckoutPath, branch, baseCommit, gitCommonDir, "ALLOCATED", "UNVERIFIED", "WORKTREE_ALLOCATED", null, System.currentTimeMillis(),
                    providerTrustState);
        }

        /**
         * Returns this binding with the outcome of checking its worktree's registration.
         *
         * @param controlCheckoutPath the control checkout
         * @param gitCommonDir        the Git common directory observed
         * @param verified            whether the worktree is registered
         * @param trustState          the trust state to keep
         * @return the checked binding
         */
        Binding withWorktreeVerification(String controlCheckoutPath, String gitCommonDir, boolean verified, String trustState) {
            return withWorkspace(SCHEMA_VERSION, worktreeId, worktreePath, controlCheckoutPath, branch, baseCommit, gitCommonDir, "ALLOCATED", verified ? "VERIFIED" : "UNVERIFIED",
                    verified ? "WORKTREE_VERIFIED" : "WORKTREE_NOT_REGISTERED", null, System.currentTimeMillis(), trustState);
        }

        /**
         * Returns this binding judged against another base commit.
         *
         * @param newBaseCommit the new base
         * @return the rebased binding
         */
        Binding withBaseCommit(String newBaseCommit) {
            return withWorkspace(schemaVersion, worktreeId, worktreePath, controlCheckoutPath, branch, newBaseCommit, gitCommonDir, creationState, verificationState, lastSeenState, lastSeenDetail,
                    System.currentTimeMillis(), providerTrustState);
        }

        /**
         * Returns this binding with its workspace trust verified.
         *
         * @param verifiedAt when it was verified, in epoch milliseconds
         * @return the trusted binding
         */
        Binding withVerifiedWorkspaceTrust(long verifiedAt) {
            return withWorkspace(schemaVersion, worktreeId, worktreePath, controlCheckoutPath, branch, baseCommit, gitCommonDir, creationState, "VERIFIED", "WORKSPACE_VERIFIED", null, verifiedAt, "VERIFIED");
        }

        // endregion

        // region Helpers

        /**
         * Returns this binding ended in a final state, stamped now.
         *
         * @param endState   the final state
         * @param trustState the trust state to keep
         * @return the ended binding
         */
        private Binding ended(ProviderBindingStatus endState, String trustState) {
            var now = System.currentTimeMillis();
            return withState(endState.persisted(), endState.persisted(), now, trustState, Long.toString(now));
        }

        /**
         * Returns this binding with a new lifecycle state; the failure detail stays only while the last-seen state does.
         *
         * @param newStatus              the lifecycle status
         * @param newLastSeenState       the last-seen state
         * @param newLastSeenEpochMillis the last-seen time
         * @param trustState             the trust state
         * @param newCompletedAt         the terminal timestamp, or {@code null}
         * @return the changed binding
         */
        private Binding withState(String newStatus, String newLastSeenState, long newLastSeenEpochMillis, String trustState, String newCompletedAt) {
            return new Binding(schemaVersion, sessionId, projectId, nodeId, provider, providerInstanceFingerprint, supervisorId, workerId, worktreeId, worktreePath, controlCheckoutPath, branch, baseCommit,
                    gitCommonDir, creationState, verificationState, newLastSeenState, newStatus, createdAtEpochMillis, newLastSeenEpochMillis, lastVerifiedProjectSequence, trustState, bindingVersion,
                    newCompletedAt, Objects.equals(newLastSeenState, lastSeenState) ? lastSeenDetail : null);
        }

        /**
         * Returns this binding with a new workspace, keeping its identity and lifecycle status.
         *
         * @param newSchemaVersion       the schema version
         * @param newWorktreeId          the worktree's identity
         * @param newWorktreePath        the worktree's path
         * @param newControlCheckoutPath the control checkout
         * @param newBranch              the worktree's branch
         * @param newBaseCommit          the base commit
         * @param newGitCommonDir        the Git common directory
         * @param newCreationState       the creation state
         * @param newVerificationState   the verification state
         * @param newLastSeenState       the last-seen state
         * @param newLastSeenDetail      the failure detail, or {@code null}
         * @param newLastSeenEpochMillis the last-seen time
         * @param trustState             the trust state
         * @return the changed binding
         */
        private Binding withWorkspace(int newSchemaVersion, String newWorktreeId, String newWorktreePath, String newControlCheckoutPath, String newBranch, String newBaseCommit, String newGitCommonDir,
                String newCreationState, String newVerificationState, String newLastSeenState, String newLastSeenDetail, long newLastSeenEpochMillis, String trustState) {
            return new Binding(newSchemaVersion, sessionId, projectId, nodeId, provider, providerInstanceFingerprint, supervisorId, workerId, newWorktreeId, newWorktreePath, newControlCheckoutPath,
                    newBranch, newBaseCommit, newGitCommonDir, newCreationState, newVerificationState, newLastSeenState, status, createdAtEpochMillis, newLastSeenEpochMillis,
                    lastVerifiedProjectSequence, trustState, bindingVersion, completedAt, newLastSeenDetail);
        }

        // endregion
    }

    /**
     * Result of automatic provider bootstrap.
     *
     * @param binding          durable binding
     * @param fallbackEvidence whether the provider key was unavailable
     */
    public record BindingResult(Binding binding, boolean fallbackEvidence) {

        /**
         * Validates the binding result.
         */
        public BindingResult {
            Objects.requireNonNull(binding, "binding");
        }
    }

    /**
     * Workspace verification result.
     *
     * @param verified whether cwd is the assigned worktree
     * @param code     stable result code
     */
    public record WorkspaceCheck(boolean verified, String code) {
    }

    /**
     * Stable automatic binding failure.
     */
    public static final class BindingException extends Exception {

        /**
         * Serialized exception identifier.
         */
        @Serial
        private static final long serialVersionUID = 1L;

        /**
         * Stable machine-readable failure code.
         */
        private final String code;

        /**
         * Creates a binding failure.
         *
         * @param code    stable code
         * @param message safe message
         */
        public BindingException(String code, String message) {
            super(message);
            this.code = code;
        }

        /**
         * Creates a binding failure with an internal cause.
         *
         * @param code    stable code
         * @param message safe message
         * @param cause   cause
         */
        public BindingException(String code, String message, Throwable cause) {
            super(message, cause);
            this.code = code;
        }

        /**
         * Returns the stable failure code.
         *
         * @return code
         */
        public String code() {
            return code;
        }
    }

    // endregion
}
