package org.synesis.coordination.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.domain.capability.CapabilityContract;
import org.synesis.coordination.domain.capability.CapabilityLifecycleState;
import org.synesis.coordination.domain.capability.CapabilityRequestHandle;
import org.synesis.coordination.domain.capability.CapabilityRequestPayload;
import org.synesis.coordination.domain.identity.EventSequence;
import org.synesis.coordination.domain.identity.NodeId;
import org.synesis.coordination.domain.identity.PredictionId;
import org.synesis.coordination.domain.identity.ProjectId;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.link.identity.NodeIdentity;

/**
 * Verifies that opening a store and appending to a stale instance judge the durable log identically.
 */
class EventLogScanTest {

    // region Constants

    /**
     * The folder of event files under the project folder.
     */
    private static final String EVENTS_DIRECTORY = "events";

    /**
     * The format of an event file name from its sequence.
     */
    private static final String ENTRY_FILE_FORMAT = "%020d.sce";

    /**
     * The message of a store that finds the durable log invalid.
     */
    private static final String INVALID_LOG = "invalid coordination event log";

    // endregion

    // region Tests

    /**
     * Another writer takes the sequence first. Since ADR-0098 step 4 every writer of this build holds the order lock
     * across the placement, so the only such writer is one of a build before the lock. Neither event may be lost:
     * before, the later durable move replaced the earlier writer's file, and an announced lane vanished from the log
     * although its agent had been told it was accepted.
     */
    @Test
    void appendThatLosesItsSequenceToAnotherWriterKeepsBothEvents(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        var requester = NodeIdentity.generate();
        var owner = NodeIdentity.generate();
        Path older = temp.resolve("older-build");
        appendRequest(new PredictionEventStore(older, project), requester, owner, "req_TEST1234567890ABCDR2");
        Path olderEntry = older.resolve(EVENTS_DIRECTORY).resolve(String.format(ENTRY_FILE_FORMAT, 1L));
        Path current = temp.resolve("current");
        var first = new PredictionEventStore(current, project);
        boolean[] raced = {false};
        PredictionEventStore.setTestFaultInjector(reached -> {
            if (reached == PredictionEventStore.AppendBoundary.BEFORE_DURABLE_MOVE && !raced[0]) {
                raced[0] = true;
                Files.copy(olderEntry, current.resolve(EVENTS_DIRECTORY).resolve(olderEntry.getFileName()));
            }
        });
        try {
            appendRequest(first, requester, owner, "req_TEST1234567890ABCDR1");
        } finally {
            PredictionEventStore.clearTestFaultInjector();
        }

        var replayed = new PredictionEventStore(current, project);
        assertEquals(2L, replayed.headSequence());
        assertEquals(2, replayed.capabilityRequestProjection().records().size());
        assertEquals(List.of("self 1", "self 2"), Files.readAllLines(current.resolve("applied.order")));
    }

    /**
     * Opening a store keeps a fresh temporary file another writer may still use and removes an old abandoned one.
     */
    @Test
    void openingAStoreLeavesATemporaryFileAnotherWriterIsStillUsingAndRemovesAnAbandonedOne(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        new PredictionEventStore(temp, project);
        Path inFlight = Files.createFile(temp.resolve(EVENTS_DIRECTORY).resolve("00000000000000000001.sce.tmp-" + UUID.randomUUID()));
        Path abandoned = Files.createFile(temp.resolve(EVENTS_DIRECTORY).resolve("00000000000000000001.sce.tmp-" + UUID.randomUUID()));
        Files.setLastModifiedTime(abandoned, FileTime.from(Instant.now().minus(Duration.ofMinutes(10))));

        var reader = new PredictionEventStore(temp, project);

        assertEquals(0L, reader.headSequence());
        assertTrue(Files.exists(inFlight), "a reader must not delete the file another process is appending through");
        assertFalse(Files.exists(abandoned));
    }

    /**
     * The recorded event count matches what a store replays and is zero for a missing folder or an empty store.
     */
    @Test
    void recordedEventsCountsTheEventsAStoreWouldReplayAndIsZeroWhereNothingIsRecorded(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        var requester = NodeIdentity.generate();
        var owner = NodeIdentity.generate();
        assertEquals(0L, PredictionEventStore.recordedEvents(temp.resolve("never-created")));
        var store = new PredictionEventStore(temp, project);
        assertEquals(0L, PredictionEventStore.recordedEvents(temp), "a store with nothing recorded");

        appendRequest(store, requester, owner, "req_TEST1234567890ABCDR1");
        appendRequest(store, requester, owner, "req_TEST1234567890ABCDR2");
        appendRequest(store, requester, owner, "req_TEST1234567890ABCDR3");

        assertEquals(3L, PredictionEventStore.recordedEvents(temp));
        assertEquals(store.events().size(), PredictionEventStore.recordedEvents(temp));
    }

    /**
     * A stale store appends after the head that another instance already reached.
     */
    @Test
    void staleStoreAppendsAfterTheHeadAnotherInstanceReached(@TempDir Path root) throws Exception {
        var projectId = UUID.randomUUID();
        var requester = NodeIdentity.generate();
        var owner = NodeIdentity.generate();
        var stale = new PredictionEventStore(root, projectId);
        var other = new PredictionEventStore(root, projectId);

        appendRequest(other, requester, owner, "req_TEST1234567890ABCDE1");
        appendRequest(other, requester, owner, "req_TEST1234567890ABCDE2");
        appendRequest(stale, requester, owner, "req_TEST1234567890ABCDE3");

        var reopened = new PredictionEventStore(root, projectId);
        assertEquals(3L, reopened.headSequence());
        assertEquals(3L, reopened.events().getLast().sequence());
    }

    /** A store opened on a log it already verified reads only what was appended since, and still sees all of it. */
    @Test
    void storeOpenedAfterAnotherProcessAppendedSeesTheNewEventsOnTopOfTheRememberedLog(@TempDir Path root) throws Exception {
        var projectId = UUID.randomUUID();
        var actor = NodeIdentity.generate();
        var first = new PredictionEventStore(root, projectId);
        appendRequest(first, actor, actor, "req_TEST1234567890ABC001");
        appendRequest(first, actor, actor, "req_TEST1234567890ABC002");
        new PredictionEventStore(root, projectId);
        appendRequest(new PredictionEventStore(root, projectId), actor, actor, "req_TEST1234567890ABC003");

        var reopened = new PredictionEventStore(root, projectId);

        assertEquals(3L, reopened.headSequence());
        assertEquals(3, reopened.capabilityRequestProjection().records().size());
    }

    /**
     * Two writers on separate stores keep one gap-free chain with every reported append present.
     */
    @Test
    void writersOnSeparateStoresKeepOneDenseChain(@TempDir Path root) throws Exception {
        var projectId = UUID.randomUUID();
        var actor = NodeIdentity.generate();
        var a = new PredictionEventStore(root, projectId);
        var b = new PredictionEventStore(root, projectId);
        var appendedByB = new int[1];
        var other = new Thread(() -> appendedByB[0] = appendMany(b, actor, "B"));
        other.start();
        int appendedByA = appendMany(a, actor, "A");
        other.join();

        var reopened = new PredictionEventStore(root, projectId);

        // Writers without the project append lock may give up after losing every retry; no event they
        // reported as appended may be lost, and the reopened, fully verified chain must hold them all.
        assertEquals(appendedByA + appendedByB[0], reopened.headSequence());
        assertEquals(appendedByA + appendedByB[0], reopened.capabilityRequestProjection().records().size());
        assertTrue(appendedByA + appendedByB[0] >= 10);
    }

    /**
     * An event with a wrong previous digest added after a verified log is rejected by both load and append.
     */
    @Test
    void forkedChainAfterAVerifiedLogWasRememberedIsRejectedByLoadAndByAppend(@TempDir Path root) throws Exception {
        var projectId = UUID.randomUUID();
        var actor = NodeIdentity.generate();
        var warm = new PredictionEventStore(root, projectId);
        appendRequest(warm, actor, actor, "req_TEST1234567890ABC001");
        appendRequest(warm, actor, actor, "req_TEST1234567890ABC002");
        var wrongPrevious = new byte[32];
        Arrays.fill(wrongPrevious, (byte) 1);
        writeEvent(root, projectId, 3L, 3L, wrongPrevious);

        assertEquals(INVALID_LOG, assertThrows(CoordinationException.class, () -> new PredictionEventStore(root, projectId)).getMessage());
        assertEquals(INVALID_LOG, assertThrows(CoordinationException.class,
                () -> warm.append(UUID.randomUUID(), PredictionEventType.PARTICIPANT_HEARTBEAT, actor.nodeId(), new byte[0], actor)).getMessage());
    }

    /**
     * A changed head file, a gap and a log shorter than the applied order are all rejected, and restoring the file
     * restores the log.
     */
    @Test
    void remembersNothingItCannotRecheck(@TempDir Path root) throws Exception {
        var projectId = UUID.randomUUID();
        var actor = NodeIdentity.generate();
        var warm = new PredictionEventStore(root, projectId);
        for (int index = 1; index <= 3; index++) {
            appendRequest(warm, actor, actor, "req_TEST1234567890ABC00" + index);
        }
        Path events = root.resolve(EVENTS_DIRECTORY);
        Path head = events.resolve(String.format(ENTRY_FILE_FORMAT, 3L));
        byte[] headBytes = Files.readAllBytes(head);

        byte[] flipped = headBytes.clone();
        flipped[flipped.length / 2] ^= 1;
        Files.write(head, flipped);
        assertThrows(Exception.class, () -> new PredictionEventStore(root, projectId), "the head file changed");

        Files.write(head, headBytes);
        assertEquals(3L, new PredictionEventStore(root, projectId).headSequence(), "restoring the file restores the log");

        Path middle = events.resolve(String.format(ENTRY_FILE_FORMAT, 2L));
        byte[] middleBytes = Files.readAllBytes(middle);
        Files.delete(middle);
        assertEquals(INVALID_LOG, assertThrows(CoordinationException.class, () -> new PredictionEventStore(root, projectId)).getMessage(), "a gap");
        Files.write(middle, middleBytes);

        // The applied order names the entry, so a log that lost its head is contradictory state, not a shorter log.
        Files.delete(head);
        assertEquals(INVALID_LOG, assertThrows(CoordinationException.class, () -> new PredictionEventStore(root, projectId)).getMessage(),
                "a log shorter than the applied order is not served from memory");

        // Without the lines naming it, a shorter log is just a shorter log, and nothing is served from memory.
        Files.write(root.resolve("applied.order"), "self 1\nself 2\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(2L, new PredictionEventStore(root, projectId).headSequence(), "a shorter log is not served from memory");
    }

    /**
     * A sequence gap is rejected by both load and append.
     */
    @Test
    void sequenceGapIsRejectedByLoadAndByAppend(@TempDir Path root) throws Exception {
        assertBothRejectBadLog(root, UUID.randomUUID(), 1L, 2L, new byte[32]);
    }

    /**
     * A broken hash chain is rejected by both load and append.
     */
    @Test
    void brokenHashChainIsRejectedByLoadAndByAppend(@TempDir Path root) throws Exception {
        var wrongPrevious = new byte[32];
        Arrays.fill(wrongPrevious, (byte) 1);
        assertBothRejectBadLog(root, UUID.randomUUID(), 1L, 1L, wrongPrevious);
    }

    // endregion

    // region Helpers

    /**
     * Appends a capability request created by one node for another with the given handle.
     */
    private static void appendRequest(PredictionEventStore store, NodeIdentity requester, NodeIdentity owner, String handle) throws Exception {
        var payload = new CapabilityRequestPayload(CapabilityRequestHandle.parse(handle),
                "catalog.product-query",
                requester.nodeId(),
                owner.nodeId(),
                UUID.nameUUIDFromBytes(handle.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                new CapabilityContract("UUID id", "Optional<P>", List.of("behavior"), List.of("test")),
                CapabilityLifecycleState.AWAITING_OWNER,
                null,
                0L);
        store.append(UUID.randomUUID(), PredictionEventType.CAPABILITY_REQUEST_CREATED, requester.nodeId(), payload.encode(), requester);
    }

    /**
     * Writes a signed heartbeat event straight into an event file, bypassing the store.
     */
    private static void writeEvent(Path root, UUID projectId, long fileSequence, long eventSequence, byte[] previousDigest) throws Exception {
        var signer = NodeIdentity.generate();
        var event = PredictionEvent.create(new ProjectId(projectId),
                new PredictionId(UUID.randomUUID()),
                new EventSequence(eventSequence),
                PredictionEventType.PARTICIPANT_HEARTBEAT,
                new NodeId(signer.nodeId()),
                new byte[0],
                previousDigest,
                signer,
                1L);
        Files.write(root.resolve(EVENTS_DIRECTORY).resolve(String.format(ENTRY_FILE_FORMAT, fileSequence)), event.encoded());
    }

    /**
     * Asserts that both loading a new store and appending through an open one reject a log that gained a bad event file.
     */
    private static void assertBothRejectBadLog(Path root, UUID projectId, long fileSequence, long eventSequence, byte[] previousDigest) throws Exception {
        var open = new PredictionEventStore(root, projectId);
        writeEvent(root, projectId, fileSequence, eventSequence, previousDigest);
        var actor = NodeIdentity.generate();

        CoordinationException load = assertThrows(CoordinationException.class, () -> new PredictionEventStore(root, projectId));
        CoordinationException head = assertThrows(CoordinationException.class,
                () -> open.append(UUID.randomUUID(), PredictionEventType.PARTICIPANT_HEARTBEAT, actor.nodeId(), new byte[0], actor));

        assertEquals(INVALID_LOG, load.getMessage());
        assertEquals(INVALID_LOG, head.getMessage());
    }

    /**
     * Appends ten requests through a store and returns how many succeeded before it lost every retry.
     */
    private static int appendMany(PredictionEventStore store, NodeIdentity actor, String writer) {
        var appended = 0;
        try {
            for (int index = 0; index < 10; index++) {
                appendRequest(store, actor, actor, String.format("req_TEST1234567890ABC%s%02d", writer, index));
                appended++;
            }
        } catch (CoordinationException lostEveryRetry) {
            assertEquals("event append lost its sequence to other writers", lostEveryRetry.getMessage());
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
        return appended;
    }

    // endregion
}
