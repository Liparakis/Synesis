package org.synesis.coordination.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.application.TrashService;
import org.synesis.coordination.application.WorkGroupService;
import org.synesis.coordination.application.WorkIntentService;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.ReviewPolicy;
import org.synesis.coordination.domain.collaboration.WorkGroup;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.domain.identity.ProjectId;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.domain.trash.TrashEntries.TrashEmptied;
import org.synesis.coordination.domain.trash.TrashEntries.TrashRestored;
import org.synesis.coordination.domain.trash.TrashEntries.WorkTrashed;
import org.synesis.coordination.domain.trash.TrashProjection;
import org.synesis.link.identity.NodeIdentity;

/**
 * The trash as the log says it (ADR-0098 step 7, designer items 12 to 16): trashed once, restored as often as people
 * ask, emptied for good, and the arrival of entries in any order.
 */
final class TrashLogTest {

    // region Constants

    /**
     * Work group ID of the lane and of its restorations.
     */
    private static final UUID GROUP = UUID.fromString("70000000-0000-4000-8000-000000000001");

    /**
     * A 40-character commit hash recorded with the trashed work.
     */
    private static final String COMMIT = "a".repeat(40);

    /**
     * The reason given when the work was taken over.
     */
    private static final String WorkTrashed_REASON = org.synesis.coordination.domain.trash.TrashEntries.TAKEN_OVER;

    /**
     * Project ID of the bare projection.
     */
    private static final UUID PROJECT = UUID.fromString("70000000-0000-4000-8000-000000000009");

    // endregion

    // region Fields

    /**
     * Project folder of the log.
     */
    @TempDir
    Path root;

    /**
     * Identity of this computer.
     */
    private NodeIdentity self;

    /**
     * Store holding the log.
     */
    private PredictionEventStore store;

    /**
     * The announced lane that gets trashed.
     */
    private WorkIntent lane;

    /**
     * Trash service of this computer.
     */
    private TrashService trash;

    /**
     * Node that signs the events of the bare projection.
     */
    private NodeIdentity writer;

    /**
     * The bare projections that receive events as arrivals.
     */
    private Projections view;

    /**
     * Last sequence number handed to an event.
     */
    private long sequence;

    // endregion

    // region Setup

    /**
     * Creates the writer and the bare projections.
     */
    @org.junit.jupiter.api.BeforeEach
    void bare() throws Exception {
        writer = NodeIdentity.generate();
        view = new Projections(new ProjectId(PROJECT));
    }

    // endregion

    // region Tests

    /**
     * Trashing work succeeds once and a second call changes nothing.
     */
    @Test
    void workIsTrashedOnceAndASecondCallChangesNothing() throws Exception {
        prepare();

        assertTrue(trash.trash(work()));
        assertFalse(trash.trash(work()), "already in the trash");

        List<TrashProjection.Item> items = reread().trashProjection().items();
        assertEquals(1, items.size());
        assertEquals(self.nodeId(), items.getFirst().writerNodeId());
        assertEquals(COMMIT, items.getFirst().trashed().commit());
        assertFalse(items.getFirst().emptied());
    }

    /**
     * Restoring twice makes two groups that keep the original policy and acceptance, each found as restored from its
     * item.
     */
    @Test
    void restoringTwiceMakesTwoGroupsThatKeepTheOriginalPolicyAndAreTheSameAfterARepeatedGroupId() throws Exception {
        prepare();
        trash.trash(work());

        UUID first = trash.restore(lane.intentId(), lane.version());
        UUID second = trash.restore(lane.intentId(), lane.version());

        assertNotEquals(first, second);
        TrashProjection.Item item = reread().trashProjection().item(lane.intentId(), lane.version()).orElseThrow();
        assertEquals(List.of(first, second), item.restoredInto());
        WorkGroup restored = reread().workGroupProjection().group(first).orElseThrow();
        assertEquals(WorkGroup.Status.ACTIVE, restored.status());
        assertEquals(ReviewPolicy.mandatoryIndependent(), restored.reviewPolicy());
        assertEquals("all green", restored.acceptance());
        assertTrue(restored.goal().contains("ship it"));
        assertEquals(item, reread().trashProjection().restoredInto(second).orElseThrow());
    }

    /**
     * Emptied work cannot be restored or emptied again and its record stays.
     */
    @Test
    void emptiedWorkCannotBeRestoredOrEmptiedAgainAndTheRecordStays() throws Exception {
        prepare();
        trash.trash(work());
        trash.empty(lane.intentId(), lane.version());

        assertEquals("TRASH_EMPTIED", assertThrows(IOException.class, () -> trash.restore(lane.intentId(), lane.version())).getMessage());
        assertEquals("TRASH_ALREADY_EMPTIED", assertThrows(IOException.class, () -> trash.empty(lane.intentId(), lane.version())).getMessage());
        assertTrue(reread().trashProjection().item(lane.intentId(), lane.version()).orElseThrow().emptied());
        assertEquals(1, reread().trashProjection().items().size());
    }

    /**
     * Restoring or emptying work that was never trashed is refused as not found.
     */
    @Test
    void restoringOrEmptyingWorkThatWasNeverTrashedIsRefused() throws Exception {
        prepare();

        assertEquals("TRASH_ITEM_NOT_FOUND", assertThrows(IOException.class, () -> trash.restore(lane.intentId(), 1)).getMessage());
        assertEquals("TRASH_ITEM_NOT_FOUND", assertThrows(IOException.class, () -> trash.empty(lane.intentId(), 1)).getMessage());
    }

    /**
     * A computer that does not own the lane cannot trash it.
     */
    @Test
    void aLaneThatIsNotThisComputersCannotBeTrashedByIt() throws Exception {
        prepare();
        var other = new TrashService(store, NodeIdentity.generate());

        assertEquals("TRASH_LANE_NOT_THIS_COMPUTERS", assertThrows(IOException.class, () -> other.trash(work())).getMessage());
        assertTrue(reread().trashProjection().items().isEmpty());
    }

    /**
     * Trashing a lane that is not on the log is refused as not found.
     */
    @Test
    void aLaneThatWasNeverOnTheLogCannotBeTrashed() throws Exception {
        prepare();
        var ghost = new WorkTrashed(UUID.randomUUID(), 1, UUID.randomUUID(), GROUP, COMMIT, "TAKEN_OVER");

        assertEquals("TRASH_LANE_NOT_FOUND", assertThrows(IOException.class, () -> trash.trash(ghost)).getMessage());
    }

    /**
     * A restore arriving before its trashing waits and is not applied.
     */
    @Test
    void aRestoreThatArrivesBeforeTheTrashingWaitsAndIsNotApplied() throws Exception {
        var laneId = UUID.randomUUID();

        Projections.Arrival early = arrive(PredictionEventType.TRASH_RESTORED, new TrashRestored(laneId, 1, UUID.randomUUID()).encode());

        assertFalse(early.applied(), "waits for the entry it names: " + early);
        assertTrue(view.trash().items().isEmpty());
    }

    /**
     * An empty arriving twice empties the item once and keeps one item.
     */
    @Test
    void anEmptyThatArrivesTwiceChangesNothingTheSecondTime() throws Exception {
        var laneId = UUID.randomUUID();
        var task = UUID.randomUUID();
        // The trashing is applied straight to the trash projection: its lane belongs to another log not modelled here.
        view.trash().apply(PredictionEvent.create(PROJECT, UUID.randomUUID(), 1, PredictionEventType.WORK_TRASHED, writer.nodeId(),
                new WorkTrashed(laneId, 2, task, GROUP, COMMIT, "DISPUTE_GIVEN_UP").encode(), new byte[32], writer, 1));
        sequence = 1;

        assertTrue(arrive(PredictionEventType.TRASH_EMPTIED, new TrashEmptied(laneId, 2).encode()).applied());
        arrive(PredictionEventType.TRASH_EMPTIED, new TrashEmptied(laneId, 2).encode());

        assertTrue(view.trash().item(laneId, 2).orElseThrow().emptied());
        assertEquals(1, view.trash().items().size());
    }

    /**
     * A restore of emptied work is refused when its writer appends it.
     */
    @Test
    void aRestoreOfEmptiedWorkIsRefusedOnTheRestorersOwnAppendButKeptWhenItArrives() throws Exception {
        var laneId = UUID.randomUUID();
        view.trash().apply(PredictionEvent.create(PROJECT, UUID.randomUUID(), 1, PredictionEventType.WORK_TRASHED, writer.nodeId(),
                new WorkTrashed(laneId, 1, UUID.randomUUID(), GROUP, COMMIT, "LATE_FOR_MET_GOAL").encode(), new byte[32], writer, 1));
        view.trash().apply(PredictionEvent.create(PROJECT, UUID.randomUUID(), 2, PredictionEventType.TRASH_EMPTIED, writer.nodeId(),
                new TrashEmptied(laneId, 1).encode(), new byte[32], writer, 2));
        sequence = 2;

        sequence++;
        var restore = PredictionEvent.create(PROJECT, UUID.randomUUID(), sequence, PredictionEventType.TRASH_RESTORED,
                writer.nodeId(), new TrashRestored(laneId, 1, UUID.randomUUID()).encode(), new byte[32], writer, sequence);

        assertEquals("TRASH_EMPTIED", assertThrows(IOException.class, () -> view.check(restore, sequence)).getMessage());
    }

    /**
     * Trash payloads round trip, trailing bytes and negative versions are refused, and the bytes of another payload are
     * refused.
     */
    @Test
    void trashPayloadsRoundTripAndRejectTrailingBytes() throws Exception {
        var laneId = UUID.randomUUID();
        var trashed = new WorkTrashed(laneId, 3, UUID.randomUUID(), GROUP, COMMIT, "SOME_FUTURE_REASON");

        assertEquals(trashed, WorkTrashed.decode(trashed.encode()));
        assertEquals(new TrashEmptied(laneId, 3), TrashEmptied.decode(new TrashEmptied(laneId, 3).encode()));
        byte[] padded = java.util.Arrays.copyOf(new TrashEmptied(laneId, 3).encode(), new TrashEmptied(laneId, 3).encode().length + 1);
        assertThrows(IOException.class, () -> TrashEmptied.decode(padded));
        assertThrows(IllegalArgumentException.class, () -> new TrashEmptied(laneId, -1));
        assertThrows(IOException.class, () -> WorkTrashed.decode(new TrashEmptied(laneId, 3).encode()));
    }

    /** Coordinator change 5 (commit must be a 40 or 64 hex commit id); fails until that production edit lands. */
    @Test
    void aTrashedCommitMustBeAHexCommitId() {
        var laneId = UUID.randomUUID();
        assertThrows(RuntimeException.class, () -> new WorkTrashed(laneId, 1, UUID.randomUUID(), GROUP, "not-hex", "r"));
        assertThrows(RuntimeException.class, () -> new WorkTrashed(laneId, 1, UUID.randomUUID(), GROUP, "abc123", "r"));
        assertEquals("b".repeat(64), new WorkTrashed(laneId, 1, UUID.randomUUID(), GROUP, "b".repeat(64), "r").commit());
    }

    // endregion

    // region Helpers

    /**
     * Creates the group, announces the lane and opens the trash service.
     */
    private void prepare() throws Exception {
        var project = UUID.randomUUID();
        self = NodeIdentity.generate();
        store = new PredictionEventStore(root, project);
        new WorkGroupService(store, self).create(new WorkGroup(GROUP, project, "ship it", "all green", 1,
                WorkGroup.Status.ACTIVE, ReviewPolicy.mandatoryIndependent()));
        var intentId = UUID.randomUUID();
        lane = new WorkIntent(intentId, project, "agt-owner", "codex", UUID.randomUUID(), "goal", "acceptance", "base",
                List.of(ResourceSelector.pathSubtree("src")), 1, GROUP, WorkIntent.defaultAuthorityLineage(intentId),
                WorkIntent.Status.ANNOUNCED);
        assertTrue(new WorkIntentService(store, self).announce(lane).acquired());
        trash = new TrashService(store, self);
    }

    /**
     * Opens a fresh store on the same folder.
     */
    private PredictionEventStore reread() throws Exception {
        return new PredictionEventStore(root, store.projectId());
    }

    /**
     * Builds the trashed-work record of the lane.
     */
    private WorkTrashed work() {
        return new WorkTrashed(lane.intentId(), lane.version(), lane.taskId(), GROUP, COMMIT, WorkTrashed_REASON);
    }

    /**
     * Builds the next signed event and lets it arrive in the bare projections.
     */
    private Projections.Arrival arrive(PredictionEventType type, byte[] payload) throws Exception {
        sequence++;
        return view.arrive(PredictionEvent.create(PROJECT, UUID.randomUUID(), sequence, type, writer.nodeId(), payload,
                new byte[32], writer, sequence), sequence);
    }

    // endregion
}
