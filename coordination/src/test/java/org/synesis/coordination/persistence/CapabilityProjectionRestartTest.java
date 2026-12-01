package org.synesis.coordination.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.domain.capability.CapabilityContract;
import org.synesis.coordination.domain.capability.CapabilityLifecycleState;
import org.synesis.coordination.domain.capability.CapabilityRequestHandle;
import org.synesis.coordination.domain.capability.CapabilityRequestPayload;
import org.synesis.coordination.domain.capability.CapabilityRequestProjection;
import org.synesis.coordination.domain.capability.CapabilityRequestRecord;
import org.synesis.coordination.domain.identity.CapabilityId;
import org.synesis.coordination.domain.identity.NodeId;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.link.identity.NodeIdentity;

/**
 * Verifies capability projections survive event-store restart and replay.
 */
class CapabilityProjectionRestartTest {

    // region Constants

    /**
     * The capability the request is for.
     */
    private static final String CAPABILITY = "catalog.product-query";

    /**
     * The reason the owner gives for the revised contract.
     */
    private static final String REVISION_REASON = "Existing catalog API requires revised behavior";

    /**
     * Lineage ID carried by every payload.
     */
    private static final UUID LINEAGE = UUID.randomUUID();

    // endregion

    // region Tests

    /**
     * A request created and then revised by its owner is rebuilt with the same record, indexes and contract after a new
     * store opens on the same folder.
     */
    @Test
    void replaysCapabilityEventsAndReconstructsProjection(@TempDir Path tempDir) throws Exception {
        var projectId = UUID.randomUUID();
        var requesterIdentity = NodeIdentity.generate();
        var ownerIdentity = NodeIdentity.generate();

        var store1 = new PredictionEventStore(tempDir, projectId);

        var handle = CapabilityRequestHandle.parse("req_TEST1234567890ABCDEF");
        var contract = new CapabilityContract("UUID id",
                "Optional<P>",
                List.of("behavior"),
                List.of("test"));

        // 1. Create request
        CapabilityRequestPayload createdPayload = capabilityRequestPayload(handle,
                requesterIdentity,
                ownerIdentity,
                contract,
                CapabilityLifecycleState.AWAITING_OWNER,
                null,
                0);
        assertEquals(new CapabilityId(CAPABILITY), createdPayload.capabilityIdentity());
        assertEquals(new NodeId(requesterIdentity.nodeId()), createdPayload.requesterNodeIdentity());
        store1.append(UUID.randomUUID(),
                PredictionEventType.CAPABILITY_REQUEST_CREATED,
                requesterIdentity.nodeId(),
                createdPayload.encode(),
                requesterIdentity);

        // 2. Owner revises contract
        var revisedContract = new CapabilityContract("UUID id",
                "Optional<P>",
                List.of("revised behavior"),
                List.of("test"));
        CapabilityRequestPayload revisedPayload = capabilityRequestPayload(handle,
                requesterIdentity,
                ownerIdentity,
                revisedContract,
                CapabilityLifecycleState.REVISION_REQUESTED,
                REVISION_REASON,
                store1.capabilityRequestProjection().findByHandle(handle).orElseThrow().contractRevision());
        store1.append(UUID.randomUUID(),
                PredictionEventType.CAPABILITY_REQUEST_CONTRACT_REVISED,
                ownerIdentity.nodeId(),
                revisedPayload.encode(),
                ownerIdentity);

        // Verify pre-restart state
        CapabilityRequestRecord recordBefore = store1.capabilityRequestProjection().findByHandle(handle).orElseThrow();
        assertEquals(CapabilityLifecycleState.REVISION_REQUESTED, recordBefore.state());
        assertEquals(REVISION_REASON, recordBefore.reason());

        // 3. Simulate process restart by opening a new PredictionEventStore on the same directory
        var store2 = new PredictionEventStore(tempDir, projectId);
        CapabilityRequestProjection projectionAfter = store2.capabilityRequestProjection();

        CapabilityRequestRecord recordAfter = projectionAfter.findByHandle(handle).orElseThrow();
        assertNotNull(recordAfter);
        assertEquals("req_TEST1234567890ABCDEF", recordAfter.handle().value());
        assertEquals(CAPABILITY, recordAfter.capability());
        assertEquals(requesterIdentity.nodeId(), recordAfter.requesterNodeId());
        assertEquals(ownerIdentity.nodeId(), recordAfter.ownerNodeId());
        assertEquals(new CapabilityId(CAPABILITY), recordAfter.capabilityIdentity());
        assertEquals(new NodeId(requesterIdentity.nodeId()), recordAfter.requesterNodeIdentity());
        assertTrue(projectionAfter.recordsByHandle().containsKey(handle));
        assertEquals(List.of(recordAfter), projectionAfter.findAllForRequester(new NodeId(requesterIdentity.nodeId())));
        assertEquals(CapabilityLifecycleState.REVISION_REQUESTED, recordAfter.state());
        assertEquals(REVISION_REASON, recordAfter.reason());
        assertTrue(recordAfter.contract().isEquivalent(revisedContract));
    }

    // endregion

    // region Helpers

    /**
     * Builds a request event payload for one stage of the restart scenario.
     *
     * @param handle    request identity
     * @param requester authenticated requester
     * @param owner     assigned owner
     * @param contract  capability contract for this stage
     * @param state     lifecycle state represented by the payload
     * @param reason    optional revision reason
     * @param revision  contract revision the event is based on
     * @return encoded-event payload for the request stage
     */
    private static CapabilityRequestPayload capabilityRequestPayload(CapabilityRequestHandle handle,
            NodeIdentity requester,
            NodeIdentity owner,
            CapabilityContract contract,
            CapabilityLifecycleState state,
            String reason,
            long revision) {
        return new CapabilityRequestPayload(handle,
                CAPABILITY,
                requester.nodeId(),
                owner.nodeId(),
                LINEAGE,
                contract,
                state,
                reason,
                revision);
    }

    // endregion
}
