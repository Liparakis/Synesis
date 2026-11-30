package org.synesis.workspace.application.collaboration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.synesis.coordination.domain.collaboration.LaneGrant;
import org.synesis.coordination.domain.task.TaskSnapshotRecord;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.workspace.agent.AgentNextAction;
import org.synesis.workspace.agent.AgentReason;
import org.synesis.workspace.agent.AgentResponse;
import org.synesis.workspace.agent.AgentStatus;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.control.CodeExchange;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.project.SignedUnsandboxedAllowance;
import org.synesis.workspace.application.project.execution.ExecutionRequest;
import org.synesis.workspace.application.project.execution.ExecutionResult;
import org.synesis.workspace.application.project.execution.ProjectProcessExecutor;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.application.provider.session.SessionAuthorityResolver;
import org.synesis.workspace.application.task.SnapshotRefs;
import org.synesis.workspace.lifecycle.process.GitProcessRunner;

/**
 * Resolves the immutable snapshot authorized by a consumed REVIEW grant.
 *
 * <p>A review participant may still have legitimate uncommitted work in its
 * own lane when another participant integrates a snapshot.  That lane must remain protected and
 * cannot be rebound merely to make review reads work. This service therefore creates a separate,
 * disposable detached worktree at the exact immutable snapshot commit.  It grants no write
 * ownership and is never used for patches or lane completion.</p>
 *
 * @since 1.0
 */
@SuppressWarnings("DuplicatedCode")
public final class ReviewSnapshotAccessService {

    // region Fields

    /**
     * Resolves the project and creates only disposable review worktrees.
     */
    private final ProjectApplicationService projectService;

    /**
     * Enforces exact connection and review-authority identity.
     */
    private final SessionAuthorityResolver authorityResolver;

    /**
     * Runs read-only commands inside the immutable review workspace.
     */
    private final ProjectProcessExecutor processExecutor;

    // endregion

    // region Constructors

    /**
     * Creates an immutable review access service.
     */
    public ReviewSnapshotAccessService() {
        this.projectService = new ProjectApplicationService();
        this.authorityResolver = new SessionAuthorityResolver(new ProviderSessionBindingService());
        this.processExecutor = SignedUnsandboxedAllowance.executor();
    }

    // endregion

    // region Public methods

    /**
     * Resolves the single pending review snapshot authorized for one exact provider connection.
     *
     * <p>No access is returned for an unconsumed, replayed, already-decided,
     * missing, or unrelated grant.  Multiple simultaneous pending review grants are rejected rather
     * than guessed.</p>
     *
     * @param projectRoot          control project root
     * @param provider             provider identifier
     * @param connectionInstanceId exact MCP connection identity
     * @return available, absent, or fail-closed review access
     */
    public AccessResult resolve(Path projectRoot, String provider, String connectionInstanceId) {
        Objects.requireNonNull(projectRoot, "projectRoot");
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(connectionInstanceId, "connectionInstanceId");
        Path root = projectRoot.toAbsolutePath().normalize();
        try {
            if (!Files.exists(root.resolve(".synesis/project.json"))) {
                return new AccessResult(null, null);
            }
            ProjectLocation location = projectService.locate(root);
            ProviderSessionBindingService.Binding binding;
            try {
                binding = authorityResolver.resolveReview(location, provider, connectionInstanceId);
            } catch (Exception noReviewBinding) {
                return new AccessResult(null, null);
            }
            Path coordination = location.coordinationDirectory();
            if (!Files.exists(coordination.resolve("events"))) {
                return new AccessResult(null, null);
            }
            PredictionEventStore store = location.openCoordinationStore();
            String participant = WorkspaceCollaborationService.participantHandle(binding.sessionId());
            List<GrantSnapshot> candidates = store.workGroupProjection().grants().stream().filter(grant -> grant.targetParticipant().equals(participant))
                    // The consumed grant created by LANE_CONTINUATION_ACCEPTED is a
                    // lifecycle receipt, not review authority.  It carries the
                    // successor participant and intent so the continuation remains
                    // auditable, but must never redirect that producer to an
                    // immutable review worktree.
                    .filter(grant -> !store.workGroupProjection().continuationGrant(grant.grantId())).filter(grant -> !store.workGroupProjection().grantSuperseded(grant.grantId()))
                    .filter(grant -> !store.workGroupProjection().grantRevoked(grant.identity()))
                    .filter(grant -> store.workGroupProjection().grantConsumed(grant.grantId())).filter(grant -> store.workGroupProjection().reviewValidationForGrant(grant.grantId()).isEmpty())
                    .map(grant -> snapshotFor(store, grant)).flatMap(Optional::stream).toList();
            if (candidates.isEmpty()) {
                return new AccessResult(null, null);
            }
            if (candidates.size() != 1) {
                return new AccessResult(null, "REVIEW_SNAPSHOT_AMBIGUOUS");
            }
            GrantSnapshot candidate = candidates.getFirst();
            CodeExchange.ensureCommit(location.coordinationDirectory(), location.projectId(), location.root(), candidate.snapshot().commitSha());
            verifySnapshotRef(location.root(), candidate.snapshot());
            Path worktree = ensureReviewWorktree(location.root(), location.projectId(), candidate.grant(), candidate.snapshot());
            return new AccessResult(new Access(candidate.grant(), candidate.snapshot(), worktree), null);
        } catch (Exception failure) {
            String message = failure.getMessage();
            return new AccessResult(null, message == null || message.isBlank() ? "REVIEW_SNAPSHOT_ACCESS_FAILED" : message);
        }
    }

    /**
     * Executes a bounded command in the immutable review workspace when the caller has a pending
     * authorized review.  The normal lane command path is used when no review access exists.
     *
     * @param projectRoot          control project root
     * @param provider             provider identifier
     * @param connectionInstanceId exact MCP connection identity
     * @param argv                 direct executable and arguments
     * @param workingDirectory     relative review workspace directory
     * @param timeoutSeconds       bounded timeout, or null for the default
     * @return review command response, or null when no review is pending
     */
    public AgentResponse runReviewCommand(Path projectRoot, String provider, String connectionInstanceId, List<String> argv, String workingDirectory, Integer timeoutSeconds) {
        AccessResult resolved = resolve(projectRoot, provider, connectionInstanceId);
        if (!resolved.available()) {
            return resolved.denied() ? blocked(resolved.error()) : null;
        }
        Access access = resolved.access();
        ExecutionResult execution = processExecutor.execute(new ExecutionRequest(argv, access.worktreePath(), workingDirectory, timeoutSeconds, projectRoot));
        Map<String, Object> result = new LinkedHashMap<>(execution.toMap());
        result.put("workspace", "immutable_review_snapshot");
        result.put("reviewGrantId", access.grant().grantId().toString());
        result.put("reviewSnapshotId", access.snapshot().snapshotId());
        result.put("reviewCommitSha", access.snapshot().commitSha());
        return execution.toAgentResponse(result);
    }

    /**
     * Removes one exact disposable review workspace after its decision.
     *
     * @param projectRoot control project root
     * @param grantId     exact consumed review grant
     */
    public void remove(Path projectRoot, UUID grantId) {
        if (projectRoot == null || grantId == null) {
            return;
        }
        Path root = projectRoot.toAbsolutePath().normalize();
        Path reviewRoot = resolveReviewRoot(readProjectId(root));
        Path worktree = reviewRoot.resolve(grantId.toString()).toAbsolutePath().normalize();
        if (!worktree.startsWith(reviewRoot) || !Files.exists(worktree)) {
            return;
        }
        try {
            GitProcessRunner.run(root, "worktree", "remove", "--force", worktree.toString());
        } catch (Exception ignored) {
            // The immutable decision remains authoritative; Doctor can report
            // an abandoned disposable review workspace for later reconciliation.
        }
    }

    // endregion

    // region Helpers

    /**
     * Finds the snapshot a grant authorizes: the one it names, or the one of its target lane at its epoch.
     *
     * @param store the project log
     * @param grant the review grant
     * @return the grant with its snapshot, or empty when the log holds none that matches
     */
    private static Optional<GrantSnapshot> snapshotFor(PredictionEventStore store, LaneGrant grant) {
        // A grant that names its snapshot finds it by ID: a re-merge snapshot is outside its task's history
        // (ADR-0098 step 5).
        Stream<TaskSnapshotRecord> named = grant.snapshotId() == null
                ? store.taskCompletionProjection().allSnapshots().stream()
                : store.taskCompletionProjection().findSnapshotById(grant.snapshotId()).stream();
        return named.filter(snapshot -> grant.snapshotId() == null || grant.snapshotId().equals(snapshot.snapshotId()))
                .filter(snapshot -> snapshot.provenance().workGroupId().equals(grant.workGroupId())).filter(snapshot -> snapshot.provenance().laneId().equals(grant.targetIntentId()))
                .filter(snapshot -> snapshot.provenance().claimEpoch() == grant.claimEpoch()).map(snapshot -> new GrantSnapshot(grant, snapshot)).findFirst();
    }

    /**
     * Checks that a snapshot's ref is the one its ID names and still points at its commit.
     *
     * @param controlRoot the control checkout
     * @param snapshot    the snapshot
     * @throws IOException with a stable code when the ref or its commit does not match
     */
    private static void verifySnapshotRef(Path controlRoot, TaskSnapshotRecord snapshot) throws IOException {
        String expectedRef = SnapshotRefs.snapshotRef(snapshot.snapshotId());
        if (!expectedRef.equals(snapshot.provenance().snapshotRef())) {
            throw new IOException("REVIEW_SNAPSHOT_REF_MISMATCH");
        }
        String resolved = GitProcessRunner.run(controlRoot, "rev-parse", expectedRef + "^{commit}");
        if (!snapshot.commitSha().equals(resolved)) {
            throw new IOException("REVIEW_SNAPSHOT_COMMIT_MISMATCH");
        }
    }

    /**
     * Returns the disposable review worktree of a grant at the snapshot's commit, making it when needed. A worktree left at
     * another commit is refused, and a dirty one is replaced, so a review always reads the snapshot as published.
     *
     * @param controlRoot the control checkout
     * @param projectId   the project
     * @param grant       the review grant
     * @param snapshot    the snapshot
     * @return the review worktree
     * @throws IOException with a stable code when the worktree cannot be made or verified
     */
    private static Path ensureReviewWorktree(Path controlRoot, UUID projectId, LaneGrant grant, TaskSnapshotRecord snapshot) throws IOException {
        Path reviewRoot = resolveReviewRoot(projectId.toString());
        if (reviewRoot.startsWith(controlRoot) || controlRoot.startsWith(reviewRoot)) {
            throw new IOException("REVIEW_WORKSPACE_PATH_INVALID");
        }
        Files.createDirectories(reviewRoot);
        Path worktree = reviewRoot.resolve(grant.grantId().toString()).toAbsolutePath().normalize();
        if (!worktree.startsWith(reviewRoot)) {
            throw new IOException("REVIEW_WORKSPACE_PATH_INVALID");
        }
        if (Files.exists(worktree)) {
            if (!Files.isDirectory(worktree)) {
                throw new IOException("REVIEW_WORKSPACE_INVALID");
            }
            String head = GitProcessRunner.run(worktree, "rev-parse", "HEAD");
            if (!snapshot.commitSha().equals(head)) {
                throw new IOException("REVIEW_WORKSPACE_COMMIT_MISMATCH");
            }
            String dirty = GitProcessRunner.run(worktree, "status", "--porcelain", "--untracked-files=all");
            if (dirty.isBlank()) {
                return worktree;
            }
            GitProcessRunner.run(controlRoot, "worktree", "remove", "--force", worktree.toString());
        }
        GitProcessRunner.run(controlRoot, "worktree", "add", "--detach", worktree.toString(), snapshot.commitSha());
        String head = GitProcessRunner.run(worktree, "rev-parse", "HEAD");
        if (!snapshot.commitSha().equals(head)) {
            throw new IOException("REVIEW_WORKSPACE_COMMIT_MISMATCH");
        }
        return worktree;
    }

    /**
     * Returns the folder of a project's review worktrees, outside every checkout.
     *
     * @param projectId the project
     * @return the review root under the local application data
     */
    private static Path resolveReviewRoot(String projectId) {
        String base = System.getenv("LOCALAPPDATA");
        if (base == null || base.isBlank()) {
            base = Path.of(System.getProperty("user.home"), ".synesis").toString();
        }
        return Path.of(base, "Synesis", "workspaces", projectId, "review").toAbsolutePath().normalize();
    }

    /**
     * Reads a project's ID, or a placeholder when it cannot be located.
     *
     * @param projectRoot the project root
     * @return the project ID text
     */
    private static String readProjectId(Path projectRoot) {
        try {
            return new ProjectApplicationService().locate(projectRoot).projectId().toString();
        } catch (Exception failure) {
            return "unknown-project";
        }
    }

    /**
     * Builds a refusal with a stable error code.
     *
     * @param error the error code
     * @return the blocked answer
     */
    private static AgentResponse blocked(String error) {
        return new AgentResponse(AgentStatus.BLOCKED, AgentReason.POLICY_DENIED, AgentNextAction.RETRY, Map.of("error", error));
    }

    // endregion

    // region Types

    /**
     * Result of resolving the caller's current review snapshot.
     *
     * @param access resolved immutable review access, or {@code null}
     * @param error  fail-closed error code, or {@code null} when access is absent
     */
    public record AccessResult(Access access, String error) {

        /**
         * Validates that an access result is either available, absent, or denied.
         */
        public AccessResult {
            if (access != null && error != null) {
                throw new IllegalArgumentException("review access cannot contain access and error");
            }
        }

        /**
         * Returns whether a consumed grant authorizes snapshot access.
         *
         * @return true when the immutable snapshot workspace is available
         */
        public boolean available() {
            return access != null;
        }

        /**
         * Returns whether a review record was present but failed closed.
         *
         * @return true when access was denied due to invalid review state
         */
        public boolean denied() {
            return access == null && error != null;
        }
    }

    /**
     * Authorized immutable review workspace.
     *
     * @param grant        consumed single-use REVIEW grant
     * @param snapshot     immutable task snapshot authorized by the grant
     * @param worktreePath detached disposable review worktree
     */
    public record Access(LaneGrant grant, TaskSnapshotRecord snapshot, Path worktreePath) {

        /**
         * Validates access values and normalizes the workspace path.
         */
        public Access {
            Objects.requireNonNull(grant, "grant");
            Objects.requireNonNull(snapshot, "snapshot");
            Objects.requireNonNull(worktreePath, "worktreePath");
            worktreePath = worktreePath.toAbsolutePath().normalize();
        }
    }

    /**
     * Couples an authorized grant with the immutable snapshot it permits.
     */
    private record GrantSnapshot(LaneGrant grant, TaskSnapshotRecord snapshot) {

    }

    // endregion
}
