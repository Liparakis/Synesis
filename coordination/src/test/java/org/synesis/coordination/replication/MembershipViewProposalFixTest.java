package org.synesis.coordination.replication;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.application.MembershipService;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.link.identity.NodeIdentity;

/**
 * Proves the membership view reads the sharing flag and the members as one state of the projection.
 */
final class MembershipViewProposalFixTest {

    /**
     * The members come with the flag that makes them count: none before sharing, the owner and those accepted after.
     *
     * @param root a fresh coordination folder
     * @throws Exception when the log cannot be written
     */
    @Test
    void sharedMembersAreEmptyBeforeSharingAndTheMembersAfter(@TempDir Path root) throws Exception {
        var project = UUID.randomUUID();
        var self = NodeIdentity.generate();
        var other = NodeIdentity.generate();
        var store = new PredictionEventStore(root, project);
        var service = new MembershipService(store, self);

        assertEquals(Optional.empty(), store.membershipProjection().sharedMembers());

        service.share(Optional.empty());
        service.requestJoin(other.nodeId());
        service.answer(other.nodeId(), true);
        store.catchUp();

        assertEquals(Optional.of(Set.of(self.nodeId(), other.nodeId())), store.membershipProjection().sharedMembers());
        assertEquals(Set.of(other.nodeId()), new MembershipView(root, project, self.nodeId()).others());
    }
}
