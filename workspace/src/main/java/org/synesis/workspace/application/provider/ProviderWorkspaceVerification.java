package org.synesis.workspace.application.provider;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.provider.ProviderSessionBindingService.Binding;
import org.synesis.workspace.application.provider.ProviderSessionBindingService.WorkspaceCheck;
import org.synesis.workspace.application.provider.ProviderSessionBindingService.WorkspaceVerificationResult;
import org.synesis.workspace.infrastructure.json.ProviderJson;

import static org.synesis.workspace.application.provider.ProviderBindingFile.bindingPath;
import static org.synesis.workspace.application.provider.ProviderBindingFile.fingerprint;
import static org.synesis.workspace.application.provider.ProviderBindingFile.requireText;
import static org.synesis.workspace.application.provider.ProviderBindingFile.sessionsDirectory;
import static org.synesis.workspace.application.provider.ProviderBindingFile.write;
import static org.synesis.workspace.application.provider.ProviderConfigurationFiles.atomicWrite;
import static org.synesis.workspace.application.provider.ProviderSessionCoordinationFacts.atJudgedBase;
import static org.synesis.workspace.application.provider.ProviderSessionCoordinationFacts.hasActiveManagedAttachment;
import static org.synesis.workspace.application.provider.ProviderWorktreeGitFacts.git;
import static org.synesis.workspace.application.provider.ProviderWorktreeGitFacts.isBaseAncestor;
import static org.synesis.workspace.application.provider.ProviderWorktreeGitFacts.isWorktreeClean;
import static org.synesis.workspace.application.provider.ProviderWorktreeGitFacts.registeredWorktree;
import static org.synesis.workspace.application.provider.ProviderWorktreeGitFacts.sameFilesystemObject;
import static org.synesis.workspace.application.provider.ProviderWorktreeGitFacts.sameGitCommonDirectory;
import static org.synesis.workspace.application.provider.ProviderWorktreeGitFacts.sameOrDescendant;

/**
 * Checks that a provider event is running in exactly the worktree its binding was assigned, and
 * records workspace trust when every check passes. Each variant relaxes one named condition, such
 * as the control base having advanced, and none relaxes the control-checkout, registration, branch,
 * or ancestry checks. The public contract and its per-variant rationale are documented on the
 * matching methods of {@link ProviderSessionBindingService}; the checks live here so that the
 * order in which they fail closed is read in one place.
 */
final class ProviderWorkspaceVerification {

    // region Constants

    /**
     * The schema and verification version of a workspace verification record.
     */
    private static final int RECORD_VERSION = 1;

    /**
     * The prefix of a session's verification record in the sessions folder.
     */
    private static final String RECORD_PREFIX = "verification-";

    /**
     * The code of every check that found the workspace bound to something else, and of an unreadable one.
     */
    private static final String MISMATCH = "WORKSPACE_BINDING_MISMATCH";

    /**
     * The code of a workspace that is, or contains, the control checkout.
     */
    private static final String CONTROL_DENIED = "CONTROL_CHECKOUT_MUTATION_DENIED";

    // endregion

    // region Constructors

    /**
     * Not instantiable: every operation is static.
     */
    private ProviderWorkspaceVerification() {
    }

    // endregion

    // region Package methods

    /**
     * Verifies strictly: the worker at its base, and that base the one it is judged against.
     *
     * @param location the project
     * @param binding  the session's binding
     * @param cwd      the provider event's working directory
     * @return the check
     */
    static WorkspaceCheck verifyWorkspace(ProjectLocation location, Binding binding, Path cwd) {
        return verifyWorkspace(location, binding, cwd, true, false);
    }

    /**
     * Verifies without requiring the control base to be current, for a lane that changes nothing.
     *
     * @param location the project
     * @param binding  the session's binding
     * @param cwd      the provider event's working directory
     * @return the check
     */
    static WorkspaceCheck verifyNoChangeWorkspace(ProjectLocation location, Binding binding, Path cwd) {
        return verifyWorkspace(location, binding, cwd, false, false);
    }

    /**
     * Verifies without requiring the control base to be current, for a session an active managed attachment holds.
     *
     * @param location the project
     * @param binding  the session's binding
     * @param cwd      the provider event's working directory
     * @return the check, {@code MANAGED_ATTACHMENT_NOT_ACTIVE} without one
     */
    static WorkspaceCheck verifyManagedContinuationWorkspace(ProjectLocation location, Binding binding, Path cwd) {
        if (!hasActiveManagedAttachment(location, binding)) {
            return new WorkspaceCheck(false, "MANAGED_ATTACHMENT_NOT_ACTIVE");
        }

        return verifyWorkspace(location, binding, cwd, false, false);
    }

    /**
     * Verifies without requiring the control base to be current, for a mutation inside the session's active claim.
     *
     * @param relativePath the mutation target
     * @param location     the project
     * @param binding      the session's binding
     * @param cwd          the provider event's working directory
     * @return the check, or why the session or claim does not allow it
     */
    static WorkspaceCheck verifyClaimedMutationContinuationWorkspace(ProjectLocation location, Binding binding, Path cwd, String relativePath) {
        if (binding == null || binding.state() != ProviderBindingStatus.BOUND) {
            return new WorkspaceCheck(false, "SESSION_NOT_ACTIVE");
        }

        if (!new WorkspaceCollaborationService().hasActiveMutationClaim(location, binding, relativePath)) {
            return new WorkspaceCheck(false, "ACTIVE_MUTATION_CLAIM_REQUIRED");
        }

        return verifyWorkspace(location, binding, cwd, false, false);
    }

    /**
     * Verifies a clean worker whose head has committed past its base, for completion.
     *
     * @param location the project
     * @param binding  the session's binding
     * @param cwd      the provider event's working directory
     * @return the check
     */
    static WorkspaceCheck verifyCompletionWorkspace(ProjectLocation location, Binding binding, Path cwd) {
        return verifyWorkspace(location, binding, cwd, false, true);
    }

    /**
     * Runs every workspace check in the order they fail closed: control checkout, assigned path, registration, Git
     * common directory, branch, ancestry, generation, and optionally the control base.
     *
     * @param requireCurrentControlBase whether the base must be the one the binding is judged against now
     * @param allowCommittedGeneration  whether a clean worker may have committed past its base
     * @param location                  the project
     * @param binding                   the session's binding
     * @param cwd                       the provider event's working directory
     * @return the first failed check, or {@code WORKSPACE_VERIFIED}; an unreadable state is a mismatch
     */
    static WorkspaceCheck verifyWorkspace(ProjectLocation location, Binding binding, Path cwd, boolean requireCurrentControlBase, boolean allowCommittedGeneration) {
        if (binding == null || binding.worktreePath() == null || binding.worktreePath().isBlank()) {
            return new WorkspaceCheck(false, binding == null ? "WORKSPACE_UNVERIFIED" : binding.lastSeenState());
        }

        try {
            var root = location.root().toAbsolutePath().normalize();
            var assigned = Path.of(binding.worktreePath()).toAbsolutePath().normalize();
            var actual = Objects.requireNonNull(cwd, "cwd").toAbsolutePath().normalize();
            if (sameFilesystemObject(actual, root)) {
                return new WorkspaceCheck(false, CONTROL_DENIED);
            }

            if (sameOrDescendant(assigned, root) || !sameFilesystemObject(root, Path.of(binding.controlCheckoutPath()))) {
                return new WorkspaceCheck(false, CONTROL_DENIED);
            }

            if (!Files.isDirectory(assigned) || !sameFilesystemObject(actual, assigned)) {
                return new WorkspaceCheck(false, "WORKSPACE_TRANSITION_REQUIRED");
            }

            if (!registeredWorktree(root, assigned, binding)) {
                return new WorkspaceCheck(false, "WORKTREE_NOT_REGISTERED");
            }

            if (!sameGitCommonDirectory(root, assigned, binding)) {
                return new WorkspaceCheck(false, MISMATCH);
            }

            var head = ProviderWorktreeGitFacts.head(assigned);
            if (!binding.branch().equals(head.branch())) {
                return new WorkspaceCheck(false, MISMATCH);
            }

            if (!isBaseAncestor(assigned, binding.baseCommit(), head.commit())) {
                return new WorkspaceCheck(false, MISMATCH);
            }

            var currentWorkerHead = head.commit();
            if (!binding.baseCommit().equals(currentWorkerHead) && (!allowCommittedGeneration || !isWorktreeClean(binding))) {
                return new WorkspaceCheck(false, "WORKSPACE_GENERATION_MISMATCH");
            }

            if (requireCurrentControlBase && !atJudgedBase(location, binding, git(root, "rev-parse", "HEAD"))) {
                return new WorkspaceCheck(false, "CONTROL_BASE_ADVANCED");
            }

            return new WorkspaceCheck(true, "WORKSPACE_VERIFIED");
        } catch (Exception failure) {
            return new WorkspaceCheck(false, MISMATCH);
        }
    }

    /**
     * Verifies one exact session's workspace against the real filesystem and Git, then marks the binding's trust verified
     * and writes a verification record. No other active session may own the worktree.
     *
     * @param service   the binding service whose bindings are read
     * @param location  the project
     * @param provider  the provider ID
     * @param sessionId the exact session; {@code null} is refused
     * @param cwd       the provider's working directory
     * @return the outcome, with the updated binding on success
     */
    static WorkspaceVerificationResult verifyWorkspaceTrust(ProviderSessionBindingService service, ProjectLocation location, String provider, String sessionId, Path cwd) {
        Objects.requireNonNull(location, "location");
        requireText(provider, "provider");
        if (cwd == null) {
            return new WorkspaceVerificationResult(false, "WORKSPACE_UNVERIFIED", null, null);
        }

        try {
            var bindings = service.list(location, provider);
            if (bindings.isEmpty()) {
                return new WorkspaceVerificationResult(false, "SESSION_UNBOUND", null, null);
            }

            if (sessionId == null || sessionId.isBlank()) {
                return new WorkspaceVerificationResult(false, "SESSION_ID_REQUIRED", null, null);
            }

            var binding = bindings.stream().filter(candidate -> sessionId.equals(candidate.sessionId())).findFirst().orElse(null);
            if (binding == null || binding.state() != ProviderBindingStatus.BOUND) {
                return new WorkspaceVerificationResult(false, "SESSION_UNBOUND", null, null);
            }

            if (binding.worktreePath() == null || binding.worktreePath().isBlank()) {
                return new WorkspaceVerificationResult(false, "WORKSPACE_UNASSIGNED", null, binding);
            }

            var root = location.root().toAbsolutePath().normalize();
            var assigned = Path.of(binding.worktreePath()).toAbsolutePath().normalize();
            var actual = cwd.toAbsolutePath().normalize();
            if (sameOrDescendant(assigned, root) || sameFilesystemObject(actual, root)) {
                return new WorkspaceVerificationResult(false, CONTROL_DENIED, null, binding);
            }

            if (!Files.isDirectory(assigned)) {
                return new WorkspaceVerificationResult(false, "WORKTREE_DIRECTORY_MISSING", null, binding);
            }

            var canonicalAssigned = assigned.toRealPath();
            if (!sameFilesystemObject(actual, assigned)) {
                return new WorkspaceVerificationResult(false, "WORKSPACE_TRANSITION_REQUIRED", null, binding);
            }

            for (var other : bindings) {
                if (!other.sessionId().equals(binding.sessionId()) && !other.state().releasesWorktree() && other.worktreePath() != null
                        && sameFilesystemObject(Path.of(other.worktreePath()).toAbsolutePath().normalize(), assigned)) {
                    return new WorkspaceVerificationResult(false, "DUPLICATE_ACTIVE_WORKTREE", null, binding);
                }
            }
            if (!registeredWorktree(root, assigned, binding)) {
                return new WorkspaceVerificationResult(false, "WORKTREE_NOT_REGISTERED", null, binding);
            }

            if (!sameGitCommonDirectory(root, assigned, binding)) {
                return new WorkspaceVerificationResult(false, MISMATCH, null, binding);
            }

            var head = ProviderWorktreeGitFacts.head(assigned);
            if (!binding.branch().equals(head.branch())) {
                return new WorkspaceVerificationResult(false, MISMATCH, null, binding);
            }

            var headCommit = head.commit();
            if (!isBaseAncestor(assigned, binding.baseCommit(), headCommit)) {
                return new WorkspaceVerificationResult(false, MISMATCH, null, binding);
            }

            var now = System.currentTimeMillis();
            var evidenceRaw = location.projectId().toString() + "|" + canonicalAssigned + "|" + binding.branch() + "|" + headCommit + "|" + now;
            var evidenceDigest = fingerprint(evidenceRaw);

            var verifiedBinding = binding.withVerifiedWorkspaceTrust(now);

            write(bindingPath(location, provider, binding.providerInstanceFingerprint()), verifiedBinding);

            var verRecord = new LinkedHashMap<String, Object>();
            verRecord.put("schemaVersion", RECORD_VERSION);
            verRecord.put("verificationVersion", RECORD_VERSION);
            verRecord.put("sessionId", binding.sessionId());
            verRecord.put("projectId", location.projectId().toString());
            verRecord.put("provider", provider);
            verRecord.put("verificationTimestamp", now);
            verRecord.put("repositoryIdentity", location.projectId().toString());
            verRecord.put("canonicalWorktreePath", canonicalAssigned.toString());
            verRecord.put("branch", binding.branch());
            verRecord.put("headCommit", headCommit);
            verRecord.put("evidenceDigest", evidenceDigest);
            verRecord.put("workspaceTrust", "VERIFIED");

            var evidenceFile = sessionsDirectory(location).resolve(RECORD_PREFIX + binding.sessionId() + ".json");
            atomicWrite(evidenceFile, ProviderJson.write(verRecord) + System.lineSeparator());

            return new WorkspaceVerificationResult(true, "WORKSPACE_VERIFIED", evidenceDigest, verifiedBinding);
        } catch (Exception failure) {
            return new WorkspaceVerificationResult(false, MISMATCH, null, null);
        }
    }

    // endregion
}
