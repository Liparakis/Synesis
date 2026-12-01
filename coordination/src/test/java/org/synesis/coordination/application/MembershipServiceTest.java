package org.synesis.coordination.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.domain.membership.MembershipProjection;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.coordination.persistence.ReplicationPeers;
import org.synesis.coordination.persistence.ReplicationSettings;
import org.synesis.link.identity.NodeIdentity;

/**
 * The owner's computer writing membership entries through its own log (ADR-0098 step 6).
 */
final class MembershipServiceTest {

    // region Constants

    /**
     * A placeholder invitation link recorded as dialed.
     */
    private static final String INVITATION = "synesis-link-invitation";

    /**
     * The refusal message for a computer that already belongs to another project.
     */
    private static final String JOINED_ANOTHER = "JOINED_ANOTHER_PROJECT";

    // endregion

    // region Fields

    /**
     * Project ID of the log.
     */
    private final UUID project = UUID.randomUUID();

    /**
     * Project folder of the log.
     */
    private Path root;

    /**
     * Identity of the owner's computer.
     */
    private NodeIdentity owner;

    /**
     * Identity of a computer asking to join.
     */
    private NodeIdentity joiner;

    /**
     * Membership service of the owner.
     */
    private MembershipService service;

    // endregion

    // region Setup

    /**
     * Creates the identities and the owner's service.
     */
    @BeforeEach
    void setUp(@TempDir Path directory) throws Exception {
        root = directory;
        owner = NodeIdentity.generate();
        joiner = NodeIdentity.generate();
        service = new MembershipService(new PredictionEventStore(root, project), owner);
    }

    // endregion

    // region Tests

    /**
     * Sharing succeeds once and then writes nothing, leaving the owner as the only member.
     */
    @Test
    void sharingIsOnceOnly() throws Exception {
        assertTrue(service.share(Optional.empty()));
        assertFalse(service.share(Optional.empty()), "an already shared project writes nothing");

        assertEquals(Set.of(owner.nodeId()), membership().members());
        assertEquals(owner.nodeId(), membership().owner().orElseThrow());
    }

    /**
     * A second join request from a waiting joiner returns the same request and writes no second one.
     */
    @Test
    void aJoinRequestIsWrittenOncePerWaitingJoiner() throws Exception {
        service.share(Optional.empty());

        UUID first = service.requestJoin(joiner.nodeId()).orElseThrow();
        UUID again = service.requestJoin(joiner.nodeId()).orElseThrow();

        assertEquals(first, again, "the waiting request is returned, not a second one");
        assertEquals(1, membership().requests().size());
        assertEquals(1, membership().openRequests().size());
        assertEquals(joiner.nodeId(), membership().openRequests().getFirst().joinerNodeId());
    }

    /**
     * A join request after a decline is a new request, and the declined joiner is not a member.
     */
    @Test
    void aJoinRequestAfterADeclineIsAFreshOne() throws Exception {
        service.share(Optional.empty());
        UUID first = service.requestJoin(joiner.nodeId()).orElseThrow();
        service.answer(joiner.nodeId(), false);

        UUID second = service.requestJoin(joiner.nodeId()).orElseThrow();

        assertFalse(first.equals(second));
        assertEquals(1, membership().openRequests().size());
        assertFalse(service.isMember(joiner.nodeId()));
    }

    /**
     * Answering with no waiting request is refused with the unknown-request code and writes nothing, while a repeated
     * acceptance writes nothing and a decline of a member is refused.
     */
    @Test
    void anAnswerWithoutAWaitingRequestIsRefusedWithAStableCodeAndWritesNothing() throws Exception {
        service.share(Optional.empty());
        long head = new PredictionEventStore(root, project).logHeads().get(PredictionEventStore.OWN_LOG);

        IOException unknown = assertThrows(IOException.class, () -> service.answer(joiner.nodeId(), true));

        assertEquals("JOIN_REQUEST_UNKNOWN", unknown.getMessage());
        assertEquals(head, new PredictionEventStore(root, project).logHeads().get(PredictionEventStore.OWN_LOG));

        service.requestJoin(joiner.nodeId());
        service.answer(joiner.nodeId(), true);
        long accepted = new PredictionEventStore(root, project).logHeads().get(PredictionEventStore.OWN_LOG);
        // Accepting a member again writes nothing, so an acceptance repeated after a lost response succeeds.
        service.answer(joiner.nodeId(), true);
        assertEquals(accepted, new PredictionEventStore(root, project).logHeads().get(PredictionEventStore.OWN_LOG));
        assertEquals("JOIN_REQUEST_UNKNOWN", assertThrows(IOException.class, () -> service.answer(joiner.nodeId(), false)).getMessage(),
                "a request answered is no longer waiting, and a member is not declined");
    }

    /**
     * An accepted joiner is a member and a removed one is not, though its log is still copied.
     */
    @Test
    void anAcceptedJoinerIsAMemberAndARemovedOneIsNot() throws Exception {
        service.share(Optional.empty());
        service.requestJoin(joiner.nodeId());
        service.answer(joiner.nodeId(), true);
        assertTrue(service.isMember(joiner.nodeId()));
        assertTrue(service.isMember(owner.nodeId()));

        service.remove(joiner.nodeId());

        assertFalse(service.isMember(joiner.nodeId()));
        assertTrue(membership().logCopied(joiner.nodeId()));
    }

    /**
     * Before sharing nobody is a member, not even the owner.
     */
    @Test
    void aProjectNotSharedHasNoMembers() throws Exception {
        assertFalse(service.isMember(owner.nodeId()));
        assertFalse(service.isMember(joiner.nodeId()));
    }

    /**
     * A computer that is not a member cannot write a join request.
     */
    @Test
    void aComputerThatIsNotAMemberWritesNoRequest() throws Exception {
        service.share(Optional.empty());
        var stranger = new MembershipService(new PredictionEventStore(root, project), joiner);

        assertThrows(IOException.class, () -> stranger.requestJoin(NodeIdentity.generate().nodeId()));

        assertEquals(0, membership().requests().size());
    }

    /**
     * Migrating an owner accepts each member once, skips the owner itself and does nothing on a repeat.
     */
    @Test
    void migratingAnOwnerAcceptsEachMemberOnceAndSkipsItself() throws Exception {
        Set<String> members = Set.of(joiner.nodeId(), owner.nodeId());

        service.migrateOwner(members);
        service.migrateOwner(members);

        assertEquals(Set.of(owner.nodeId(), joiner.nodeId()), membership().members());
        assertEquals(1, membership().requests().size());
        assertEquals(1, membership().revision());
    }

    /**
     * A join request for someone who is already a member writes nothing and does not fail.
     */
    @Test
    void aJoinRequestForAMemberAlreadyWritesNothingAndIsNotAnError() throws Exception {
        service.share(Optional.empty());
        service.requestJoin(joiner.nodeId());
        service.answer(joiner.nodeId(), true);
        long head = new PredictionEventStore(root, project).logHeads().get(PredictionEventStore.OWN_LOG);

        service.requestJoin(joiner.nodeId());

        assertEquals(head, new PredictionEventStore(root, project).logHeads().get(PredictionEventStore.OWN_LOG));
    }

    /**
     * A computer with a dialed record cannot share, fails with the joined-another code and writes nothing.
     */
    @Test
    void aComputerWithADialLineNeverNamesItselfTheOwner() throws Exception {
        ReplicationPeers.rememberDialed(root, NodeIdentity.generate().nodeId(), INVITATION);
        long head = new PredictionEventStore(root, project).logHeads().getOrDefault(PredictionEventStore.OWN_LOG, 0L);

        assertEquals(JOINED_ANOTHER, assertThrows(IOException.class, () -> service.share(Optional.empty())).getMessage());

        assertFalse(membership().shared());
        assertEquals(head, new PredictionEventStore(root, project).logHeads().getOrDefault(PredictionEventStore.OWN_LOG, 0L));
    }

    /**
     * A computer holding a copy of another log cannot share and fails with the joined-another code.
     */
    @Test
    void aComputerHoldingACopyOfAnotherLogNeverNamesItselfTheOwner() throws Exception {
        var withCopy = new MembershipService(storeHoldingACopyOfAnotherLog(), owner);

        assertEquals(JOINED_ANOTHER, assertThrows(IOException.class, () -> withCopy.share(Optional.empty())).getMessage());

        assertFalse(membership().shared());
    }

    /**
     * A step-5 leader file lets the computer share even with copied logs and a dialed record.
     */
    @Test
    void aStepFiveOwnerFileSharesEvenWithMemberLogsCopiedAndALineDialed() throws Exception {
        ReplicationSettings.leader(Set.of(joiner.nodeId())).write(root);
        ReplicationPeers.rememberDialed(root, NodeIdentity.generate().nodeId(), INVITATION);
        var migrating = new MembershipService(storeHoldingACopyOfAnotherLog(), owner);

        assertTrue(migrating.share(Optional.empty()));

        assertEquals(owner.nodeId(), membership().owner().orElseThrow());
    }

    /**
     * A step-5 member file does not let the computer share.
     */
    @Test
    void aStepFiveMemberFileDoesNotShare() throws Exception {
        ReplicationSettings.member(NodeIdentity.generate().nodeId()).write(root);
        ReplicationPeers.rememberDialed(root, NodeIdentity.generate().nodeId(), INVITATION);

        assertEquals(JOINED_ANOTHER, assertThrows(IOException.class,
                () -> new MembershipService(new PredictionEventStore(root, project), owner).share(Optional.empty())).getMessage());
    }

    // endregion

    // region Helpers

    /**
     * Reads the membership projection from a freshly opened store.
     */
    private MembershipProjection membership() throws Exception {
        return new PredictionEventStore(root, project).membershipProjection();
    }

    /**
     * Builds a store that holds a copy of another computer's log.
     */
    private PredictionEventStore storeHoldingACopyOfAnotherLog() throws Exception {
        var other = NodeIdentity.generate();
        var otherStore = new PredictionEventStore(root.resolve("other"), project);
        var intentId = UUID.randomUUID();
        new WorkIntentService(otherStore, other).announce(new WorkIntent(intentId, project, "agt-other", "codex", UUID.randomUUID(),
                "Build a board", "CRUD", "base", List.of(ResourceSelector.pathExact("src/o.py")), 1, UUID.randomUUID(),
                WorkIntent.defaultAuthorityLineage(intentId), WorkIntent.Status.ANNOUNCED, WorkIntent.Role.PRODUCER, List.of()));
        var mine = new PredictionEventStore(root, project);
        mine.placeCopies(other.nodeId(), otherStore.entriesAfter(PredictionEventStore.OWN_LOG, 0, 100, Integer.MAX_VALUE));
        assertTrue(mine.logHeads().containsKey(other.nodeId()));
        return mine;
    }

    // endregion
}
