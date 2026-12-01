package org.synesis.coordination.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.application.WorkIntentService;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.link.identity.NodeIdentity;

/**
 * The role of a computer's log is persisted per coordination folder, so every process that opens the log resolves
 * the same one; a file that cannot be understood never turns the log into a leader's.
 */
final class ReplicationRoleFileTest {

    // region Constants

    /**
     * The leader node ID written in member settings files.
     */
    private static final String LEADER_FILE_NODE = "sl1-leader";

    // endregion

    // region Fields

    /**
     * Project ID of the log.
     */
    private final UUID project = UUID.randomUUID();

    /**
     * Identity of this computer's node.
     */
    private NodeIdentity self;

    // endregion

    // region Setup

    /**
     * Creates the node identity.
     */
    @BeforeEach
    void setUp() throws Exception {
        self = NodeIdentity.generate();
    }

    // endregion

    // region Tests

    /**
     * A folder without a settings file appends locally as a leader and creates no settings file.
     */
    @Test
    void aFolderWithNoSettingsIsALeaderAndAppendsLocallyAsBefore(@TempDir Path root) throws Exception {
        announce(root);

        assertEquals(2, PredictionEventStore.recordedEvents(root));
        assertFalse(Files.exists(root.resolve(ReplicationSettings.FILE)));
    }

    /**
     * A leader settings file still appends locally and keeps its members.
     */
    @Test
    void aLeaderFileKeepsTheLogDecidingItsOwnEntries(@TempDir Path root) throws Exception {
        ReplicationSettings.leader(Set.of("sl1-a", "sl1-b")).write(root);

        announce(root);

        assertEquals(2, PredictionEventStore.recordedEvents(root));
        assertEquals(Set.of("sl1-a", "sl1-b"), ReplicationSettings.read(root).orElseThrow().members());
    }

    /**
     * A member settings file makes every open a member that appends to its own log without reaching a leader.
     */
    @Test
    void aMemberFileMakesEveryOpenAMemberThatAppendsToItsOwnLogWithNoLeaderToReach(@TempDir Path root)
            throws Exception {
        ReplicationSettings.member(LEADER_FILE_NODE).write(root);

        announce(root);

        assertEquals(2, PredictionEventStore.recordedEvents(root));
        assertTrue(new PredictionEventStore(root, project).isReplicationMember());
        assertEquals(2, new PredictionEventStore(root, project).events().size());
    }

    /**
     * Every malformed settings file refuses appends with the invalid message, records no event and is treated as a
     * member.
     */
    @Test
    void aFileThatCannotBeUnderstoodRefusesEveryAppendAndIsNeverALeader(@TempDir Path root) throws Exception {
        for (String text : List.of("", "\n", "role=leader", "role=boss\n", "role=member\n", "role=member\nleader=\n",
                "role=member\nleader=a b\n", "role=member\nleader=a\nleader=b\n", "role=member\nleader=a\nmember=b\n",
                "role=leader\nleader=a\n", "role=leader\nmember=a\nmember=a\n", "leader=a\nrole=member\n",
                "role=member\r\nleader=a\r\n", "role = member\nleader=a\n", "role=member\nleader=a\nextra=1\n",
                "role=member\nleader=" + "x".repeat(129) + "\n", "{\"role\":\"member\"}\n")) {
            Files.writeString(root.resolve(ReplicationSettings.FILE), text);

            IOException refusal = assertThrows(IOException.class, () -> announce(root), text);

            assertEquals(ReplicationSettings.INVALID, refusal.getMessage(), text);
            assertEquals(0, PredictionEventStore.recordedEvents(root), text);
            assertTrue(new PredictionEventStore(root, project).isReplicationMember(), text);
            assertThrows(CoordinationException.class, () -> ReplicationSettings.read(root), text);
        }
    }

    /**
     * A log whose settings file became unreadable can still be read.
     */
    @Test
    void aLogWithARefusingRoleCanStillBeRead(@TempDir Path root) throws Exception {
        announce(root);
        Files.writeString(root.resolve(ReplicationSettings.FILE), "garbage");

        assertEquals(2, new PredictionEventStore(root, project).events().size());
    }

    /**
     * An oversized settings file and a directory in its place are both invalid.
     */
    @Test
    void aSettingsFileThatIsTooLargeOrNotAFileIsInvalid(@TempDir Path root) throws Exception {
        Files.writeString(root.resolve(ReplicationSettings.FILE), "role=leader\n" + "member=x\n".repeat(10_000));
        assertEquals(ReplicationSettings.INVALID,
                assertThrows(CoordinationException.class, () -> ReplicationSettings.read(root)).code());
        Files.delete(root.resolve(ReplicationSettings.FILE));
        Files.createDirectory(root.resolve(ReplicationSettings.FILE));
        assertEquals(ReplicationSettings.INVALID,
                assertThrows(CoordinationException.class, () -> ReplicationSettings.read(root)).code());
    }

    /**
     * Member and leader settings round trip, a later write replaces the earlier file, a leader with two words is refused
     * and no extra file remains.
     */
    @Test
    void settingsRoundTripAndReplaceAnEarlierFile(@TempDir Path root) throws Exception {
        ReplicationSettings.member(LEADER_FILE_NODE).write(root);
        assertEquals(LEADER_FILE_NODE, ReplicationSettings.read(root).orElseThrow().leaderNodeId());
        assertTrue(ReplicationSettings.read(root).orElseThrow().isMember());

        ReplicationSettings.leader(Set.of("sl1-m")).write(root);

        assertFalse(ReplicationSettings.read(root).orElseThrow().isMember());
        assertEquals(Set.of("sl1-m"), ReplicationSettings.read(root).orElseThrow().members());
        assertThrows(CoordinationException.class, () -> ReplicationSettings.member("two words").write(root));
        try (var files = Files.list(root)) {
            assertEquals(List.of(ReplicationSettings.FILE), files.map(path -> path.getFileName().toString()).toList());
        }
    }

    // endregion

    // region Helpers

    /**
     * Builds an announced work intent for one path.
     */
    private WorkIntent lane(String path) {
        var intentId = UUID.randomUUID();
        return new WorkIntent(intentId, project, "agt-1", "codex", UUID.randomUUID(), "goal", "acceptance",
                "base-commit", List.of(ResourceSelector.pathExact(path)), 1, UUID.randomUUID(),
                WorkIntent.defaultAuthorityLineage(intentId), WorkIntent.Status.ANNOUNCED,
                WorkIntent.Role.PRODUCER, List.of());
    }

    /**
     * Announces a lane through a freshly opened store on the given folder.
     */
    private void announce(Path root) throws Exception {
        assertTrue(new WorkIntentService(new PredictionEventStore(root, project), self).announce(lane("src/a.py")).acquired());
    }

    // endregion
}
