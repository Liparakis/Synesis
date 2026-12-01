package org.synesis.coordination.domain.operator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.synesis.coordination.domain.prediction.ApplyMode;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.exception.MissingReferenceException;
import org.synesis.link.identity.NodeIdentity;

/**
 * Operator request entries written on two computers meet in either order and end in one state.
 */
final class OperatorRequestArrivalOrderTest {

    // region Constants

    /**
     * ID of the operator request raised and answered in the test.
     */
    private static final String REQUEST_ID = "req_1";

    /**
     * An answer that closes the request as cleaned up.
     */
    private static final String CLEANED_UP = "cleaned up";

    /**
     * An answer that closes the request as committed.
     */
    private static final String COMMITTED_IT = "committed it";

    /**
     * Project ID shared by every event.
     */
    private static final UUID PROJECT = UUID.fromString("30000000-0000-4000-8000-000000000001");

    /**
     * The condition every request is raised for.
     */
    private static final String CONDITION = OperatorRequest.CONTROL_CHECKOUT_FOREIGN_CHANGES;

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
     * Two different answers from two nodes leave the request open with no reason in either arrival order.
     */
    @Test
    void twoDifferentAnswersLeaveTheRequestOpenInEitherOrder() throws Exception {
        PredictionEvent raise = raised(nodeA, REQUEST_ID);
        PredictionEvent byA = closed(nodeA, REQUEST_ID, CLEANED_UP);
        PredictionEvent byB = closed(nodeB, REQUEST_ID, COMMITTED_IT);

        OperatorRequestProjection firstOrder = with(raise, byA, byB);
        OperatorRequestProjection secondOrder = with(raise, byB, byA);

        for (OperatorRequestProjection projection : List.of(firstOrder, secondOrder)) {
            assertEquals(1, projection.open().size());
            assertEquals(OperatorRequest.State.OPEN, projection.all().getFirst().state());
            assertEquals("", projection.all().getFirst().closedBecause());
        }
        assertEquals(firstOrder.all(), secondOrder.all());
    }

    /**
     * The same answer from two nodes closes the request with that reason in either arrival order.
     */
    @Test
    void theSameAnswerFromTwoComputersClosesTheRequestInEitherOrder() throws Exception {
        PredictionEvent raise = raised(nodeA, REQUEST_ID);
        PredictionEvent byA = closed(nodeA, REQUEST_ID, CLEANED_UP);
        PredictionEvent byB = closed(nodeB, REQUEST_ID, CLEANED_UP);

        OperatorRequestProjection firstOrder = with(raise, byA, byB);
        OperatorRequestProjection secondOrder = with(raise, byB, byA);

        for (OperatorRequestProjection projection : List.of(firstOrder, secondOrder)) {
            assertTrue(projection.open().isEmpty());
            assertEquals(OperatorRequest.State.CLOSED, projection.all().getFirst().state());
            assertEquals(CLEANED_UP, projection.all().getFirst().closedBecause());
        }
        assertEquals(firstOrder.all(), secondOrder.all());
    }

    /**
     * A node's newer answer replaces its own earlier one, which can complete agreement with another node.
     */
    @Test
    void aNodesNewAnswerReplacesItsOwn() throws Exception {
        PredictionEvent raise = raised(nodeA, REQUEST_ID);
        PredictionEvent firstByA = closed(nodeA, REQUEST_ID, CLEANED_UP);
        PredictionEvent byB = closed(nodeB, REQUEST_ID, COMMITTED_IT);
        PredictionEvent secondByA = closed(nodeA, REQUEST_ID, COMMITTED_IT);

        OperatorRequestProjection projection = with(raise, firstByA, byB);
        assertEquals(1, projection.open().size());
        arrive(projection, secondByA);

        assertTrue(projection.open().isEmpty());
        assertEquals(COMMITTED_IT, projection.all().getFirst().closedBecause());
    }

    /**
     * An answer arriving before its request is held back, then closes the request once it arrives.
     */
    @Test
    void anAnswerBeforeTheRaisingIsHeldBackUntilTheRequestArrives() throws Exception {
        PredictionEvent raise = raised(nodeA, REQUEST_ID);
        PredictionEvent byB = closed(nodeB, REQUEST_ID, CLEANED_UP);
        var projection = new OperatorRequestProjection();

        assertThrows(MissingReferenceException.class, () -> projection.validate(byB, ApplyMode.ARRIVAL));
        assertTrue(projection.all().isEmpty());

        arrive(projection, raise);
        arrive(projection, byB);
        assertEquals(with(raise, byB).all(), projection.all());
        assertEquals(OperatorRequest.State.CLOSED, projection.all().getFirst().state());
    }

    /**
     * Plain validation of an answer to an unknown request refuses it as not open.
     */
    @Test
    void checkingAnAnswerToAnUnknownRequestStillRefuses() throws Exception {
        var projection = new OperatorRequestProjection();
        PredictionEvent byB = closed(nodeB, REQUEST_ID, CLEANED_UP);

        CoordinationException refused = assertThrows(CoordinationException.class, () -> projection.validate(byB));
        assertEquals("OPERATOR_REQUEST_NOT_OPEN", refused.getMessage());
    }

    /**
     * Two raises of one condition both stand on arrival and replay but the second is refused as already open on plain
     * validation.
     */
    @Test
    void twoSynesisRaisesOfOneConditionBothStandOnArrivalButNotOnCheck() throws Exception {
        PredictionEvent first = raised(nodeA, "req_a");
        PredictionEvent second = raised(nodeB, "req_b");

        OperatorRequestProjection firstOrder = with(first, second);
        OperatorRequestProjection secondOrder = with(second, first);
        assertEquals(2, firstOrder.open().size());
        assertEquals(2, secondOrder.open().size());

        var replayed = new OperatorRequestProjection();
        replayed.apply(first);
        replayed.apply(second);
        assertEquals(2, replayed.open().size());

        OperatorRequestProjection own = with(first);
        CoordinationException refused = assertThrows(CoordinationException.class, () -> own.validate(second));
        assertEquals("OPERATOR_REQUEST_ALREADY_OPEN", refused.getMessage());
        assertEquals(1, own.open().size());
    }

    // endregion

    // region Helpers

    /**
     * Creates the test with its two node identities.
     */
    OperatorRequestArrivalOrderTest() throws Exception {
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
     * Builds an operator-request-raised event.
     */
    private PredictionEvent raised(NodeIdentity signer, String id) throws Exception {
        return event(signer, PredictionEventType.OPERATOR_REQUEST_RAISED,
                OperatorRequest.raised(id, CONDITION, "stray file", "evidence").encodeRaised());
    }

    /**
     * Builds an operator-request-closed event with the given answer.
     */
    private PredictionEvent closed(NodeIdentity signer, String id, String because) throws Exception {
        return event(signer, PredictionEventType.OPERATOR_REQUEST_CLOSED,
                OperatorRequest.encodeClosed(id, because));
    }

    /**
     * Validates an event as an arrival and applies it.
     */
    private static void arrive(OperatorRequestProjection projection, PredictionEvent event) throws IOException {
        projection.validate(event, ApplyMode.ARRIVAL);
        projection.apply(event);
    }

    /**
     * Builds a projection by letting the given events arrive in order.
     */
    private static OperatorRequestProjection with(PredictionEvent... events) throws IOException {
        var projection = new OperatorRequestProjection();
        for (PredictionEvent event : events) {
            arrive(projection, event);
        }
        return projection;
    }

    // endregion
}
