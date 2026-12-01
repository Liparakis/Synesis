package org.synesis.coordination.domain.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.synesis.coordination.domain.capability.CapabilityContract;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.prediction.ApplyMode;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.exception.MissingReferenceException;
import org.synesis.link.identity.NodeIdentity;

/**
 * Contract entries written on two computers: an entry that names a contract or revision not seen yet waits for it.
 */
final class ContractArrivalOrderTest {

    // region Constants

    /**
     * The request handle bound to the contract.
     */
    private static final String REQUEST_HANDLE = "req_handle";

    /**
     * Purpose text of the first contract revision.
     */
    private static final String FIRST_PURPOSE = "first";

    /**
     * Project ID shared by every event.
     */
    private static final UUID PROJECT = UUID.fromString("80000000-0000-4000-8000-000000000001");

    /**
     * ID of the contract under test.
     */
    private static final UUID CONTRACT = UUID.fromString("80000000-0000-4000-8000-000000000002");

    /**
     * Lineage ID of the contract.
     */
    private static final UUID LINEAGE = UUID.fromString("80000000-0000-4000-8000-000000000003");

    // endregion

    // region Fields

    /**
     * First of the two writing nodes.
     */
    private final NodeIdentity nodeA = NodeIdentity.generate();

    /**
     * Second of the two writing nodes.
     */
    private final NodeIdentity nodeB = NodeIdentity.generate();

    /**
     * Last sequence number handed to an event.
     */
    private long sequence;

    // endregion

    // region Tests

    /**
     * A binding that arrives before its contract is held back, then applies once the contract arrives.
     */
    @Test
    void aBindingBeforeTheContractIsPublishedIsHeldBackUntilItArrives() throws Exception {
        PredictionEvent publish = published(nodeA, 1, FIRST_PURPOSE);
        PredictionEvent bind = bound(nodeB, 1);
        var projection = new ContractProjection();

        assertThrows(MissingReferenceException.class, () -> projection.validate(bind, ApplyMode.ARRIVAL));
        assertTrue(projection.binding(REQUEST_HANDLE).isEmpty());
        assertTrue(projection.contracts().isEmpty());

        arrive(projection, publish);
        arrive(projection, bind);
        assertEquals(1, projection.binding(REQUEST_HANDLE).orElseThrow().revision());
    }

    /**
     * A binding to a revision that has not arrived is held back and leaves no binding.
     */
    @Test
    void aBindingToARevisionNotSeenYetIsHeldBack() throws Exception {
        ContractProjection projection = with(published(nodeA, 1, FIRST_PURPOSE));
        PredictionEvent bind = bound(nodeB, 2);

        assertThrows(MissingReferenceException.class, () -> projection.validate(bind, ApplyMode.ARRIVAL));
        assertTrue(projection.binding(REQUEST_HANDLE).isEmpty());
    }

    /**
     * A second revision arriving first is held back as stale until the first arrives, and both orders reach the same
     * contracts.
     */
    @Test
    void aSecondRevisionBeforeTheFirstIsHeldBackUntilTheFirstArrives() throws Exception {
        PredictionEvent first = published(nodeA, 1, FIRST_PURPOSE);
        PredictionEvent second = published(nodeB, 2, "second");
        var projection = new ContractProjection();

        MissingReferenceException held = assertThrows(MissingReferenceException.class,
                () -> projection.validate(second, ApplyMode.ARRIVAL));
        assertEquals("CONTRACT_REVISION_STALE", held.getMessage());
        assertTrue(projection.contracts().isEmpty());

        arrive(projection, first);
        arrive(projection, second);
        assertEquals(2, projection.contract(CONTRACT).orElseThrow().revision());
        assertEquals(with(first, second).contracts(), projection.contracts());
    }

    /**
     * Two writers of one revision (a lane and its successor, on computers apart). The first applied used to stay, so two
     * computers could keep different contracts; the lower node's stands in either order (designer item 18 case 3).
     */
    @Test
    void twoWritersOfOneRevisionKeepTheLowerNodesInEitherOrderAndDoNotThrow() throws Exception {
        NodeIdentity lower = nodeA.nodeId().compareTo(nodeB.nodeId()) < 0 ? nodeA : nodeB;
        NodeIdentity higher = lower == nodeA ? nodeB : nodeA;
        PredictionEvent first = published(nodeA, 1, FIRST_PURPOSE);
        PredictionEvent byLower = published(lower, 2, "second by the lower node");
        PredictionEvent byHigher = published(higher, 2, "second by the higher node");

        for (ContractProjection projection : List.of(with(first, byLower, byHigher), with(first, byHigher, byLower))) {
            assertEquals(2, projection.contract(CONTRACT).orElseThrow().revision());
            assertEquals("second by the lower node", projection.contract(CONTRACT).orElseThrow().terms().purpose());
        }
    }

    /**
     * Plain validation of a skipped revision still refuses it as stale and leaves the contract at its revision.
     */
    @Test
    void checkingARevisionOutOfOrderStillRefuses() throws Exception {
        ContractProjection projection = with(published(nodeA, 1, FIRST_PURPOSE));
        PredictionEvent skipped = published(nodeA, 3, "third");

        CoordinationException refused = assertThrows(CoordinationException.class,
                () -> projection.validate(skipped));
        assertEquals("CONTRACT_REVISION_STALE", refused.getMessage());
        assertEquals(1, projection.contract(CONTRACT).orElseThrow().revision());
    }

    // endregion

    // region Helpers

    /**
     * Creates the test with its two node identities.
     */
    ContractArrivalOrderTest() throws Exception {
    }

    /**
     * Builds the next signed event in sequence.
     */
    private PredictionEvent event(NodeIdentity signer, PredictionEventType type, byte[] payload) throws Exception {
        sequence++;
        return PredictionEvent.create(PROJECT, UUID.randomUUID(), sequence, type, signer.nodeId(), payload,
                new byte[32], signer, sequence);
    }

    /**
     * Builds a contract record for a revision and purpose.
     */
    private static ContractRecord record(long revision, String purpose) {
        var terms = new CapabilityContract(purpose, "inputs", "output", List.of("behavior"),
                "errors", "effects", "invariants", "compatibility", "performance", "concurrency", List.of("test"));
        return new ContractRecord(CONTRACT, LINEAGE, revision, List.of(ResourceSelector.pathExact("src/api.py")),
                terms, ContractRecord.State.ACTIVE);
    }

    /**
     * Builds a contract-published event.
     */
    private PredictionEvent published(NodeIdentity signer, long revision, String purpose) throws Exception {
        return event(signer, PredictionEventType.CONTRACT_PUBLISHED,
                ContractCodec.encodePublished(record(revision, purpose)));
    }

    /**
     * Builds a contract-dependency-bound event.
     */
    private PredictionEvent bound(NodeIdentity signer, long revision) throws Exception {
        return event(signer, PredictionEventType.CONTRACT_DEPENDENCY_BOUND,
                ContractCodec.encodeBound(new ContractBinding(REQUEST_HANDLE, CONTRACT, revision)));
    }

    /**
     * Validates an event as an arrival and applies it.
     */
    private static void arrive(ContractProjection projection, PredictionEvent event) throws IOException {
        projection.validate(event, ApplyMode.ARRIVAL);
        projection.apply(event);
    }

    /**
     * Builds a projection by letting the given events arrive in order.
     */
    private static ContractProjection with(PredictionEvent... events) throws IOException {
        var projection = new ContractProjection();
        for (PredictionEvent event : events) {
            arrive(projection, event);
        }
        return projection;
    }

    // endregion
}
