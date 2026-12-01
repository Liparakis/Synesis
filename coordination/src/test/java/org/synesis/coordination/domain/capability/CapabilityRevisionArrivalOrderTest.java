package org.synesis.coordination.domain.capability;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.link.identity.NodeIdentity;

/**
 * Designer item 18 case 3: a lane and its successor, on computers apart, each published revision 2 of one contract and
 * told the bound request so. The request kept whichever revision arrived last; it keeps the lower node's now, and a
 * higher revision over either. Entries of format 4 still decode, with no published revision.
 */
final class CapabilityRevisionArrivalOrderTest {

    // region Constants

    /**
     * Purpose text of the original contract.
     */
    private static final String FIRST_PURPOSE = "first";

    /**
     * Purpose text of the revision published by the node with the lower ID.
     */
    private static final String LOWER_NODE_PURPOSE = "by the lower node";

    /**
     * Purpose text of the higher revision number.
     */
    private static final String THIRD_REVISION_PURPOSE = "revision 3";

    /**
     * Project ID shared by every event.
     */
    private static final UUID PROJECT = UUID.fromString("70000000-0000-4000-8000-000000000001");

    /**
     * Request handle the events refer to.
     */
    private static final CapabilityRequestHandle HANDLE = new CapabilityRequestHandle("req_71234567890123456789012345678901");

    /**
     * Lineage ID of the request's lane.
     */
    private static final UUID LINEAGE = UUID.fromString("70000000-0000-4000-8000-000000000002");

    // endregion

    // region Fields

    /**
     * First of the two nodes publishing competing revisions.
     */
    private final NodeIdentity nodeA = NodeIdentity.generate();

    /**
     * Second of the two nodes publishing competing revisions.
     */
    private final NodeIdentity nodeB = NodeIdentity.generate();

    /**
     * Last sequence number handed to an event.
     */
    private long sequence;

    // endregion

    // region Tests

    /**
     * Two revisions with the same published number resolve to the lower node's in either arrival order, and a higher
     * revision wins over both.
     */
    @Test
    void ofTwoRevisionsOfOnePublishedNumberTheLowerNodesStandsInEitherOrder() throws Exception {
        NodeIdentity lower = nodeA.nodeId().compareTo(nodeB.nodeId()) < 0 ? nodeA : nodeB;
        NodeIdentity higher = lower == nodeA ? nodeB : nodeA;
        PredictionEvent created = event(nodeA, PredictionEventType.CAPABILITY_REQUEST_CREATED,
                payload(FIRST_PURPOSE, CapabilityLifecycleState.AWAITING_OWNER, 0).encode());
        PredictionEvent byLower = event(lower, PredictionEventType.CAPABILITY_REQUEST_CONTRACT_REVISED,
                payload(LOWER_NODE_PURPOSE, CapabilityLifecycleState.REVISION_REQUESTED, 2).encode());
        PredictionEvent byHigher = event(higher, PredictionEventType.CAPABILITY_REQUEST_CONTRACT_REVISED,
                payload("by the higher node", CapabilityLifecycleState.REVISION_REQUESTED, 2).encode());
        PredictionEvent third = event(higher, PredictionEventType.CAPABILITY_REQUEST_CONTRACT_REVISED,
                payload(THIRD_REVISION_PURPOSE, CapabilityLifecycleState.REVISION_REQUESTED, 3).encode());

        assertEquals(LOWER_NODE_PURPOSE, purposeAfter(created, byLower, byHigher));
        assertEquals(LOWER_NODE_PURPOSE, purposeAfter(created, byHigher, byLower));
        assertEquals(THIRD_REVISION_PURPOSE, purposeAfter(created, byLower, third, byHigher));
        assertEquals(THIRD_REVISION_PURPOSE, purposeAfter(created, third, byHigher, byLower));
    }

    /**
     * A payload rewritten as format 4 decodes with published revision 0.
     */
    @Test
    void anEntryOfFormatFourDecodesWithNoPublishedRevision() throws Exception {
        byte[] five = payload(FIRST_PURPOSE, CapabilityLifecycleState.AWAITING_OWNER, 0).encode();
        byte[] four = Arrays.copyOf(five, five.length - Long.BYTES);
        four[7] = 4; // the format number, a big-endian int after the four magic bytes

        var decoded = CapabilityRequestPayload.decode(four);

        assertEquals(0, decoded.publishedContractRevision());
        assertEquals(FIRST_PURPOSE, decoded.contract().purpose());
    }

    // endregion

    // region Helpers

    /**
     * Creates the test with its two node identities.
     */
    CapabilityRevisionArrivalOrderTest() throws Exception {
    }

    /**
     * Builds a contract with the given purpose and fixed remaining fields.
     */
    private static CapabilityContract contract(String purpose) {
        return new CapabilityContract(purpose, "id: UUID", "value: string", List.of("stable"), "not found", "none", "pure", "v1", "local",
                "serialized", List.of("lookup returns value"));
    }

    /**
     * Builds a request payload in a given state and published revision.
     */
    private static CapabilityRequestPayload payload(String purpose, CapabilityLifecycleState state, long published) {
        return new CapabilityRequestPayload(HANDLE, "catalog.lookup", "requester-node", "", "", "owner-node", "", "", LINEAGE, contract(purpose),
                state, null, 0, published);
    }

    /**
     * Builds the next signed event in sequence.
     */
    private PredictionEvent event(NodeIdentity signer, PredictionEventType type, byte[] payload) throws Exception {
        sequence++;
        return PredictionEvent.create(PROJECT, UUID.randomUUID(), sequence, type, signer.nodeId(), payload, new byte[32], signer, sequence);
    }

    /**
     * Applies events in the given order and returns the purpose of the resulting contract.
     */
    private static String purposeAfter(PredictionEvent... events) throws Exception {
        var projection = new CapabilityRequestProjection();
        for (PredictionEvent event : events) {
            projection.apply(event);
        }
        return projection.findByHandle(HANDLE).orElseThrow().contract().purpose();
    }

    // endregion
}
