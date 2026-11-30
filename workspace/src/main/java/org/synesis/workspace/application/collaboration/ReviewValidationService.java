package org.synesis.workspace.application.collaboration;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.synesis.coordination.domain.collaboration.LaneGrant;
import org.synesis.coordination.domain.collaboration.ReviewValidationPayload;
import org.synesis.coordination.domain.collaboration.WorkGroup;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.domain.identity.LaneGrantId;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.domain.task.TaskCompletionState;
import org.synesis.coordination.domain.task.TaskSnapshotRecord;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.coordination.persistence.ProjectAppendLock;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.workspace.agent.AgentNextAction;
import org.synesis.workspace.agent.AgentReason;
import org.synesis.workspace.agent.AgentResponse;
import org.synesis.workspace.agent.AgentStatus;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.provider.ProviderManualService;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.application.provider.session.SessionAuthorityResolver;

/**
 * Records a grant-authorized decision over an immutable work-group snapshot.
 */
public final class ReviewValidationService {

    // region Fields

    /**
     * Locates the control project.
     */
    private final ProjectApplicationService projectService = new ProjectApplicationService();

    /**
     * Finds the caller's session binding.
     */
    private final ProviderSessionBindingService bindingService = new ProviderSessionBindingService();

    /**
     * Resolves the caller's exact review authority.
     */
    private final SessionAuthorityResolver authorityResolver = new SessionAuthorityResolver(bindingService);

    /**
     * Requires that the provider's manual has been attested.
     */
    private final ProviderManualService manualService = new ProviderManualService();

    /**
     * Resolves the immutable snapshot a review grant authorizes.
     */
    private final ReviewSnapshotAccessService reviewSnapshotAccessService = new ReviewSnapshotAccessService();

    // endregion

    // region Constructors

    /**
     * Creates the review validation service.
     */
    public ReviewValidationService() {
    }

    // endregion

    // region Public methods

    /**
     * Consumes no authority itself; records a decision only after the targeted grant was consumed.
     *
     * @param request review decision request
     * @return completed decision or fail-closed blocked response
     */
    public AgentResponse validate(ValidateRequest request) {
        Objects.requireNonNull(request, "request");
        try {
            manualService.requireAttested(request.provider());
            Path root = request.projectRoot().toAbsolutePath().normalize();
            if (!Files.exists(root.resolve(".synesis/project.json"))) {
                return blocked("WORKSPACE_NOT_READY", AgentNextAction.ENSURE_SESSION);
            }
            ProjectLocation location = projectService.locate(root);
            ProviderSessionBindingService.Binding binding = authorityResolver.resolveReview(location, request.provider(), request.connectionInstanceId());
            NodeIdentity identity = location.loadOrCreateIdentity();
            String reviewer = WorkspaceCollaborationService.participantHandle(binding.sessionId());
            Path coordDir = location.coordinationDirectory();
            try (ProjectAppendLock appendLock = ProjectAppendLock.acquire(coordDir)) {
                if (!appendLock.isHeld()) {
                    throw new IOException("event append lock unavailable");
                }
                PredictionEventStore store = location.openCoordinationStore();
                LaneGrant grant = grantNamedBy(store, request, reviewer);
                if (store.workGroupProjection().continuationGrant(grant.grantId())) {
                    return blocked("REVIEW_SELF_APPROVAL_FORBIDDEN", AgentNextAction.RETRY);
                }
                if (!grant.targetParticipant().equals(reviewer)) {
                    return blocked("REVIEW_GRANT_TARGET_MISMATCH", AgentNextAction.RETRY);
                }
                if (!grant.targetIntentId().equals(request.intentId()) || grant.claimEpoch() != request.claimEpoch()) {
                    return blocked("REVIEW_GRANT_BINDING_MISMATCH", AgentNextAction.RETRY);
                }
                if (!store.workGroupProjection().grantConsumed(grant.grantId())) {
                    return blocked("REVIEW_GRANT_NOT_CONSUMED", AgentNextAction.REQUEST_COORDINATION);
                }
                TaskSnapshotRecord snapshot = store.taskCompletionProjection().findSnapshotById(request.snapshotId()).orElseThrow(() -> new IOException("REVIEW_SNAPSHOT_NOT_FOUND"));
                if (grant.snapshotId() != null && !grant.snapshotId().equals(snapshot.snapshotId())) {
                    return blocked("REVIEW_SNAPSHOT_MISMATCH", AgentNextAction.RETRY);
                }
                if (snapshot.provenance().participant().equals(reviewer)) {
                    return blocked("REVIEW_SELF_APPROVAL_FORBIDDEN", AgentNextAction.RETRY);
                }
                if (!snapshot.provenance().workGroupId().equals(grant.workGroupId()) || !snapshot.provenance().laneId().equals(grant.targetIntentId()) || snapshot.provenance().claimEpoch() != grant.claimEpoch()) {
                    return blocked("REVIEW_SNAPSHOT_MISMATCH", AgentNextAction.RETRY);
                }
                // While the reviewers disagree, a reviewer may replace its own verdict on its grant; that speaks of the
                // snapshot it was granted, whatever a rejection did to the author's lane since (ADR-0098 step 7).
                boolean replacing = store.workGroupProjection().reviewValidationForGrant(grant.grantId()).isPresent()
                        && store.taskCompletionProjection().snapshotState(snapshot.snapshotId()).orElse(null)
                        == TaskCompletionState.REVIEW_DISPUTED;
                var targetIntent = store.collaborationProjection().intent(grant.targetIntentId());
                if (!replacing && targetIntent.isPresent() && (targetIntent.get().status() != WorkIntent.Status.ANNOUNCED || targetIntent.get().version() != grant.claimEpoch()
                        || !targetIntent.get().taskId().equals(snapshot.taskId()) || !targetIntent.get().participant().equals(snapshot.provenance().participant()) || !targetIntent.get().authorityLineageId()
                        .equals(snapshot.provenance().authorityLineageId()))) {
                    return blocked("REVIEW_GRANT_STALE", AgentNextAction.RETRY);
                }
                String normalizedResult = request.result().trim().toUpperCase(Locale.ROOT);
                if (normalizedResult.equals("ACCEPT")) {
                    normalizedResult = "ACCEPTED";
                }
                if (normalizedResult.equals("REJECT")) {
                    normalizedResult = "REJECTED";
                }
                if (!normalizedResult.equals("ACCEPTED") && !normalizedResult.equals("REJECTED")) {
                    return blocked("REVIEW_RESULT_INVALID", AgentNextAction.RETRY);
                }
                if (normalizedResult.equals("REJECTED") && (request.reason() == null || request.reason().isBlank())) {
                    return blocked("REVIEW_REJECTION_REASON_REQUIRED", AgentNextAction.RETRY);
                }
                var decision = new ReviewValidationPayload(grant.grantId(),
                        grant.workGroupId(),
                        grant.targetIntentId(),
                        grant.targetParticipant(),
                        grant.claimEpoch(),
                        snapshot.taskId(),
                        snapshot.snapshotId(),
                        normalizedResult,
                        request.reason(),
                        snapshot.provenance().participant());
                var existing = store.workGroupProjection().reviewValidationForGrant(grant.grantId());
                if (existing.isPresent() && !existing.get().equals(decision) && !replacing) {
                    return blocked("REVIEW_DECISION_CONFLICT", AgentNextAction.RETRY);
                }
                var snapshotState = store.taskCompletionProjection().snapshotState(snapshot.snapshotId());
                if (snapshotState.isPresent() && (snapshotState.get() == TaskCompletionState.INTEGRATED
                        || snapshotState.get() == TaskCompletionState.REVIEW_ACCEPTED
                        || snapshotState.get().refused()) && existing.isEmpty()) {
                    return blocked("REVIEW_SNAPSHOT_ALREADY_RESOLVED", AgentNextAction.RETRY);
                }
                if (existing.isEmpty()) {
                    UUID eventId = validationEventId(grant.grantId(), snapshot.snapshotId());
                    store.append(eventId, PredictionEventType.REVIEW_VALIDATION_RECORDED, identity.nodeId(), decision.encode(), identity);
                } else if (replacing && !existing.get().result().equals(decision.result())) {
                    // A replacement is a new entry of its own: the first verdict stays on record.
                    store.append(UUID.randomUUID(), PredictionEventType.REVIEW_VALIDATION_RECORDED, identity.nodeId(), decision.encode(), identity);
                }
                WorkGroup group = store.workGroupProjection().group(grant.workGroupId()).orElseThrow(() -> new IOException("WORK_GROUP_NOT_FOUND"));
                reviewSnapshotAccessService.remove(root, grant.grantId());
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("grantId", grant.grantId().toString());
                result.put("snapshotId", snapshot.snapshotId());
                result.put("workGroupId", group.workGroupId().toString());
                result.put("result", normalizedResult);
                result.put("workGroupStatus", group.status().name());
                if (normalizedResult.equals("REJECTED")) {
                    Map<String, Object> route = new LinkedHashMap<>();
                    route.put("targetParticipant", snapshot.provenance().participant());
                    route.put("targetIntentId", snapshot.provenance().laneId().toString());
                    route.put("snapshotId", snapshot.snapshotId());
                    route.put("workGroupId", snapshot.provenance().workGroupId().toString());
                    route.put("nextAction", "get_next_action");
                    route.put("state", "REVISION_REQUIRED");
                    route.put("claimEpoch",
                            store.collaborationProjection().intent(snapshot.provenance().laneId()).map(WorkIntent::version).orElse(snapshot.provenance().claimEpoch()));
                    route.put("authorityLineageId", snapshot.provenance().authorityLineageId().toString());
                    result.put("route", route);
                }
                return new AgentResponse(AgentStatus.COMPLETED, null, null, result);
            }
        } catch (Exception failure) {
            return blocked(failure.getMessage() == null ? "REVIEW_VALIDATION_FAILED" : failure.getMessage(), AgentNextAction.RETRY);
        }
    }

    // endregion

    // region Package methods

    /**
     * Derives the stable event ID of one review validation, so a retried verdict is the same entry.
     *
     * @param grantId    the review grant
     * @param snapshotId the reviewed snapshot
     * @return the name-based event ID
     */
    static UUID validationEventId(UUID grantId, String snapshotId) {
        return UUID.nameUUIDFromBytes(("review-validation:" + grantId + ":" + snapshotId).getBytes(StandardCharsets.UTF_8));
    }

    // endregion

    // region Helpers

    /**
     * Builds a refusal with a stable error code.
     *
     * @param error  the error code
     * @param action the action the caller takes next
     * @return the blocked answer
     */
    private static AgentResponse blocked(String error, AgentNextAction action) {
        return new AgentResponse(AgentStatus.BLOCKED, AgentReason.POLICY_DENIED, action, Map.of("error", error));
    }

    /**
     * The grant a decision is recorded against. The ID adds no authority to what the other fields prove (the reviewer's
     * session, the snapshot, the intent and the epoch are all checked against the grant), and an agent copies a UUID
     * wrong: s5-run32's reviewer sent the same wrong ID three times, was refused each time and gave up, so the snapshot
     * stayed {@code REVIEW_PENDING} and both computers waited on it until their runs timed out. An ID that names no grant therefore stands for the one
     * consumed grant this session holds on the snapshot; with none or several the request is refused, and an ID that
     * names a grant of someone else is refused by the checks that follow.
     */
    private static LaneGrant grantNamedBy(PredictionEventStore store, ValidateRequest request, String reviewer) throws IOException {
        var projection = store.workGroupProjection();
        var named = projection.grants().stream().filter(value -> value.grantId().equals(request.grantId())).findFirst();
        if (named.isPresent()) {
            return named.get();
        }
        var held = projection.grants().stream().filter(value -> value.targetParticipant().equals(reviewer) && request.snapshotId().equals(value.snapshotId())
                && projection.grantConsumed(value.grantId()) && !projection.grantRevoked(new LaneGrantId(value.grantId()))
                && !projection.grantSuperseded(value.grantId()) && !projection.continuationGrant(value.grantId())).toList();
        if (held.size() != 1) {
            throw new IOException("LANE_GRANT_NOT_FOUND");
        }
        return held.get(0);
    }

    // endregion

    // region Types

    /**
     * Parameters for one review decision.
     *
     * @param projectRoot          project root
     * @param provider             provider identifier
     * @param connectionInstanceId provider connection instance
     * @param grantId              targeted review grant
     * @param snapshotId           immutable snapshot under review
     * @param intentId             reviewed owner intent
     * @param claimEpoch           reviewed owner claim epoch
     * @param result               ACCEPTED or REJECTED decision
     * @param reason               actionable rejection reason, when rejected
     */
    public record ValidateRequest(Path projectRoot, String provider, String connectionInstanceId, UUID grantId, String snapshotId, UUID intentId, long claimEpoch, String result, String reason) {

        /**
         * Validates required request fields and normalizes only structural whitespace.
         */
        public ValidateRequest {
            Objects.requireNonNull(projectRoot, "projectRoot");
            Objects.requireNonNull(provider, "provider");
            Objects.requireNonNull(connectionInstanceId, "connectionInstanceId");
            Objects.requireNonNull(grantId, "grantId");
            Objects.requireNonNull(snapshotId, "snapshotId");
            Objects.requireNonNull(intentId, "intentId");
            Objects.requireNonNull(result, "result");
            if (claimEpoch < 1) {
                throw new IllegalArgumentException("claimEpoch must be positive");
            }
        }
    }

    // endregion
}
