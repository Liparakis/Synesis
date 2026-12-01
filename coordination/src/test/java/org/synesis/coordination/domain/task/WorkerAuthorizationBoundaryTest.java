package org.synesis.coordination.domain.task;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.synesis.coordination.domain.capability.CapabilityContract;
import org.synesis.coordination.domain.capability.CapabilityLifecycleState;
import org.synesis.coordination.domain.capability.CapabilityRequestHandle;
import org.synesis.coordination.domain.capability.CapabilityRequestRecord;
import org.synesis.coordination.domain.identity.NodeId;
import org.synesis.coordination.domain.identity.SupervisorId;
import org.synesis.coordination.domain.identity.WorkerId;

/**
 * Unit tests verifying worker-level authorization boundary matching in CapabilityRequestRecord.
 */
class WorkerAuthorizationBoundaryTest {

    // region Constants

    /**
     * The node ID the requester and the owner of the worker-aware record share.
     */
    private static final String SHARED_NODE = "node-1";

    /**
     * The requester's supervisor ID.
     */
    private static final String REQUESTER_SUPERVISOR = "sup-1";

    /**
     * The requester's worker ID.
     */
    private static final String REQUESTER_WORKER = "worker-1";

    /**
     * The owner's supervisor ID.
     */
    private static final String OWNER_SUPERVISOR = "sup-2";

    /**
     * The owner's worker ID.
     */
    private static final String OWNER_WORKER = "worker-2";

    /**
     * A node ID that matches no record.
     */
    private static final String OTHER_NODE = "node-99";

    // endregion

    // region Tests

    /**
     * A requester matches only on the same node, supervisor and worker, by text or by typed IDs.
     */
    @Test
    void matchesRequesterWorkerBoundaries() {
        CapabilityRequestRecord rec = workerAwareRecord();

        // Same node, same supervisor, same worker -> match
        assertTrue(rec.matchesRequester(SHARED_NODE, REQUESTER_SUPERVISOR, REQUESTER_WORKER));
        assertTrue(rec.matchesRequester(new NodeId(SHARED_NODE), new SupervisorId(REQUESTER_SUPERVISOR), new WorkerId(REQUESTER_WORKER)));

        // Same node, different worker -> deny
        assertFalse(rec.matchesRequester(SHARED_NODE, REQUESTER_SUPERVISOR, "worker-99"));

        // Same node, different supervisor -> deny
        assertFalse(rec.matchesRequester(SHARED_NODE, "sup-99", REQUESTER_WORKER));

        // Different node -> deny
        assertFalse(rec.matchesRequester(OTHER_NODE, REQUESTER_SUPERVISOR, REQUESTER_WORKER));
    }

    /**
     * An owner matches only on the same node, supervisor and worker, by text or by typed IDs.
     */
    @Test
    void matchesOwnerWorkerBoundaries() {
        CapabilityRequestRecord rec = workerAwareRecord();

        // Same node, same supervisor, same worker -> match
        assertTrue(rec.matchesOwner(SHARED_NODE, OWNER_SUPERVISOR, OWNER_WORKER));
        assertTrue(rec.matchesOwner(new NodeId(SHARED_NODE), new SupervisorId(OWNER_SUPERVISOR), new WorkerId(OWNER_WORKER)));

        // Same node, different worker -> deny
        assertFalse(rec.matchesOwner(SHARED_NODE, OWNER_SUPERVISOR, REQUESTER_WORKER));

        // Same node, different supervisor -> deny
        assertFalse(rec.matchesOwner(SHARED_NODE, REQUESTER_SUPERVISOR, OWNER_WORKER));

        // Different node -> deny
        assertFalse(rec.matchesOwner(OTHER_NODE, OWNER_SUPERVISOR, OWNER_WORKER));
    }

    /**
     * A record without supervisor and worker fields matches by node ID alone for both requester and owner.
     */
    @Test
    void v1FallbackMatching() {
        var handle = CapabilityRequestHandle.parse("req_TEST1234567890ABCDEF");
        var contract = new CapabilityContract("in", "out", List.of(), List.of());

        // Record without worker/supervisor fields (empty strings)
        var rec = new CapabilityRequestRecord(handle,
                "catalog.query",
                SHARED_NODE,
                "",
                "",
                "node-2",
                "",
                "",
                UUID.randomUUID(),
                contract,
                CapabilityLifecycleState.AWAITING_OWNER,
                null,
                1000L,
                1000L);

        // Matches by node ID when record has empty worker/supervisor
        assertTrue(rec.matchesRequester(SHARED_NODE, REQUESTER_SUPERVISOR, REQUESTER_WORKER));
        assertFalse(rec.matchesRequester(OTHER_NODE, REQUESTER_SUPERVISOR, REQUESTER_WORKER));

        assertTrue(rec.matchesOwner("node-2", OWNER_SUPERVISOR, OWNER_WORKER));
        assertFalse(rec.matchesOwner(OTHER_NODE, OWNER_SUPERVISOR, OWNER_WORKER));
    }

    // endregion

    // region Helpers

    /**
     * Creates the worker-scoped request shared by requester and owner boundary cases.
     *
     * @return request with distinct requester and owner worker identities
     */
    private static CapabilityRequestRecord workerAwareRecord() {
        var handle = CapabilityRequestHandle.parse("req_TEST1234567890ABCDEF");
        var contract = new CapabilityContract("in", "out", List.of(), List.of());
        return new CapabilityRequestRecord(handle,
                "catalog.query",
                SHARED_NODE,
                REQUESTER_SUPERVISOR,
                REQUESTER_WORKER,
                SHARED_NODE,
                OWNER_SUPERVISOR,
                OWNER_WORKER,
                UUID.randomUUID(),
                contract,
                CapabilityLifecycleState.AWAITING_OWNER,
                null,
                1000L,
                1000L);
    }

    // endregion
}
