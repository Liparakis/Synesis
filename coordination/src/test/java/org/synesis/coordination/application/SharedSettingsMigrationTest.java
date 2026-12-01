package org.synesis.coordination.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.domain.membership.MembershipProjection;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.coordination.persistence.ReplicationPeers;
import org.synesis.coordination.persistence.ReplicationSettings;
import org.synesis.link.identity.NodeIdentity;

/**
 * A step-5 settings file becomes entries and a {@code role=shared} file once, when the server starts (ADR-0098 step 6,
 * designer item 14).
 */
final class SharedSettingsMigrationTest {

    // region Constants

    /**
     * The Git remote name kept across migration.
     */
    private static final String REMOTE = "origin";

    // endregion

    // region Fields

    /**
     * Project ID of the log.
     */
    private final UUID project = UUID.randomUUID();

    /**
     * Project folder under migration.
     */
    private Path root;

    /**
     * Identity of this computer's node.
     */
    private NodeIdentity self;

    /**
     * Store opened on the project folder before migration.
     */
    private PredictionEventStore store;

    // endregion

    // region Setup

    /**
     * Creates the folder, identity and store.
     */
    @BeforeEach
    void setUp(@TempDir Path directory) throws Exception {
        root = directory;
        self = NodeIdentity.generate();
        store = new PredictionEventStore(root, project);
    }

    // endregion

    // region Tests

    /**
     * A leader file with two members becomes a shared project owned by this node with both members accepted, no recovery
     * key, and a shared file keeping the code remote.
     */
    @Test
    void aLeaderFileWithTwoMembersSharesTheProjectAndAcceptsBothAndIsRewrittenKeepingTheCodeRemote() throws Exception {
        String first = NodeIdentity.generate().nodeId();
        String second = NodeIdentity.generate().nodeId();
        ReplicationSettings.leader(Set.of(first, second)).withCodeRemote(REMOTE).write(root);

        assertTrue(SharedSettingsMigration.migrate(root, store, self));

        MembershipProjection membership = membership();
        assertTrue(membership.shared());
        assertEquals(self.nodeId(), membership.owner().orElseThrow());
        assertEquals(Set.of(self.nodeId(), first, second), membership.members());
        assertEquals(2, membership.revision(), "one owner statement per accepted member");
        assertEquals(0, membership.recoveryPublicKey().length, "no recovery key is invented");
        assertEquals(0, membership.openRequests().size());
        assertEquals(ReplicationSettings.sharedProject(REMOTE), ReplicationSettings.read(root).orElseThrow());
        assertEquals("role=shared\ncode.remote=origin\n", Files.readString(root.resolve(ReplicationSettings.FILE)));
    }

    /**
     * A leader file with no members and no remote makes the project shared with only the owner.
     */
    @Test
    void aLeaderFileWithNoMembersAndNoRemoteSharesTheProjectOnly() throws Exception {
        ReplicationSettings.leader(Set.of()).write(root);

        assertTrue(SharedSettingsMigration.migrate(root, store, self));

        assertEquals(Set.of(self.nodeId()), membership().members());
        assertEquals("role=shared\n", Files.readString(root.resolve(ReplicationSettings.FILE)));
    }

    /**
     * Running the migration again reports no change, writes no entry and leaves the file as it was.
     */
    @Test
    void aSecondRunChangesNothing() throws Exception {
        String member = NodeIdentity.generate().nodeId();
        ReplicationSettings.leader(Set.of(member)).write(root);
        assertTrue(SharedSettingsMigration.migrate(root, store, self));
        long head = new PredictionEventStore(root, project).logHeads().get(PredictionEventStore.OWN_LOG);
        String file = Files.readString(root.resolve(ReplicationSettings.FILE));

        assertFalse(SharedSettingsMigration.migrate(root, store, self));

        assertEquals(head, new PredictionEventStore(root, project).logHeads().get(PredictionEventStore.OWN_LOG), "no entry is written twice");
        assertEquals(file, Files.readString(root.resolve(ReplicationSettings.FILE)));
    }

    /**
     * A migration interrupted after some entries completes the remaining members without repeating the written ones.
     */
    @Test
    void aMigrationThatDiedAfterTheEntriesButBeforeTheFileRunsAgainWithoutWritingThemTwice() throws Exception {
        String first = NodeIdentity.generate().nodeId();
        String second = NodeIdentity.generate().nodeId();
        ReplicationSettings.leader(Set.of(first, second)).write(root);
        new MembershipService(store, self).migrateOwner(Set.of(first));
        assertEquals(Set.of(self.nodeId(), first), membership().members());

        assertTrue(SharedSettingsMigration.migrate(root, store, self));

        assertEquals(Set.of(self.nodeId(), first, second), membership().members());
        assertEquals(2, membership().revision());
        assertEquals(ReplicationSettings.sharedProject(null), ReplicationSettings.read(root).orElseThrow());
    }

    /**
     * A member file whose leader was dialed becomes shared, writes no entries and keeps its dial record.
     */
    @Test
    void aMemberFileWhoseLeaderItDialedBecomesSharedAndKeepsTheDialLine() throws Exception {
        String leader = NodeIdentity.generate().nodeId();
        ReplicationPeers.rememberDialed(root, leader, "synesis://invitation");
        ReplicationSettings.member(leader).withCodeRemote(REMOTE).write(root);

        assertTrue(SharedSettingsMigration.migrate(root, store, self));

        assertEquals(ReplicationSettings.sharedProject(REMOTE), ReplicationSettings.read(root).orElseThrow());
        assertFalse(membership().shared(), "a member writes no entries: it waits for the owner's");
        assertEquals(Set.of(leader), ReplicationPeers.read(root).dialed().keySet());
        assertEquals(List.of(), List.copyOf(membership().members()));
    }

    /**
     * A member file whose leader was never dialed is left unchanged.
     */
    @Test
    void aMemberFileWhoseLeaderItNeverDialedIsLeftAsItWas() throws Exception {
        String leader = NodeIdentity.generate().nodeId();
        String other = NodeIdentity.generate().nodeId();
        ReplicationPeers.rememberDialed(root, other, "synesis://invitation");
        ReplicationSettings.member(leader).write(root);
        String before = Files.readString(root.resolve(ReplicationSettings.FILE));

        assertFalse(SharedSettingsMigration.migrate(root, store, self));

        assertEquals(before, Files.readString(root.resolve(ReplicationSettings.FILE)));
        assertEquals(ReplicationSettings.member(leader), ReplicationSettings.read(root).orElseThrow());
        assertFalse(membership().shared());
    }

    /**
     * With no settings file or an already shared file the migration does nothing.
     */
    @Test
    void aSharedFileOrNoFileIsLeftAlone() throws Exception {
        assertFalse(SharedSettingsMigration.migrate(root, store, self));
        assertTrue(ReplicationSettings.read(root).isEmpty());
        assertFalse(membership().shared());

        ReplicationSettings.sharedProject(REMOTE).write(root);
        assertFalse(SharedSettingsMigration.migrate(root, store, self));
        assertFalse(membership().shared(), "a shared file is not shared again by the migration");
    }

    // endregion

    // region Helpers

    /**
     * Reads the membership projection from a freshly opened store.
     */
    private MembershipProjection membership() throws Exception {
        return new PredictionEventStore(root, project).membershipProjection();
    }

    // endregion
}
