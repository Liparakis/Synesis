package org.synesis.workspace.transport.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.link.identity.IdentityBootstrap;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.link.onboarding.Onboarding;
import org.synesis.link.session.PeerSession;

import org.synesis.workspace.application.project.ProjectIdentity;

/**
 * A node that authenticates through the invitation a computer hosts, and is not a member, is held until that
 * computer's person decides (ADR-0098, "Joining, revised"): it has a session and is served nothing.
 */
@Timeout(120)
class LinkRuntimeOwnerJoinRequestsTest {

    // region Fields

    /**
     * The directory that holds the link state of the host and the joiner.
     */
    @TempDir
    Path temp;

    /**
     * The identity of the project that both owners belong to.
     */
    private final ProjectIdentity project = new ProjectIdentity(UUID.randomUUID(), Instant.now().truncatedTo(ChronoUnit.MILLIS));

    /**
     * The node ids that the host's rule treats as members.
     */
    private final Set<String> members = ConcurrentHashMap.newKeySet();

    /**
     * The node ids of members that the host served a session to.
     */
    private final List<String> served = new CopyOnWriteArrayList<>();

    /**
     * The port and node id of every card that the host reported to its memory.
     */
    private final List<String> remembered = new CopyOnWriteArrayList<>();

    // endregion

    // region Tests

    /**
     * Proves that a joiner no member list names is held as a join request and served nothing until it is accepted,
     * after which it is a member.
     */
    @Test
    void aJoinerThatNoMemberListNamesIsHeldAndServedNothingUntilAccepted() throws Exception {
        NodeIdentity hostNode = identity(temp.resolve("host"));
        NodeIdentity joinerNode = identity(temp.resolve("joiner"));
        try (LinkRuntimeOwner host = host(hostNode, (node, url) -> members.add(node));
                LinkRuntimeOwner joiner = joiner(joinerNode)) {
            connect(host, joiner, hostNode);

            await(() -> host.joinRequests().size() == 1);
            ControlPlaneLinkOperations.JoinRequest request = host.joinRequests().getFirst();
            assertEquals(joinerNode.nodeId(), request.nodeId());
            assertTrue(request.expiresAt().isAfter(request.requestedAt()));
            assertTrue(host.get().sessions().stream().anyMatch(session -> session.remoteNodeId().equals(joinerNode.nodeId())), "authenticated and identity-checked, so it has a session");
            assertEquals(List.of(), served, "but nothing was served");
            assertEquals(List.of(), remembered, "and nothing is recorded for a restart");

            host.acceptJoin(joinerNode.nodeId());

            assertEquals(List.of(), host.joinRequests());
            assertTrue(members.contains(joinerNode.nodeId()));
            assertEquals(List.of(joinerNode.nodeId()), served, "the live session is served from now on");
            assertEquals(1, remembered.size());
            assertTrue(remembered.getFirst().endsWith(":" + joinerNode.nodeId()));
        }
    }

    /**
     * Proves that declining closes the session and the joiner never becomes a member.
     */
    @Test
    void decliningClosesTheSessionAndTheJoinerIsNeverAMember() throws Exception {
        NodeIdentity hostNode = identity(temp.resolve("host"));
        NodeIdentity joinerNode = identity(temp.resolve("joiner"));
        try (LinkRuntimeOwner host = host(hostNode, (node, url) -> members.add(node));
                LinkRuntimeOwner joiner = joiner(joinerNode)) {
            connect(host, joiner, hostNode);
            await(() -> host.joinRequests().size() == 1);

            host.declineJoin(joinerNode.nodeId());

            assertEquals(List.of(), host.joinRequests());
            assertFalse(members.contains(joinerNode.nodeId()));
            await(() -> host.get().sessions().stream().noneMatch(session -> session.remoteNodeId().equals(joinerNode.nodeId())));
            assertEquals(List.of(), served);
            assertEquals(List.of(), remembered);
            assertEquals("JOIN_REQUEST_UNKNOWN", assertThrows(ControlPlaneLinkOperations.JoinRequestException.class, () -> host.acceptJoin(joinerNode.nodeId())).code());
        }
    }

    /**
     * Proves that when the member list cannot be saved the request stays pending.
     */
    @Test
    void aMemberListThatCannotBeSavedLeavesTheRequestPending() throws Exception {
        NodeIdentity hostNode = identity(temp.resolve("host"));
        NodeIdentity joinerNode = identity(temp.resolve("joiner"));
        try (LinkRuntimeOwner host = host(hostNode, (node, url) -> {
            throw new IOException("disk full");
        });
                LinkRuntimeOwner joiner = joiner(joinerNode)) {
            connect(host, joiner, hostNode);
            await(() -> host.joinRequests().size() == 1);

            assertEquals("MEMBER_NOT_SAVED", assertThrows(ControlPlaneLinkOperations.JoinRequestException.class, () -> host.acceptJoin(joinerNode.nodeId())).code());

            assertEquals(1, host.joinRequests().size());
            assertEquals(List.of(), served);
            assertFalse(members.contains(joinerNode.nodeId()));
        }
    }

    /**
     * Proves that a session that ends before the decision leaves the request, and that accepting it still makes the
     * joiner a member.
     */
    @Test
    void aSessionThatEndsBeforeTheDecisionLeavesTheRequestAndAcceptingStillMakesAMember() throws Exception {
        NodeIdentity hostNode = identity(temp.resolve("host"));
        NodeIdentity joinerNode = identity(temp.resolve("joiner"));
        try (LinkRuntimeOwner host = host(hostNode, (node, url) -> members.add(node));
                LinkRuntimeOwner joiner = joiner(joinerNode)) {
            connect(host, joiner, hostNode);
            await(() -> host.joinRequests().size() == 1);
            joiner.get().sessions().forEach(session -> session.closeGracefully(org.synesis.link.session.SessionCloseReason.LOCAL_REQUEST));
            await(() -> host.get().sessions().isEmpty());

            assertEquals(1, host.joinRequests().size());
            host.acceptJoin(joinerNode.nodeId());

            assertTrue(members.contains(joinerNode.nodeId()), "it is served when it dials again");
            assertEquals(List.of(), served, "there was no live session to serve now");
            assertEquals(List.of(), host.joinRequests());
        }
    }

    /**
     * Proves that an owner that holds no join requests admits as before and has nothing to decide.
     */
    @Test
    void anOwnerThatHoldsNoRequestsAdmitsAsBeforeAndDecidesNothing() throws Exception {
        NodeIdentity hostNode = identity(temp.resolve("host"));
        NodeIdentity joinerNode = identity(temp.resolve("joiner"));
        try (LinkRuntimeOwner host = host(hostNode, null);
                LinkRuntimeOwner joiner = joiner(joinerNode)) {
            connect(host, joiner, hostNode);

            assertEquals(List.of(), host.joinRequests());
            assertEquals("JOIN_REQUEST_UNKNOWN", assertThrows(ControlPlaneLinkOperations.JoinRequestException.class, () -> host.acceptJoin(joinerNode.nodeId())).code());
        }
    }

    /**
     * Proves that accepting hands the admission the URL that the project link carried, and none for a plain
     * invitation.
     */
    @Test
    void acceptingHandsTheAdmissionTheUrlTheProjectLinkCarriedAndNoneForAPlainInvitation() throws Exception {
        NodeIdentity hostNode = identity(temp.resolve("host"));
        NodeIdentity joinerNode = identity(temp.resolve("joiner"));
        List<String> urls = new CopyOnWriteArrayList<>();
        try (LinkRuntimeOwner host = host(hostNode, (node, url) -> urls.add(String.valueOf(url)));
                LinkRuntimeOwner joiner = joiner(joinerNode)) {
            String connection = host.createInvitation(null, false).invitationLink();
            String projectLink = host.projectInvitationLink(connection, project.projectId(), project.createdAt(), "https://example.test/org/project.git");
            joiner.importInvitation(org.synesis.link.protocol.ProjectInvitation.fromShareLink(projectLink).invitation().shareLink()).connect();
            await(() -> host.joinRequests().size() == 1);

            host.acceptJoin(joinerNode.nodeId());

            assertEquals(List.of("https://example.test/org/project.git"), urls, "the remote of the link that brought the joiner, not whatever is configured later");
        }
        urls.clear();
        try (LinkRuntimeOwner host = host(hostNode, (node, url) -> urls.add(String.valueOf(url)));
                LinkRuntimeOwner joiner = joiner(joinerNode)) {
            connect(host, joiner, hostNode);
            await(() -> host.joinRequests().size() == 1);

            host.acceptJoin(joinerNode.nodeId());

            assertEquals(List.of("null"), urls);
        }
    }

    /**
     * Proves that holding a joiner asks the admission to record the request once, and accepting asks nothing more.
     */
    @Test
    void holdingAJoinerAsksTheAdmissionToRecordTheRequestOnceAndAcceptingAsksNothingMore() throws Exception {
        NodeIdentity hostNode = identity(temp.resolve("host"));
        NodeIdentity joinerNode = identity(temp.resolve("joiner"));
        var admission = new RecordingAdmission();
        try (LinkRuntimeOwner host = host(hostNode, admission);
                LinkRuntimeOwner joiner = joiner(joinerNode)) {
            connect(host, joiner, hostNode);
            await(() -> host.joinRequests().size() == 1);

            assertEquals(List.of("requested:" + joinerNode.nodeId()), admission.calls);

            host.acceptJoin(joinerNode.nodeId());

            assertEquals(List.of("requested:" + joinerNode.nodeId(), "admit:" + joinerNode.nodeId()), admission.calls);
        }
    }

    /**
     * Proves that a request that cannot be recorded still holds the joiner for the decision.
     */
    @Test
    void aRequestThatCannotBeRecordedStillHoldsTheJoinerForTheDecision() throws Exception {
        NodeIdentity hostNode = identity(temp.resolve("host"));
        NodeIdentity joinerNode = identity(temp.resolve("joiner"));
        var admission = new RecordingAdmission();
        admission.failRequested = true;
        try (LinkRuntimeOwner host = host(hostNode, admission);
                LinkRuntimeOwner joiner = joiner(joinerNode)) {
            connect(host, joiner, hostNode);
            await(() -> host.joinRequests().size() == 1);

            assertEquals(joinerNode.nodeId(), host.joinRequests().getFirst().nodeId());
            assertEquals(List.of(), served);
        }
    }

    /**
     * Proves that declining asks the admission to record the answer before the session is closed.
     */
    @Test
    void decliningAsksTheAdmissionToRecordTheAnswerBeforeTheSessionIsClosed() throws Exception {
        NodeIdentity hostNode = identity(temp.resolve("host"));
        NodeIdentity joinerNode = identity(temp.resolve("joiner"));
        var admission = new RecordingAdmission();
        try (LinkRuntimeOwner host = host(hostNode, admission);
                LinkRuntimeOwner joiner = joiner(joinerNode)) {
            connect(host, joiner, hostNode);
            await(() -> host.joinRequests().size() == 1);

            host.declineJoin(joinerNode.nodeId());

            assertEquals(List.of("requested:" + joinerNode.nodeId(), "declined:" + joinerNode.nodeId()), admission.calls);
            assertEquals(List.of(), host.joinRequests());
            await(() -> host.get().sessions().stream().noneMatch(session -> session.remoteNodeId().equals(joinerNode.nodeId())));
        }
    }

    /**
     * Proves that a decline that cannot be recorded leaves the request pending and the session open.
     */
    @Test
    void aDeclineThatCannotBeRecordedLeavesTheRequestPendingAndTheSessionOpen() throws Exception {
        NodeIdentity hostNode = identity(temp.resolve("host"));
        NodeIdentity joinerNode = identity(temp.resolve("joiner"));
        var admission = new RecordingAdmission();
        admission.failDeclined = true;
        try (LinkRuntimeOwner host = host(hostNode, admission);
                LinkRuntimeOwner joiner = joiner(joinerNode)) {
            connect(host, joiner, hostNode);
            await(() -> host.joinRequests().size() == 1);

            assertEquals("DECLINE_NOT_SAVED", assertThrows(ControlPlaneLinkOperations.JoinRequestException.class, () -> host.declineJoin(joinerNode.nodeId())).code());

            assertEquals(1, host.joinRequests().size());
            assertTrue(host.get().sessions().stream().anyMatch(session -> session.remoteNodeId().equals(joinerNode.nodeId())), "the session is not closed on a decline that was not saved");
            host.acceptJoin(joinerNode.nodeId());
            assertEquals(List.of(), host.joinRequests());
        }
    }

    /**
     * Proves that an admission that implements only the admit call is not asked to record anything else.
     */
    @Test
    void anAdmissionThatImplementsOnlyAdmitIsNotAskedToRecordAnythingElse() throws Exception {
        NodeIdentity hostNode = identity(temp.resolve("host"));
        NodeIdentity joinerNode = identity(temp.resolve("joiner"));
        try (LinkRuntimeOwner host = host(hostNode, (node, url) -> members.add(node));
                LinkRuntimeOwner joiner = joiner(joinerNode)) {
            connect(host, joiner, hostNode);
            await(() -> host.joinRequests().size() == 1);

            host.declineJoin(joinerNode.nodeId());

            assertEquals(List.of(), host.joinRequests());
        }
    }

    // endregion

    // region Helpers

    /**
     * Loads or creates the node identity stored under {@code profile}.
     */
    private static NodeIdentity identity(Path profile) throws Exception {
        return new IdentityBootstrap(profile.resolve("link")).loadOrCreate().identity();
    }

    /**
     * Polls for up to thirty seconds until {@code condition} holds and then asserts it.
     */
    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(25);
        }
        assertTrue(condition.getAsBoolean(), "condition not reached");
    }

    /**
     * Builds the host owner: its rule names {@link #members}, it records the members it serves and its cards, and it
     * reports requests to {@code admission}.
     */
    private LinkRuntimeOwner host(NodeIdentity node, LinkRuntimeOwner.MemberAdmission admission) {
        return new LinkRuntimeOwner(new Onboarding(temp.resolve("host/link"), ignored -> {
        }), node, ignored -> {
        }, project, (remote, payload) -> CompletableFuture.completedFuture(new byte[0]), session -> {
            if (members.contains(session.remoteNodeId())) {
                served.add(session.remoteNodeId());
            }
        }, members::contains, line -> {
        }, new LinkRuntimeOwner.PeerMemory() {
            @Override
            public void dialed(String hostNodeId, String invitationLink) {
            }

            @Override
            public void hosted(int port, String nodeId) {
                remembered.add(port + ":" + nodeId);
            }
        }, admission);
    }

    /**
     * Builds a joiner owner that belongs to the same project and needs no member rule.
     */
    private LinkRuntimeOwner joiner(NodeIdentity node) {
        return new LinkRuntimeOwner(new Onboarding(temp.resolve("joiner/link"), ignored -> {
        }), node, null, ignored -> {
        }, project);
    }

    /**
     * Has {@code joiner} import the host's invitation and waits until its session with the host exists.
     */
    private static void connect(LinkRuntimeOwner host, LinkRuntimeOwner joiner, NodeIdentity hostNode) throws Exception {
        joiner.importInvitation(host.createInvitation(null, false).invitationLink()).connect();
        await(() -> joiner.get().sessions().stream().anyMatch(session -> session.remoteNodeId().equals(hostNode.nodeId())));
    }

    // endregion

    // region Types

    /** An admission that records which of the three calls it received, and can be made to fail on one. */
    private static final class RecordingAdmission implements LinkRuntimeOwner.MemberAdmission {

        /**
         * The calls this admission received, as {@code name:nodeId}, in order.
         */
        final List<String> calls = new CopyOnWriteArrayList<>();

        /**
         * Makes the next request recording fail.
         */
        volatile boolean failRequested;

        /**
         * Makes the next decline recording fail.
         */
        volatile boolean failDeclined;

        /**
         * Records that a node was admitted.
         */
        @Override
        public void admit(String nodeId, String codeRemoteUrl) {
            calls.add("admit:" + nodeId);
        }

        /**
         * Records that a node was held as a request, failing when {@link #failRequested} is set.
         */
        @Override
        public void requested(String nodeId) throws IOException {
            calls.add("requested:" + nodeId);
            if (failRequested) {
                throw new IOException("log unavailable");
            }
        }

        /**
         * Records that a node was declined, failing when {@link #failDeclined} is set.
         */
        @Override
        public void declined(String nodeId) throws IOException {
            calls.add("declined:" + nodeId);
            if (failDeclined) {
                throw new IOException("only the owner declines");
            }
        }
    }

    // endregion
}
