package org.synesis.coordination.domain.capability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.domain.collaboration.CollaborationCodec;
import org.synesis.coordination.domain.collaboration.LaneContinuation;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.domain.integration.ImplementationEventPayload;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.link.identity.IdentityBootstrap;

/** Verifies capability authority follows continuation without losing accepted implementation state. */
final class CapabilityContinuationProjectionTest {

    // region Constants

    /**
     * The capability every request in this test asks for.
     */
    private static final String CAPABILITY = "catalog.lookup";

    /**
     * The node of the requesting lane.
     */
    private static final String REQUESTER_NODE = "requester-node";

    /**
     * The supervisor of the requesting lane.
     */
    private static final String REQUESTER_SUPERVISOR = "requester-supervisor";

    /**
     * The worker of the requesting lane.
     */
    private static final String REQUESTER_WORKER = "requester-worker";

    /**
     * The node of the owning lane.
     */
    private static final String OWNER_NODE = "owner-node";

    /**
     * The supervisor of the owning lane.
     */
    private static final String OWNER_SUPERVISOR = "owner-supervisor";

    /**
     * The worker of the owning lane.
     */
    private static final String OWNER_WORKER = "owner-worker";

    /**
     * The node of the continuing lane.
     */
    private static final String SUCCESSOR_NODE = "successor-node";

    /**
     * The supervisor of the continuing lane.
     */
    private static final String SUCCESSOR_SUPERVISOR = "successor-supervisor";

    /**
     * The worker of the continuing lane.
     */
    private static final String SUCCESSOR_WORKER = "successor-worker";

    /**
     * The commit the implementation is published at.
     */
    private static final String COMMIT = "commit-one";

    /**
     * The file the implementation changes.
     */
    private static final String TASK_STORE_FILE = "task_store.py";

    /**
     * The snapshot reference named by a continuation.
     */
    private static final String SNAPSHOT_HASH = "snapshot#hash";

    /**
     * The participant that continues the owner lane.
     */
    private static final String OWNER_SUCCESSOR_AGENT = "agt_owner_successor";

    /**
     * The inputs text of the lookup contract.
     */
    private static final String LOOKUP_INPUT = "id: UUID";

    /**
     * The output text of the lookup contract.
     */
    private static final String LOOKUP_OUTPUT = "value: string";

    /**
     * The acceptance test of the lookup contract.
     */
    private static final String LOOKUP_TEST = "lookup returns value";

    // endregion

    // region Tests

    /**
     * When the requester lane continues, the request moves to the successor, keeps its published implementation and
     * revision, and drops the old validation context.
     */
    @Test
    void requesterContinuationRestagesInspectionAndPreservesTheImplementation(@TempDir Path temp) throws Exception {
        var projectId = UUID.randomUUID();
        var signer = new IdentityBootstrap(temp.resolve("link")).loadOrCreate().identity();
        var handle = new CapabilityRequestHandle("req_01234567890123456789012345678901");
        var lineage = UUID.randomUUID();
        var contract = new CapabilityContract("lookup", LOOKUP_INPUT, LOOKUP_OUTPUT, List.of("stable"),
                "not found", "none", "pure", "v1", "local", "serialized", List.of(LOOKUP_TEST));
        var projection = new CapabilityRequestProjection();
        apply(projection, projectId, signer, 1, PredictionEventType.CAPABILITY_REQUEST_CREATED,
                new CapabilityRequestPayload(handle, CAPABILITY, REQUESTER_NODE, REQUESTER_SUPERVISOR, REQUESTER_WORKER,
                        OWNER_NODE, OWNER_SUPERVISOR, OWNER_WORKER, lineage, contract, CapabilityLifecycleState.AWAITING_OWNER, null, 0).encode());
        apply(projection, projectId, signer, 2, PredictionEventType.CAPABILITY_REQUEST_ACCEPTED,
                new CapabilityRequestPayload(handle, CAPABILITY, REQUESTER_NODE, REQUESTER_SUPERVISOR, REQUESTER_WORKER,
                        OWNER_NODE, OWNER_SUPERVISOR, OWNER_WORKER, lineage, contract, CapabilityLifecycleState.ACCEPTED, null, 1).encode());
        apply(projection, projectId, signer, 3, PredictionEventType.CAPABILITY_IMPLEMENTATION_PUBLISHED,
                new ImplementationEventPayload(handle, lineage, 1, "base", COMMIT, List.of(TASK_STORE_FILE), "published", "", "", List.of(), "").encode());
        apply(projection, projectId, signer, 4, PredictionEventType.CAPABILITY_VALIDATION_STARTED,
                new ImplementationEventPayload(handle, lineage, 1, "base", COMMIT, List.of(TASK_STORE_FILE), "", "", "", List.of(),
                        temp.resolve("old-validation-worktree").toString(), "old-requester-session").encode());

        var source = new CapabilityActorScope(REQUESTER_NODE, REQUESTER_SUPERVISOR, REQUESTER_WORKER, "old-requester-session");
        var successor = new CapabilityActorScope(SUCCESSOR_NODE, SUCCESSOR_SUPERVISOR, SUCCESSOR_WORKER, "new-requester-session");
        var target = new WorkIntent(UUID.randomUUID(), projectId, "agt_successor", "codex", UUID.randomUUID(), "task", "acceptance", "base",
                List.of(ResourceSelector.pathExact(TASK_STORE_FILE)), 2, UUID.randomUUID(), UUID.randomUUID(), WorkIntent.Status.ANNOUNCED,
                WorkIntent.Role.PRODUCER, List.of(), List.of());
        var continuation = new LaneContinuation(UUID.randomUUID(), UUID.randomUUID(), target, "agt_predecessor", "agt_successor", 1,
                SNAPSHOT_HASH, source, successor);
        apply(projection, projectId, signer, 5, PredictionEventType.LANE_CONTINUATION_ACCEPTED,
                CollaborationCodec.encodeContinuation(continuation));

        CapabilityRequestRecord transferred = projection.findByHandle(handle).orElseThrow();
        assertEquals(SUCCESSOR_NODE, transferred.requesterNodeId());
        assertEquals(SUCCESSOR_SUPERVISOR, transferred.requesterSupervisorId());
        assertEquals(SUCCESSOR_WORKER, transferred.requesterWorkerId());
        assertEquals(CapabilityLifecycleState.IMPLEMENTATION_AVAILABLE, transferred.state());
        assertEquals(1, transferred.contractRevision());
        assertEquals(COMMIT, projection.findLatestImplementation(handle).orElseThrow().commitSha());
        assertTrue(projection.findValidationContext(handle).isEmpty());
    }

    /**
     * When the owner lane continues, a pending request moves to the successor owner without changing its state, revision
     * or contract.
     */
    @Test
    void ownerContinuationRetargetsPendingResponseWithoutRevisingTheContract(@TempDir Path temp) throws Exception {
        var projectId = UUID.randomUUID();
        var signer = new IdentityBootstrap(temp.resolve("link")).loadOrCreate().identity();
        var handle = new CapabilityRequestHandle("req_11234567890123456789012345678901");
        var lineage = UUID.randomUUID();
        var contract = new CapabilityContract("lookup", LOOKUP_INPUT, LOOKUP_OUTPUT, List.of("stable"),
                "not found", "none", "pure", "v1", "local", "serialized", List.of(LOOKUP_TEST));
        var projection = new CapabilityRequestProjection();
        apply(projection, projectId, signer, 1, PredictionEventType.CAPABILITY_REQUEST_CREATED,
                new CapabilityRequestPayload(handle, CAPABILITY, REQUESTER_NODE, REQUESTER_SUPERVISOR, REQUESTER_WORKER,
                        OWNER_NODE, OWNER_SUPERVISOR, OWNER_WORKER, lineage, contract, CapabilityLifecycleState.AWAITING_OWNER, null, 0).encode());
        var source = new CapabilityActorScope(OWNER_NODE, OWNER_SUPERVISOR, OWNER_WORKER, "old-owner-session");
        var successor = new CapabilityActorScope(SUCCESSOR_NODE, SUCCESSOR_SUPERVISOR, SUCCESSOR_WORKER, "new-owner-session");
        var target = new WorkIntent(UUID.randomUUID(), projectId, OWNER_SUCCESSOR_AGENT, "codex", UUID.randomUUID(), "task", "acceptance", "base",
                List.of(ResourceSelector.pathExact(TASK_STORE_FILE)), 2, UUID.randomUUID(), UUID.randomUUID(), WorkIntent.Status.ANNOUNCED,
                WorkIntent.Role.PRODUCER, List.of(), List.of());
        var continuation = new LaneContinuation(UUID.randomUUID(), UUID.randomUUID(), target, "agt_owner_predecessor", OWNER_SUCCESSOR_AGENT, 1,
                SNAPSHOT_HASH, source, successor);
        apply(projection, projectId, signer, 2, PredictionEventType.LANE_CONTINUATION_ACCEPTED,
                CollaborationCodec.encodeContinuation(continuation));

        CapabilityRequestRecord transferred = projection.findByHandle(handle).orElseThrow();
        assertEquals(SUCCESSOR_NODE, transferred.ownerNodeId());
        assertEquals(SUCCESSOR_SUPERVISOR, transferred.ownerSupervisorId());
        assertEquals(SUCCESSOR_WORKER, transferred.ownerWorkerId());
        assertEquals(CapabilityLifecycleState.AWAITING_OWNER, transferred.state());
        assertEquals(1, transferred.contractRevision());
        assertEquals(contract, transferred.contract());
    }

    /**
     * Designer item 18 case 4: the owner was continued on another computer before the request reached this one. The
     * request named the old, ended owner here while the computer that read it first had moved it; it follows the
     * continuation whichever arrived first.
     */
    @Test
    void aRequestArrivingAfterItsOwnerWasContinuedFollowsTheSuccessorAsInTheOtherOrder(@TempDir Path temp) throws Exception {
        var projectId = UUID.randomUUID();
        var signer = new IdentityBootstrap(temp.resolve("link")).loadOrCreate().identity();
        var handle = new CapabilityRequestHandle("req_91234567890123456789012345678901");
        var contract = new CapabilityContract("lookup", LOOKUP_INPUT, LOOKUP_OUTPUT, List.of("stable"),
                "not found", "none", "pure", "v1", "local", "serialized", List.of(LOOKUP_TEST));
        byte[] created = new CapabilityRequestPayload(handle, CAPABILITY, REQUESTER_NODE, REQUESTER_SUPERVISOR, REQUESTER_WORKER,
                OWNER_NODE, OWNER_SUPERVISOR, OWNER_WORKER, UUID.randomUUID(), contract, CapabilityLifecycleState.AWAITING_OWNER, null, 0).encode();
        var target = new WorkIntent(UUID.randomUUID(), projectId, OWNER_SUCCESSOR_AGENT, "codex", UUID.randomUUID(), "task", "acceptance", "base",
                List.of(ResourceSelector.pathExact(TASK_STORE_FILE)), 2, UUID.randomUUID(), UUID.randomUUID(), WorkIntent.Status.ANNOUNCED,
                WorkIntent.Role.PRODUCER, List.of(), List.of());
        byte[] continued = CollaborationCodec.encodeContinuation(new LaneContinuation(UUID.randomUUID(), UUID.randomUUID(), target,
                "agt_owner_predecessor", OWNER_SUCCESSOR_AGENT, 1, SNAPSHOT_HASH,
                new CapabilityActorScope(OWNER_NODE, OWNER_SUPERVISOR, OWNER_WORKER, "old-owner-session"),
                new CapabilityActorScope(SUCCESSOR_NODE, SUCCESSOR_SUPERVISOR, SUCCESSOR_WORKER, "new-owner-session")));

        var requestFirst = new CapabilityRequestProjection();
        apply(requestFirst, projectId, signer, 1, PredictionEventType.CAPABILITY_REQUEST_CREATED, created);
        apply(requestFirst, projectId, signer, 2, PredictionEventType.LANE_CONTINUATION_ACCEPTED, continued);
        var continuationFirst = new CapabilityRequestProjection();
        apply(continuationFirst, projectId, signer, 1, PredictionEventType.LANE_CONTINUATION_ACCEPTED, continued);
        apply(continuationFirst, projectId, signer, 2, PredictionEventType.CAPABILITY_REQUEST_CREATED, created);

        for (CapabilityRequestProjection projection : List.of(requestFirst, continuationFirst)) {
            CapabilityRequestRecord request = projection.findByHandle(handle).orElseThrow();
            assertEquals(SUCCESSOR_NODE, request.ownerNodeId());
            assertEquals(SUCCESSOR_WORKER, request.ownerWorkerId());
            assertEquals(REQUESTER_NODE, request.requesterNodeId());
        }
    }

    /**
     * A validated request follows the owner and then the requester to their successors and stays validated.
     */
    @Test
    void validatedRequestFollowsEitherLaneToItsSuccessor(@TempDir Path temp) throws Exception {
        var projectId = UUID.randomUUID();
        var signer = new IdentityBootstrap(temp.resolve("link")).loadOrCreate().identity();
        var handle = new CapabilityRequestHandle("req_21234567890123456789012345678901");
        var lineage = UUID.randomUUID();
        var contract = new CapabilityContract("lookup", LOOKUP_INPUT, LOOKUP_OUTPUT, List.of("stable"),
                "not found", "none", "pure", "v1", "local", "serialized", List.of(LOOKUP_TEST));
        var projection = new CapabilityRequestProjection();
        apply(projection, projectId, signer, 1, PredictionEventType.CAPABILITY_REQUEST_CREATED,
                new CapabilityRequestPayload(handle, CAPABILITY, REQUESTER_NODE, REQUESTER_SUPERVISOR, REQUESTER_WORKER,
                        OWNER_NODE, OWNER_SUPERVISOR, OWNER_WORKER, lineage, contract, CapabilityLifecycleState.AWAITING_OWNER, null, 0).encode());
        apply(projection, projectId, signer, 2, PredictionEventType.CAPABILITY_REQUEST_ACCEPTED,
                new CapabilityRequestPayload(handle, CAPABILITY, REQUESTER_NODE, REQUESTER_SUPERVISOR, REQUESTER_WORKER,
                        OWNER_NODE, OWNER_SUPERVISOR, OWNER_WORKER, lineage, contract, CapabilityLifecycleState.ACCEPTED, null, 1).encode());
        byte[] implementation = new ImplementationEventPayload(handle, lineage, 1, "base", COMMIT, List.of(TASK_STORE_FILE), "published", "", "", List.of(), "").encode();
        apply(projection, projectId, signer, 3, PredictionEventType.CAPABILITY_IMPLEMENTATION_PUBLISHED, implementation);
        apply(projection, projectId, signer, 4, PredictionEventType.CAPABILITY_VALIDATION_STARTED,
                new ImplementationEventPayload(handle, lineage, 1, "base", COMMIT, List.of(TASK_STORE_FILE), "", "", "", List.of(),
                        temp.resolve("validation-worktree").toString(), "requester-session").encode());
        apply(projection, projectId, signer, 5, PredictionEventType.CAPABILITY_IMPLEMENTATION_VALIDATED, implementation);
        assertEquals(CapabilityLifecycleState.VALIDATED, projection.findByHandle(handle).orElseThrow().state());

        // The owner's process is lost after validation, before its lane published the snapshot
        // integration is waiting for. Its successor must be the owner, or nobody can finish.
        var ownerTarget = new WorkIntent(UUID.randomUUID(), projectId, OWNER_SUCCESSOR_AGENT, "codex", UUID.randomUUID(), "task", "acceptance", "base",
                List.of(ResourceSelector.pathExact(TASK_STORE_FILE)), 2, UUID.randomUUID(), lineage, WorkIntent.Status.ANNOUNCED,
                WorkIntent.Role.PRODUCER, List.of(), List.of());
        apply(projection, projectId, signer, 6, PredictionEventType.LANE_CONTINUATION_ACCEPTED,
                CollaborationCodec.encodeContinuation(new LaneContinuation(UUID.randomUUID(), UUID.randomUUID(), ownerTarget, "agt_owner", OWNER_SUCCESSOR_AGENT, 1, SNAPSHOT_HASH,
                        new CapabilityActorScope(OWNER_NODE, OWNER_SUPERVISOR, OWNER_WORKER, "old-owner-session"),
                        new CapabilityActorScope(OWNER_NODE, "new-owner-supervisor", "new-owner-worker", "new-owner-session"))));
        CapabilityRequestRecord afterOwner = projection.findByHandle(handle).orElseThrow();
        assertTrue(afterOwner.matchesOwner(OWNER_NODE, "new-owner-supervisor", "new-owner-worker"));
        assertTrue(!afterOwner.matchesOwner(OWNER_NODE, OWNER_SUPERVISOR, OWNER_WORKER), "the predecessor no longer acts as owner");
        assertEquals(CapabilityLifecycleState.VALIDATED, afterOwner.state(), "a verdict already given is not reopened");

        // The requester's process is lost too. Its successor must still hold the validated
        // dependency, or it would be told to request a capability it already has.
        var requesterTarget = new WorkIntent(UUID.randomUUID(), projectId, "agt_requester_successor", "claude", UUID.randomUUID(), "task", "acceptance", "base",
                List.of(ResourceSelector.pathExact("task_cli.py")), 2, UUID.randomUUID(), UUID.randomUUID(), WorkIntent.Status.ANNOUNCED,
                WorkIntent.Role.PRODUCER, List.of(), List.of(CAPABILITY));
        apply(projection, projectId, signer, 7, PredictionEventType.LANE_CONTINUATION_ACCEPTED,
                CollaborationCodec.encodeContinuation(new LaneContinuation(UUID.randomUUID(), UUID.randomUUID(), requesterTarget, "agt_requester", "agt_requester_successor", 1, SNAPSHOT_HASH,
                        new CapabilityActorScope(REQUESTER_NODE, REQUESTER_SUPERVISOR, REQUESTER_WORKER, "old-requester-session"),
                        new CapabilityActorScope(REQUESTER_NODE, "new-requester-supervisor", "new-requester-worker", "new-requester-session"))));
        CapabilityRequestRecord afterRequester = projection.findByHandle(handle).orElseThrow();
        assertTrue(afterRequester.matchesRequester(REQUESTER_NODE, "new-requester-supervisor", "new-requester-worker"));
        assertTrue(afterRequester.matchesOwner(OWNER_NODE, "new-owner-supervisor", "new-owner-worker"));
        assertEquals(CapabilityLifecycleState.VALIDATED, afterRequester.state());
    }

    /**
     * A request the owner superseded by finishing follows the continued requester, keeps its outcome and last proposed
     * contract, and ignores a later continuation of the finished owner side.
     */
    @Test
    void requestTheOwnerSupersededByFinishingFollowsTheRequesterSoItsSuccessorIsTold(@TempDir Path temp) throws Exception {
        var projectId = UUID.randomUUID();
        var signer = new IdentityBootstrap(temp.resolve("link")).loadOrCreate().identity();
        var handle = new CapabilityRequestHandle("req_31234567890123456789012345678901");
        var lineage = UUID.randomUUID();
        var draft = new CapabilityContract("lookup", LOOKUP_INPUT, LOOKUP_OUTPUT, List.of("stable"),
                "not found", "none", "pure", "v1", "local", "serialized", List.of(LOOKUP_TEST));
        var proposed = new CapabilityContract("lookup", LOOKUP_INPUT, LOOKUP_OUTPUT, List.of("stable", "rejects null ids"),
                "not found", "none", "pure", "v1", "local", "serialized", List.of(LOOKUP_TEST));
        var projection = new CapabilityRequestProjection();
        apply(projection, projectId, signer, 1, PredictionEventType.CAPABILITY_REQUEST_CREATED,
                new CapabilityRequestPayload(handle, CAPABILITY, REQUESTER_NODE, REQUESTER_SUPERVISOR, REQUESTER_WORKER,
                        OWNER_NODE, OWNER_SUPERVISOR, OWNER_WORKER, lineage, draft, CapabilityLifecycleState.AWAITING_OWNER, null, 0).encode());
        apply(projection, projectId, signer, 2, PredictionEventType.CAPABILITY_REQUEST_CONTRACT_REVISED,
                new CapabilityRequestPayload(handle, CAPABILITY, REQUESTER_NODE, REQUESTER_SUPERVISOR, REQUESTER_WORKER,
                        OWNER_NODE, OWNER_SUPERVISOR, OWNER_WORKER, lineage, proposed, CapabilityLifecycleState.REVISION_REQUESTED, "Null ids must be rejected", 1).encode());
        apply(projection, projectId, signer, 3, PredictionEventType.CAPABILITY_REQUEST_SUPERSEDED,
                new CapabilityRequestPayload(handle, CAPABILITY, REQUESTER_NODE, REQUESTER_SUPERVISOR, REQUESTER_WORKER,
                        OWNER_NODE, OWNER_SUPERVISOR, OWNER_WORKER, lineage, proposed, CapabilityLifecycleState.SUPERSEDED,
                        CapabilityRequestRecord.OWNER_FINISHED_WITHOUT_ANSWER, 2).encode());
        assertTrue(projection.findByHandle(handle).orElseThrow().ownerFinishedWithoutAnswer());

        // The requester was away while the owner waited and finished. Whoever continues the
        // requester's lane must find the request, or it would never learn the owner went ahead.
        var requesterTarget = new WorkIntent(UUID.randomUUID(), projectId, "agt_requester_successor", "codex", UUID.randomUUID(), "task", "acceptance", "base",
                List.of(ResourceSelector.pathExact("task_cli.py")), 2, UUID.randomUUID(), UUID.randomUUID(), WorkIntent.Status.ANNOUNCED,
                WorkIntent.Role.PRODUCER, List.of(), List.of(CAPABILITY));
        apply(projection, projectId, signer, 4, PredictionEventType.LANE_CONTINUATION_ACCEPTED,
                CollaborationCodec.encodeContinuation(new LaneContinuation(UUID.randomUUID(), UUID.randomUUID(), requesterTarget, "agt_requester", "agt_requester_successor", 1, SNAPSHOT_HASH,
                        new CapabilityActorScope(REQUESTER_NODE, REQUESTER_SUPERVISOR, REQUESTER_WORKER, "old-requester-session"),
                        new CapabilityActorScope(REQUESTER_NODE, "new-requester-supervisor", "new-requester-worker", "new-requester-session"))));
        CapabilityRequestRecord afterRequester = projection.findByHandle(handle).orElseThrow();
        assertTrue(afterRequester.matchesRequester(REQUESTER_NODE, "new-requester-supervisor", "new-requester-worker"));
        assertTrue(afterRequester.ownerFinishedWithoutAnswer(), "the outcome itself is not changed by the continuation");
        assertEquals(proposed, afterRequester.contract(), "the successor is shown what the owner last proposed");

        // The owner's side ended with its lane. A later continuation under the owner's old
        // identity must not pick the request up again.
        var ownerTarget = new WorkIntent(UUID.randomUUID(), projectId, OWNER_SUCCESSOR_AGENT, "claude", UUID.randomUUID(), "task", "acceptance", "base",
                List.of(ResourceSelector.pathExact(TASK_STORE_FILE)), 2, UUID.randomUUID(), lineage, WorkIntent.Status.ANNOUNCED,
                WorkIntent.Role.PRODUCER, List.of(), List.of());
        apply(projection, projectId, signer, 5, PredictionEventType.LANE_CONTINUATION_ACCEPTED,
                CollaborationCodec.encodeContinuation(new LaneContinuation(UUID.randomUUID(), UUID.randomUUID(), ownerTarget, "agt_owner", OWNER_SUCCESSOR_AGENT, 1, SNAPSHOT_HASH,
                        new CapabilityActorScope(OWNER_NODE, OWNER_SUPERVISOR, OWNER_WORKER, "old-owner-session"),
                        new CapabilityActorScope(OWNER_NODE, "new-owner-supervisor", "new-owner-worker", "new-owner-session"))));
        assertTrue(projection.findByHandle(handle).orElseThrow().matchesOwner(OWNER_NODE, OWNER_SUPERVISOR, OWNER_WORKER), "a finished owner side is left as it ended");
    }

    /**
     * A request superseded while validating ends superseded and leaves no validation context.
     */
    @Test
    void aBindingSupersededWhileValidatingLeavesNoValidationContextBehind(@TempDir Path temp) throws Exception {
        var projectId = UUID.randomUUID();
        var signer = new IdentityBootstrap(temp.resolve("link")).loadOrCreate().identity();
        var handle = new CapabilityRequestHandle("req_41234567890123456789012345678901");
        var lineage = UUID.randomUUID();
        var contract = new CapabilityContract("lookup", LOOKUP_INPUT, LOOKUP_OUTPUT, List.of("stable"),
                "not found", "none", "pure", "v1", "local", "serialized", List.of(LOOKUP_TEST));
        var projection = new CapabilityRequestProjection();
        apply(projection, projectId, signer, 1, PredictionEventType.CAPABILITY_REQUEST_CREATED,
                new CapabilityRequestPayload(handle, CAPABILITY, REQUESTER_NODE, REQUESTER_SUPERVISOR, REQUESTER_WORKER,
                        OWNER_NODE, OWNER_SUPERVISOR, OWNER_WORKER, lineage, contract, CapabilityLifecycleState.AWAITING_OWNER, null, 0).encode());
        apply(projection, projectId, signer, 2, PredictionEventType.CAPABILITY_REQUEST_ACCEPTED,
                new CapabilityRequestPayload(handle, CAPABILITY, REQUESTER_NODE, REQUESTER_SUPERVISOR, REQUESTER_WORKER,
                        OWNER_NODE, OWNER_SUPERVISOR, OWNER_WORKER, lineage, contract, CapabilityLifecycleState.ACCEPTED, null, 1).encode());
        apply(projection, projectId, signer, 3, PredictionEventType.CAPABILITY_IMPLEMENTATION_PUBLISHED,
                new ImplementationEventPayload(handle, lineage, 1, "base", COMMIT, List.of(TASK_STORE_FILE), "published", "", "", List.of(), "").encode());
        apply(projection, projectId, signer, 4, PredictionEventType.CAPABILITY_VALIDATION_STARTED,
                new ImplementationEventPayload(handle, lineage, 1, "base", COMMIT, List.of(TASK_STORE_FILE), "", "", "", List.of(),
                        temp.resolve("validation-worktree").toString(), "requester-session").encode());
        assertEquals(1, projection.allValidationContexts().size());

        apply(projection, projectId, signer, 5, PredictionEventType.CAPABILITY_REQUEST_SUPERSEDED,
                new CapabilityRequestPayload(handle, CAPABILITY, REQUESTER_NODE, REQUESTER_SUPERVISOR, REQUESTER_WORKER,
                        OWNER_NODE, OWNER_SUPERVISOR, OWNER_WORKER, lineage, contract, CapabilityLifecycleState.SUPERSEDED,
                        CapabilityRequestRecord.OWNER_LANE_ENDED_WITHOUT_WORK, 1).encode());

        assertEquals(CapabilityLifecycleState.SUPERSEDED, projection.findByHandle(handle).orElseThrow().state());
        assertTrue(projection.allValidationContexts().isEmpty());
        assertTrue(projection.findValidationContext(handle).isEmpty());
    }

    // endregion

    // region Helpers

    /**
     * Applies a signed event of a type to the projection.
     */
    private static void apply(CapabilityRequestProjection projection, UUID project, org.synesis.link.identity.NodeIdentity signer,
            long sequence, PredictionEventType type, byte[] payload) throws Exception {
        var event = PredictionEvent.create(project, UUID.randomUUID(), sequence, type, signer.nodeId(), payload, new byte[32], signer,
                System.currentTimeMillis());
        projection.apply(event);
    }

    // endregion
}
