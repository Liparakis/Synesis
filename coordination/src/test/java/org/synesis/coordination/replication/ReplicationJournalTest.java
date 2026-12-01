package org.synesis.coordination.replication;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The journal says why a session to a peer ended (2026-10-16: a link dropped about fifteen minutes into a real run
 * and nothing recorded the cause), and stays small.
 */
final class ReplicationJournalTest {

    // region Constants

    /**
     * A session-start line for node A.
     */
    private static final String NODE_A_CONNECTED = "CONNECTED peer=nodeA expiry=30s";

    /**
     * Node ID of the virtual machine peer in the recorded run.
     */
    private static final String VM_PEER = "sl1-vm";

    // endregion

    // region Fields

    /**
     * Project folder holding the journal file.
     */
    @TempDir
    Path root;

    // endregion

    // region Tests

    /**
     * The newest disconnect line is read back with its reason and time, and all three lines remain.
     */
    @Test
    void theLastDisconnectIsReadBackWithItsReasonAndTime() {
        var journal = new ReplicationJournal(root);
        journal.record(Instant.parse("2026-10-16T14:00:00Z"), NODE_A_CONNECTED);
        journal.record(Instant.parse("2026-10-16T14:15:11Z"), "DISCONNECT peer=nodeA reason=LIVENESS_EXPIRED liveness=EXPIRED lasted=911s");
        journal.record(Instant.parse("2026-10-16T14:15:12Z"), "REDIAL_FAILED attempt=1 cause=ConnectTimeoutException");

        assertEquals(Optional.of("LIVENESS_EXPIRED 2026-10-16T14:15:11Z peer=nodeA reason=LIVENESS_EXPIRED liveness=EXPIRED lasted=911s"),
                ReplicationJournal.lastDisconnect(root));
        assertEquals(3, ReplicationJournal.read(root).size());
    }

    /**
     * Without any disconnect, or without a folder, there is no last disconnect.
     */
    @Test
    void noSessionEndedMeansNoLastDisconnect() {
        new ReplicationJournal(root).record(NODE_A_CONNECTED);

        assertEquals(Optional.empty(), ReplicationJournal.lastDisconnect(root));
        assertEquals(Optional.empty(), ReplicationJournal.lastDisconnect(root.resolve("absent")));
    }

    /**
     * A peer counts as connected when its newest session line is a connection, and the end of a replaced session does
     * not disconnect it.
     */
    @Test
    void aPeerIsConnectedWhenItsNewestSessionLineSaysSoAndAReplacedSessionsEndDoesNotDisconnectIt() {
        var journal = new ReplicationJournal(root);
        journal.record(NODE_A_CONNECTED);
        journal.record("CONNECTED peer=nodeB expiry=30s");
        journal.record("DISCONNECT peer=nodeB reason=LIVENESS_EXPIRED liveness=EXPIRED lasted=840s");
        journal.record("REDIAL_FAILED attempt=1 cause=ConnectTimeoutException");
        journal.record("CONNECTED peer=nodeC expiry=30s");
        journal.record("CONNECTED peer=nodeC expiry=30s");
        journal.record("DISCONNECT peer=nodeC reason=TRANSPORT_CLOSED liveness=ALIVE lasted=3s replaced=true");

        assertEquals(Set.of("nodeA", "nodeC"), ReplicationJournal.connectedPeers(root));
        assertEquals(Set.of(), ReplicationJournal.connectedPeers(root.resolve("absent")));
    }

    /**
     * Each connected peer is read with the start of its current session, an unreadable time counts as the epoch, and a
     * cut-off peer is absent.
     */
    @Test
    void eachConnectedPeerIsReadWithTheStartOfItsCurrentSession() throws Exception {
        var journal = new ReplicationJournal(root);
        journal.record(Instant.parse("2026-10-18T07:56:38.278714200Z"), "CONNECTED peer=sl1-vm expiry=30s");
        journal.record(Instant.parse("2026-10-18T07:58:43.270483700Z"), "DISCONNECT peer=sl1-vm reason=LIVENESS_EXPIRED liveness=EXPIRED lasted=125s");
        assertEquals(Map.of(), ReplicationJournal.connectedSince(root), "cut off");
        journal.record(Instant.parse("2026-10-18T08:18:20.514915700Z"), "CONNECTED peer=sl1-vm expiry=30s");
        journal.record(Instant.parse("2026-10-18T08:18:21Z"), "CONNECTED peer=sl1-third expiry=30s");
        journal.record(Instant.parse("2026-10-18T08:18:22Z"), "DISCONNECT peer=sl1-third reason=TRANSPORT_CLOSED liveness=ALIVE lasted=1s replaced=true");

        assertEquals(Map.of(VM_PEER, Instant.parse("2026-10-18T08:18:20.514915700Z"), "sl1-third", Instant.parse("2026-10-18T08:18:21Z")), ReplicationJournal.connectedSince(root));
        assertEquals(Set.of(VM_PEER, "sl1-third"), ReplicationJournal.connectedPeers(root));

        Files.writeString(root.resolve(ReplicationJournal.FILE), "yesterday CONNECTED peer=sl1-vm expiry=30s\n");
        assertEquals(Map.of(VM_PEER, Instant.EPOCH), ReplicationJournal.connectedSince(root), "a start whose time is unreadable is the oldest, so it resumes nobody");
    }

    /**
     * The journal keeps only the newest lines, and a newline inside an event is folded so it cannot forge a second line.
     */
    @Test
    void onlyTheLastLinesAreKeptAndAnEventCannotSpanLines() {
        var journal = new ReplicationJournal(root);
        journal.record(Instant.parse("2026-10-16T14:00:00Z"), "DISCONNECT peer=old reason=TRANSPORT_CLOSED");
        for (int index = 0; index < ReplicationJournal.MAX_LINES + 20; index++) {
            journal.record("REDIAL_OK attempts=" + index);
        }
        journal.record("DISCONNECT peer=nodeB reason=PROTOCOL_ERROR\nREDIAL_OK forged=true");

        List<String> lines = ReplicationJournal.read(root);
        assertEquals(ReplicationJournal.MAX_LINES, lines.size());
        assertTrue(lines.getLast().endsWith("DISCONNECT peer=nodeB reason=PROTOCOL_ERROR REDIAL_OK forged=true"), lines.getLast());
        assertTrue(ReplicationJournal.lastDisconnect(root).orElseThrow().startsWith("PROTOCOL_ERROR "));
        assertTrue(lines.stream().noneMatch(line -> line.contains("peer=old")), "the oldest line was dropped");
    }

    // endregion
}
