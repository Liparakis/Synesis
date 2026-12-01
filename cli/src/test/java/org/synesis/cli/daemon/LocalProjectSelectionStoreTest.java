package org.synesis.cli.daemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/**
 * Verifies bounded, one-shot local project selection.
 */
final class LocalProjectSelectionStoreTest {

    // region Constants

    /**
     * The invitation text carried by a selection.
     */
    private static final String INVITATION = "X";

    /**
     * The first eligible project.
     */
    private static final UUID PROJECT_ONE = UUID.fromString("00000000-0000-0000-0000-000000000001");

    /**
     * The second eligible project.
     */
    private static final UUID PROJECT_TWO = UUID.fromString("00000000-0000-0000-0000-000000000002");

    // endregion

    // region Helpers

    /**
     * Waits at the latch until both threads are ready, then claims the selection for the first project.
     */
    private static LocalProjectSelectionStore.Claim claim(LocalProjectSelectionStore store, LocalProjectSelectionStore.Creation creation, CountDownLatch ready) throws Exception {
        ready.countDown();
        ready.await();
        return store.claim(creation.selectionId(), PROJECT_ONE, List.of(PROJECT_ONE));
    }

    /**
     * Tries to create one selection more than the store allows and names the outcome as SELECTION_CAPACITY, or
     * NO_FAILURE if it was accepted.
     */
    private static String assertCapacity(LocalProjectSelectionStore store) {
        try {
            store.create("Y", List.of(PROJECT_TWO));
            return "NO_FAILURE";
        } catch (LocalProjectSelectionStore.CapacityExceededException expected) {
            return "SELECTION_CAPACITY";
        }
    }

    // endregion

    // region Tests

    /**
     * Proves that a selection is accepted once with its invitation and a second claim is refused as consumed.
     */
    @Test
    void validSelectionIsConsumedOnce() {
        var clock = new MutableClock();
        var store = new LocalProjectSelectionStore(clock, 4, Duration.ofMinutes(1));
        var creation = store.create(INVITATION, List.of(PROJECT_ONE, PROJECT_TWO));

        var accepted = store.claim(creation.selectionId(), PROJECT_ONE, List.of(PROJECT_ONE, PROJECT_TWO));
        assertTrue(accepted.accepted());
        assertEquals(INVITATION, accepted.invitation());

        var duplicate = store.claim(creation.selectionId(), PROJECT_ONE, List.of(PROJECT_ONE, PROJECT_TWO));
        assertFalse(duplicate.accepted());
        assertEquals("SELECTION_CONSUMED", duplicate.error());
    }

    /**
     * Proves that claims for a project outside the selection, a project no longer available and an unknown selection
     * are refused with their own causes.
     */
    @Test
    void selectionRejectsUnknownProjectAndProjectThatBecameIneligible() {
        var store = new LocalProjectSelectionStore();
        var creation = store.create(INVITATION, List.of(PROJECT_ONE));
        assertEquals("PROJECT_NOT_ELIGIBLE", store.claim(creation.selectionId(), PROJECT_TWO, List.of(PROJECT_ONE)).error());
        assertEquals("PROJECT_UNAVAILABLE", store.claim(creation.selectionId(), PROJECT_ONE, List.of()).error());
        assertEquals("SELECTION_UNKNOWN", store.claim(UUID.randomUUID(), PROJECT_ONE, List.of(PROJECT_ONE)).error());
    }

    /**
     * Proves that a full store refuses a new selection and that a selection claimed after its lifetime is refused as
     * expired.
     */
    @Test
    void expiredAndCapacityBoundContextsFailClosed() {
        var clock = new MutableClock();
        var store = new LocalProjectSelectionStore(clock, 1, Duration.ofSeconds(1));
        var creation = store.create(INVITATION, List.of(PROJECT_ONE));
        assertEquals("SELECTION_CAPACITY", assertCapacity(store));
        clock.advance(Duration.ofSeconds(2));
        assertEquals("SELECTION_EXPIRED", store.claim(creation.selectionId(), PROJECT_ONE, List.of(PROJECT_ONE)).error());
    }

    /**
     * Proves that two simultaneous claims of one selection yield exactly one acceptance.
     */
    @Test
    void concurrentClaimsAllowExactlyOneWinner() throws Exception {
        var store = new LocalProjectSelectionStore();
        var creation = store.create(INVITATION, List.of(PROJECT_ONE));
        var ready = new CountDownLatch(2);
        var executor = Executors.newFixedThreadPool(2);
        try {
            Future<LocalProjectSelectionStore.Claim> first = executor.submit(() -> claim(store, creation, ready));
            Future<LocalProjectSelectionStore.Claim> second = executor.submit(() -> claim(store, creation, ready));
            assertTrue(first.get().accepted() ^ second.get().accepted());
        } finally {
            executor.shutdownNow();
        }
    }

    // endregion

    // region Types

    /**
     * A UTC clock whose time moves only when a test advances it.
     */
    private static final class MutableClock extends Clock {

        /**
         * The clock's current time.
         */
        private Instant instant = Instant.parse("2026-09-11T12:00:00Z");

        /**
         * Returns UTC, the only zone this clock reports.
         */
        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        /**
         * Returns this clock, because its zone is fixed.
         */
        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        /**
         * Returns the current time of the clock.
         */
        @Override
        public Instant instant() {
            return instant;
        }

        /**
         * Moves the clock forward by an amount.
         */
        private void advance(Duration amount) {
            instant = instant.plus(amount);
        }
    }

    // endregion
}
