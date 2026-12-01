package org.synesis.coordination.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.exception.CoordinationException;

/**
 * What a restart may resume is read from a strict local file: a file that cannot be understood resumes nothing, and a
 * node that is forgotten is not resumed.
 */
final class ReplicationPeersTest {

    // region Constants

    /**
     * The first peer node ID.
     */
    private static final String NODE_A = "node-a";

    /**
     * The second peer node ID.
     */
    private static final String NODE_B = "node-b";

    // endregion

    // region Fields

    /**
     * Project folder holding the peers file.
     */
    @TempDir
    Path root;

    // endregion

    // region Tests

    /**
     * A dialed link and the nodes hosted per port are remembered and read back as recorded.
     */
    @Test
    void recordsWhatTheComputerDialedAndHostedAndReadsItBack() throws Exception {
        ReplicationPeers.rememberDialed(root, "node-h", "synesis://join/SLB3-abc");
        ReplicationPeers.rememberHosted(root, 40000, NODE_A);
        ReplicationPeers.rememberHosted(root, 40000, NODE_B);
        ReplicationPeers.rememberHosted(root, 40001, "node-c");

        var read = ReplicationPeers.read(root);

        assertEquals(Map.of("node-h", "synesis://join/SLB3-abc"), read.dialed());
        assertEquals(Map.of(40000, Set.of(NODE_A, NODE_B), 40001, Set.of("node-c")), read.hosted());
    }

    /**
     * A missing peers file reads as the empty record.
     */
    @Test
    void aMissingFileRecordsNothing() throws Exception {
        assertEquals(ReplicationPeers.none(), ReplicationPeers.read(root));
    }

    /**
     * Forgetting a node removes its dialed and hosted records, and the file disappears once nothing is left.
     */
    @Test
    void forgettingANodeDropsEveryRecordOfItAndTheFileWhenNothingIsLeft() throws Exception {
        ReplicationPeers.rememberDialed(root, NODE_A, "link-a");
        ReplicationPeers.rememberHosted(root, 40000, NODE_A);
        ReplicationPeers.rememberHosted(root, 40000, NODE_B);

        ReplicationPeers.forget(root, NODE_A);

        var read = ReplicationPeers.read(root);
        assertTrue(read.dialed().isEmpty());
        assertEquals(Map.of(40000, Set.of(NODE_B)), read.hosted());
        ReplicationPeers.forget(root, NODE_B);
        assertFalse(Files.exists(root.resolve(ReplicationPeers.FILE)));
    }

    /**
     * Retaining a single node removes every other dialed and hosted record.
     */
    @Test
    void retainingOnlyOneNodeDropsTheOthers() throws Exception {
        ReplicationPeers.rememberDialed(root, NODE_A, "link-a");
        ReplicationPeers.rememberDialed(root, NODE_B, "link-b");
        ReplicationPeers.rememberHosted(root, 40000, "node-c");

        ReplicationPeers.retainOnly(root, Set.of(NODE_B));

        assertEquals(new ReplicationPeers(Map.of(NODE_B, "link-b"), Map.of()), ReplicationPeers.read(root));
    }

    /**
     * Each malformed line shape makes reading fail with the invalid code.
     */
    @Test
    void aFileThatDoesNotFollowTheFormatIsAnError() throws Exception {
        for (String text : new String[] {"dial=node-a\n", "dial=node-a link extra\n", "host=0 node-a\n", "host=70000 node-a\n", "host=x node-a\n", "host=40000 node-a\nhost=40000 node-a\n",
                "dial=node-a l1\ndial=node-a l2\n", "grant=node-a\n", "dial=node-a link", "dial= link\n"}) {
            Files.writeString(root.resolve(ReplicationPeers.FILE), text);
            CoordinationException invalid = assertThrows(CoordinationException.class, () -> ReplicationPeers.read(root), text);
            assertEquals(ReplicationPeers.INVALID, invalid.code());
        }
    }

    /**
     * Recording a hosted node replaces an unreadable file with a valid one.
     */
    @Test
    void aWriteReplacesAFileThatCannotBeRead() throws Exception {
        Files.writeString(root.resolve(ReplicationPeers.FILE), "garbage\n");

        ReplicationPeers.rememberHosted(root, 40000, NODE_A);

        assertEquals(Map.of(40000, Set.of(NODE_A)), ReplicationPeers.read(root).hosted());
    }

    // endregion
}
