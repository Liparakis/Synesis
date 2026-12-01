package org.synesis.workspace.application.agent.workflow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.workspace.agent.AgentResponse;
import org.synesis.workspace.application.collaboration.WorkTrash;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.lifecycle.lease.SessionSuccessions;
import org.synesis.workspace.test.TakenOverFixture;

/**
 * An agent whose lane another computer took over, and an agent whose work went to the trash, are told in every
 * next-action answer (ADR-0098 step 7, designer items 12 and 14).
 */
final class TrashNextActionTest {

    // region Fields

    /**
     * The temporary directory that holds the fixture project.
     */
    @TempDir
    Path temp;

    /**
     * The fixture in which another computer takes over the owner's lane.
     */
    private TakenOverFixture fixture;

    // endregion

    // region Setup

    /**
     * Creates the takeover fixture.
     */
    @BeforeEach
    void setUp() throws Exception {
        fixture = new TakenOverFixture(temp);
    }

    // endregion

    // region Tests

    /**
     * The detached former owner is told its lane was taken over and that its work is in the trash.
     */
    @Test
    void theDetachedFormerOwnerIsToldItsLaneWasTakenOverAndItsWorkIsInTheTrash() throws Exception {
        fixture.dirtyOwnersWorktree();
        WorkIntent successor = fixture.otherComputerTakesTheLaneOver();
        WorkTrash.sweep(fixture.location, fixture.store(), fixture.identity);

        Map<String, Object> answer = answer(TakenOverFixture.OWNER);

        Object taken = answer.get("laneTakenOver");
        assertInstanceOf(Map.class, taken, answer.toString());
        Map<?, ?> notice = (Map<?, ?>) taken;
        assertEquals(fixture.lane.intentId().toString(), notice.get("laneId"));
        assertEquals(successor.participant(), notice.get("takenOverBy"));
        assertEquals(successor.intentId().toString(), notice.get("successorIntentId"));
        Object trashed = answer.get("trashedWork");
        assertInstanceOf(List.class, trashed, answer.toString());
        Map<?, ?> work = (Map<?, ?>) ((List<?>) trashed).getFirst();
        assertEquals("TAKEN_OVER", work.get("reason"));
        assertEquals(fixture.lane.intentId().toString(), work.get("laneId"));
    }

    /**
     * The takeover notice stays once the taker's lane is gone, but emptied trashed work is no longer listed.
     */
    @Test
    void theNoticeStaysAfterTheTakersLaneIsGoneButTheTrashedWorkOfAnEmptiedItemIsNotListed() throws Exception {
        fixture.dirtyOwnersWorktree();
        fixture.otherComputerTakesTheLaneOver();
        WorkTrash.sweep(fixture.location, fixture.store(), fixture.identity);
        WorkTrash.empty(fixture.location, fixture.identity, fixture.lane.intentId(), fixture.lane.version());

        Map<String, Object> answer = answer(TakenOverFixture.OWNER);

        assertTrue(answer.containsKey("laneTakenOver"), answer.toString());
        assertFalse(answer.containsKey("trashedWork"), answer.toString());
    }

    /**
     * A session that owned nothing is told neither about the takeover nor about trashed work.
     */
    @Test
    void aSessionThatOwnedNothingIsToldNothing() throws Exception {
        fixture.dirtyOwnersWorktree();
        fixture.otherComputerTakesTheLaneOver();
        WorkTrash.sweep(fixture.location, fixture.store(), fixture.identity);

        Map<String, Object> answer = answer(TakenOverFixture.RESTORER);

        assertFalse(answer.containsKey("laneTakenOver"), answer.toString());
        assertFalse(answer.containsKey("trashedWork"), answer.toString());
    }

    /**
     * A session that replaced the owner's session is told about the takeover and the trashed work too.
     */
    @Test
    void aSessionThatReplacedTheOwnersIsToldToo() throws Exception {
        fixture.dirtyOwnersWorktree();
        fixture.otherComputerTakesTheLaneOver();
        WorkTrash.sweep(fixture.location, fixture.store(), fixture.identity);
        var bindings = new ProviderSessionBindingService();
        SessionSuccessions.record(fixture.root, bindings.find(fixture.location, TakenOverFixture.PROVIDER, TakenOverFixture.OWNER).orElseThrow().sessionId(),
                bindings.find(fixture.location, TakenOverFixture.PROVIDER, TakenOverFixture.RESTORER).orElseThrow().sessionId());

        Map<String, Object> answer = answer(TakenOverFixture.RESTORER);

        assertEquals(fixture.lane.intentId().toString(), ((Map<?, ?>) answer.get("laneTakenOver")).get("laneId"), answer.toString());
        assertInstanceOf(List.class, answer.get("trashedWork"), answer.toString());
    }

    /**
     * Before any takeover the answer carries neither a takeover notice nor trashed work.
     */
    @Test
    void nothingIsAddedBeforeAnyTakeover() throws Exception {
        Map<String, Object> answer = answer(TakenOverFixture.OWNER);

        assertFalse(answer.containsKey("laneTakenOver"), answer.toString());
        assertFalse(answer.containsKey("trashedWork"), answer.toString());
    }

    // endregion

    // region Helpers

    /**
     * Returns the next-action answer of the connection as a map.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> answer(String connection) {
        AgentResponse response = new AgentNextActionService().getNextAction(new NextActionRequest(fixture.root, TakenOverFixture.PROVIDER, connection));
        assertInstanceOf(Map.class, response.result(), response.toJson());
        return (Map<String, Object>) response.result();
    }

    // endregion
}
