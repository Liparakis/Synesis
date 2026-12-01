package org.synesis.workspace.application.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.coordination.application.MembershipService;
import org.synesis.coordination.persistence.CodeTransferCodec;
import org.synesis.coordination.persistence.CodeTransferMessage;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.coordination.persistence.ReplicationPeers;
import org.synesis.coordination.persistence.ReplicationSettings;
import org.synesis.link.identity.NodeIdentity;

/**
 * Which computers bring their checkout up to {@code main} before a lane (ADR-0098 step 6): one that joined a shared
 * project and is not its owner, never the owner and never a single computer. The code side is a recording stand-in for
 * the coordination server, so only the decision is under test.
 */
class CodeExchangeFollowLeaderIfMemberTest {

    // region Constants

    /**
     * A commit identifier the fake peer answers with.
     */
    private static final String COMMIT = "a".repeat(40);

    // endregion

    // region Fields

    /**
     * The temporary directory that holds the computer's coordination and control folders.
     */
    @TempDir
    Path temp;

    /**
     * The project identifier.
     */
    private final UUID project = UUID.randomUUID();

    /**
     * The references the fake peer was asked to fetch.
     */
    private final List<String> asked = new CopyOnWriteArrayList<>();

    /**
     * The computer's coordination directory.
     */
    private Path coordination;

    /**
     * The computer's control checkout directory.
     */
    private Path control;

    /**
     * The identity of this computer.
     */
    private NodeIdentity self;

    /**
     * The identity of the computer that invited this one.
     */
    private NodeIdentity inviter;

    /**
     * Whether the fake peer answers that main cannot be had.
     */
    private boolean unavailable;

    // endregion

    // region Setup

    /**
     * Registers a fake code peer that records what it is asked and answers a fetch of main.
     */
    @BeforeEach
    void setUp() throws Exception {
        coordination = temp.resolve("self/coordination");
        control = temp.resolve("self/control");
        self = NodeIdentity.generate();
        inviter = NodeIdentity.generate();
        CodeExchange.register(coordination, request -> {
            CodeTransferMessage message = CodeTransferCodec.decode(request);
            asked.add(((CodeTransferMessage.Fetch) message).wanted());
            return CodeTransferCodec.encode(unavailable ? new CodeTransferMessage.Unavailable("NOT_YET") : new CodeTransferMessage.Fetched(COMMIT));
        });
    }

    /**
     * Removes the fake code peer.
     */
    @AfterEach
    void unregister() throws Exception {
        CodeExchange.register(coordination, null);
    }

    // endregion

    // region Tests

    /**
     * A single computer with no replication settings follows nothing.
     */
    @Test
    void aSingleComputerWithNoSettingsFileFollowsNothing() throws Exception {
        assertFalse(follow());

        assertEquals(List.of(), asked);
    }

    /**
     * The owner of a shared project does not follow itself.
     */
    @Test
    void theOwnerOfASharedProjectDoesNotFollowItself() throws Exception {
        ReplicationSettings.sharedProject(null).write(coordination);
        new MembershipService(new PredictionEventStore(coordination, project), self).share(Optional.empty());

        assertFalse(follow());

        assertEquals(List.of(), asked);
    }

    /**
     * A shared project with no owner yet and no dialed inviter follows nothing.
     */
    @Test
    void aSharedFileWithNoOwnerYetAndNoDialedInviterFollowsNothing() throws Exception {
        ReplicationSettings.sharedProject(null).write(coordination);

        assertFalse(follow());

        assertEquals(List.of(), asked);
    }

    /**
     * Before the owner's entries arrive, a computer that dialed an inviter follows main once over the link.
     */
    @Test
    void beforeTheOwnersEntriesArriveAComputerThatDialedAnInviterFollowsMain() throws Exception {
        ReplicationSettings.sharedProject(null).write(coordination);
        ReplicationPeers.rememberDialed(coordination, inviter.nodeId(), "synesis://invitation");

        assertTrue(follow());

        assertEquals(List.of("HEAD"), asked, "main is fetched over Link once");
    }

    /**
     * A computer the owner accepted follows main even when its record of the dial is gone.
     */
    @Test
    void aComputerTheOwnerAcceptedFollowsMainEvenWithTheDialLineGone() throws Exception {
        ReplicationSettings.sharedProject(null).write(coordination);
        ownerSharedWithThisComputer();

        assertTrue(follow());

        assertEquals(List.of("HEAD"), asked);
    }

    /**
     * A member settings file from the earlier leader and member format still follows its leader.
     */
    @Test
    void aStepFiveMemberFileStillFollowsItsLeader() throws Exception {
        ReplicationSettings.member(inviter.nodeId()).write(coordination);

        assertTrue(follow());

        assertEquals(List.of("HEAD"), asked);
    }

    /**
     * A leader settings file from the earlier format follows nobody when there is no inviter.
     */
    @Test
    void aStepFiveLeaderFileDoesNotFollowWithoutAnInviter() throws Exception {
        ReplicationSettings.leader(Set.of(inviter.nodeId())).write(coordination);

        assertFalse(follow());

        assertEquals(List.of(), asked);
    }

    /**
     * When main cannot be had, the lane is refused instead of starting on a stale checkout.
     */
    @Test
    void whenMainCannotBeHadTheLaneIsRefusedNotStartedOnAStaleCheckout() throws Exception {
        ReplicationSettings.sharedProject(null).write(coordination);
        ReplicationPeers.rememberDialed(coordination, inviter.nodeId(), "synesis://invitation");
        unavailable = true;

        CodeRemote.Refused refused = assertThrows(CodeRemote.Refused.class, this::follow);

        assertEquals(CodeRemote.UNAVAILABLE, refused.code());
    }

    /**
     * An unreadable settings file is refused with its own code and fetches nothing.
     */
    @Test
    void anUnreadableSettingsFileIsRefusedWithItsCode() throws Exception {
        java.nio.file.Files.createDirectories(coordination);
        java.nio.file.Files.writeString(coordination.resolve(ReplicationSettings.FILE), "role=shared\nleader=x\n");

        CodeRemote.Refused refused = assertThrows(CodeRemote.Refused.class, this::follow);

        assertEquals(ReplicationSettings.INVALID, refused.code());
        assertEquals(List.of(), asked);
    }

    /**
     * An unreadable dial record is not taken as having joined, so ambiguous state fetches from no one.
     */
    @Test
    void anUnreadableLogOrDialRecordIsNotTakenAsHavingJoined() throws Exception {
        ReplicationSettings.sharedProject(null).write(coordination);
        java.nio.file.Files.writeString(coordination.resolve(ReplicationPeers.FILE), "garbage\n");

        assertFalse(follow(), "ambiguous state does not fetch from anyone");

        assertEquals(List.of(), asked);
    }

    // endregion

    // region Helpers

    /**
     * Asks this computer to follow its leader's main if it is a member.
     */
    private boolean follow() throws Exception {
        return CodeExchange.followLeaderIfMember(coordination, project, control, self.nodeId());
    }

    /** The inviter's log, shared by it with this computer accepted, copied here the way a Link exchange would. */
    private void ownerSharedWithThisComputer() throws Exception {
        var inviterStore = new PredictionEventStore(temp.resolve("inviter"), project);
        var owner = new MembershipService(inviterStore, inviter);
        owner.share(Optional.empty());
        owner.requestJoin(self.nodeId());
        owner.answer(self.nodeId(), true);
        var mine = new PredictionEventStore(coordination, project);
        List<byte[]> entries = new PredictionEventStore(temp.resolve("inviter"), project).entriesAfter(PredictionEventStore.OWN_LOG, 0, 1000, Integer.MAX_VALUE);
        mine.placeCopies(inviter.nodeId(), entries);
    }

    // endregion
}
