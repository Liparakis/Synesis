package org.synesis.workspace.transport.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.TimeUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import org.synesis.coordination.application.CoordinationService;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.coordination.transport.http.CoordinationHttpServer;

import org.synesis.link.identity.IdentityBootstrap;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.link.onboarding.Onboarding;
import org.synesis.link.overlay.OverlayMembershipSnapshot;

import org.synesis.workspace.application.project.ProjectIdentity;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.provider.ProviderApplicationService;
import org.synesis.workspace.doctor.DoctorService;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.transport.control.network.LinkNetworkProjection;

/**
 * Drives two real control-plane HTTP servers on loopback, each with its own Link owner, through invitation and join,
 * and checks the network view they project.
 */
class LinkRuntimeOwnerControlPlaneTest {

    // region Fields

    /**
     * The directory that holds the host and joiner project folders of a test.
     */
    @TempDir
    Path temp;

    // endregion

    // region Tests

    /**
     * Proves that after an invitation and a join over HTTP both sides report a healthy network with one peer,
     * verified membership and a direct edge and route.
     */
    @Test
    @Timeout(120)
    void retainedHttpSessionsProjectVerifiedMembershipAndDirectAdjacency() throws Exception {
        var projectId = UUID.randomUUID();
        Path hostRoot = temp.resolve("host");
        Path joinRoot = temp.resolve("join");
        var createdAt = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        NodeIdentity hostIdentity = identity(hostRoot);
        NodeIdentity joinIdentity = identity(joinRoot);
        var now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        var membership = OverlayMembershipSnapshot.create(projectId,
                1,
                now.minusSeconds(1),
                now.plusSeconds(300),
                List.of(new OverlayMembershipSnapshot.Member(hostIdentity.nodeId(), OverlayMembershipSnapshot.STATUS_ACTIVE, hostIdentity.publicKeyEncoded()),
                        new OverlayMembershipSnapshot.Member(joinIdentity.nodeId(), OverlayMembershipSnapshot.STATUS_ACTIVE, joinIdentity.publicKeyEncoded())),
                hostIdentity);

        try (RuntimeFixture host = new RuntimeFixture(hostRoot, projectId, createdAt, hostIdentity, membership);
                var join = new RuntimeFixture(joinRoot, projectId, createdAt, joinIdentity, membership)) {
            Map<String, Object> hostSession = login(host);
            Map<String, Object> joinSession = login(join);
            Map<String, Object> invitation = command(host, hostSession, "invite", Map.of("expectedPeer", joinIdentity.nodeId()));
            assertTrue(((String) invitation.get("inviteUri")).startsWith("synesis://join/SLB3-"));
            assertEquals("WAITING_FOR_CONNECTION", invitation.get("state"));
            Map<String, Object> connection = command(join, joinSession, "join", Map.of("inviteUri", invitation.get("inviteUri")));
            assertEquals("CONNECTING", connection.get("state"));
            assertTrue(((String) connection.get("answerUri")).startsWith("synesis://answer/SLA3-"));

            Map<String, Object> hostNetwork = awaitPeer(host, hostSession, joinIdentity.nodeId());
            Map<String, Object> joinNetwork = awaitPeer(join, joinSession, hostIdentity.nodeId());
            assertEquals("HEALTHY", hostNetwork.get("status"));
            assertEquals("HEALTHY", joinNetwork.get("status"));
            assertEquals(1, ((List<?>) hostNetwork.get("peers")).size());
            assertEquals(1, ((List<?>) joinNetwork.get("peers")).size());
            assertOverlay(hostNetwork, hostIdentity.nodeId(), joinIdentity.nodeId());
            assertOverlay(joinNetwork, joinIdentity.nodeId(), hostIdentity.nodeId());
        }
    }

    /**
     * Proves that a membership snapshot bound to another project is refused before any session is admitted.
     */
    @Test
    void rejectsMembershipBoundToAnotherProjectBeforeSessionAdmission() throws Exception {
        Path root = temp.resolve("mismatch");
        NodeIdentity local = identity(root);
        var now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        var membership = OverlayMembershipSnapshot.create(UUID.randomUUID(),
                1,
                now.minusSeconds(1),
                now.plusSeconds(300),
                List.of(new OverlayMembershipSnapshot.Member(local.nodeId(), OverlayMembershipSnapshot.STATUS_ACTIVE, local.publicKeyEncoded())),
                local);

        assertThrows(IllegalArgumentException.class, () -> new LinkRuntimeOwner(new Onboarding(root.resolve(".synesis/local/profile/link"), ignored -> {
        }), local, membership, ignored -> {
        }, new ProjectIdentity(UUID.randomUUID(), now)));
    }

    // endregion

    // region Helpers

    /**
     * Asserts that the network view carries a current overlay of two members with a direct edge and a direct route
     * between the two nodes.
     */
    private static void assertOverlay(Map<String, Object> network, String localNodeId, String peerNodeId) {
        @SuppressWarnings("unchecked") Map<String, Object> overlay = (Map<String, Object>) network.get("overlay");
        assertEquals("CURRENT", overlay.get("status"));
        assertEquals(2, ((Number) overlay.get("memberCount")).intValue());
        @SuppressWarnings("unchecked") List<Map<String, Object>> members = (List<Map<String, Object>>) overlay.get("members");
        assertTrue(members.stream().anyMatch(member -> peerNodeId.equals(member.get("nodeId"))));
        @SuppressWarnings("unchecked") List<Map<String, Object>> directEdges = (List<Map<String, Object>>) overlay.get("directEdges");
        assertTrue(directEdges.stream().anyMatch(edge -> localNodeId.equals(edge.get("from")) && peerNodeId.equals(edge.get("to")) && "DIRECT".equals(edge.get("status"))));
        @SuppressWarnings("unchecked") List<Map<String, Object>> routes = (List<Map<String, Object>>) network.get("routes");
        assertTrue(routes.stream().anyMatch(route -> peerNodeId.equals(route.get("destinationNodeId")) && "DIRECT".equals(route.get("kind"))));
    }

    /**
     * Loads or creates the node identity stored under the project's Link profile.
     */
    private static NodeIdentity identity(Path root) throws Exception {
        return new IdentityBootstrap(root.resolve(".synesis/local/profile/link")).loadOrCreate().identity();
    }

    /**
     * Opens an HTTP session on {@code fixture} with its bootstrap token and returns the session body.
     */
    private static Map<String, Object> login(RuntimeFixture fixture) throws Exception {
        HttpResponse<String> response = fixture.client.send(json(fixture, "/api/v1/session").POST(HttpRequest.BodyPublishers.ofString(ProviderJson.write(Map.of("bootstrapToken", fixture.handler.bootstrapToken()))))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(201, response.statusCode());
        return object(response.body());
    }

    /**
     * Sends a command, asserts the success status for that command, and returns the response body.
     */
    private static Map<String, Object> command(RuntimeFixture fixture, Map<String, Object> session, String name, Map<String, Object> body) throws Exception {
        HttpResponse<String> response = fixture.client.send(commandRequest(fixture, session, name, body), HttpResponse.BodyHandlers.ofString());
        assertEquals(name.equals("invite") || name.equals("join") ? 201 : 200, response.statusCode(), response.body());
        return object(response.body());
    }

    /**
     * Builds the authenticated POST request of a command, carrying the session and CSRF tokens.
     */
    private static HttpRequest commandRequest(RuntimeFixture fixture, Map<String, Object> session, String name, Map<String, Object> body) {
        return json(fixture, "/api/v1/commands/" + name).header(ControlPlaneHttpHandler.SESSION_HEADER, (String) session.get("sessionToken")).header(ControlPlaneHttpHandler.CSRF_HEADER, (String) session.get("csrfToken"))
                .POST(HttpRequest.BodyPublishers.ofString(ProviderJson.write(body))).build();
    }

    /**
     * Reads the network view of {@code fixture} for {@code session}.
     */
    private static Map<String, Object> network(RuntimeFixture fixture, Map<String, Object> session) throws Exception {
        HttpResponse<String> response = fixture.client.send(HttpRequest.newBuilder(fixture.baseUri.resolve("/api/v1/network")).header(ControlPlaneHttpHandler.SESSION_HEADER, (String) session.get("sessionToken")).GET()
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        @SuppressWarnings("unchecked") Map<String, Object> body = (Map<String, Object>) object(response.body()).get("network");
        return body;
    }

    /**
     * Polls the network view for up to twenty seconds until it is healthy and lists {@code peerNodeId}, and returns
     * the last view seen.
     */
    private static Map<String, Object> awaitPeer(RuntimeFixture fixture, Map<String, Object> session, String peerNodeId) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        Map<String, Object> latest = network(fixture, session);
        while (System.nanoTime() < deadline) {
            @SuppressWarnings("unchecked") List<Map<String, Object>> peers = (List<Map<String, Object>>) latest.get("peers");
            if ("HEALTHY".equals(latest.get("status")) && peers.stream().anyMatch(peer -> peerNodeId.equals(peer.get("nodeId")))) {
                return latest;
            }
            Thread.sleep(100);
            latest = network(fixture, session);
        }
        return latest;
    }

    /**
     * Starts a request to {@code path} on {@code fixture} that carries a JSON content type.
     */
    private static HttpRequest.Builder json(RuntimeFixture fixture, String path) {
        return HttpRequest.newBuilder(fixture.baseUri.resolve(path)).header("Content-Type", "application/json; charset=utf-8");
    }

    /**
     * Parses {@code json} as an object.
     */
    private static Map<String, Object> object(String json) {
        @SuppressWarnings("unchecked") Map<String, Object> result = (Map<String, Object>) ProviderJson.parse(json);
        return result;
    }

    // endregion

    // region Types

    /**
     * One complete control plane of a project: its owner, read model, handler and loopback HTTP server.
     */
    private static final class RuntimeFixture implements AutoCloseable {

        /**
         * The client that calls the server.
         */
        private final HttpClient client = HttpClient.newHttpClient();

        /**
         * The handler of the control-plane HTTP routes.
         */
        private final ControlPlaneHttpHandler handler;

        /**
         * The loopback HTTP server that serves {@link #handler}.
         */
        private final CoordinationHttpServer server;

        /**
         * The Link owner of this computer.
         */
        private final LinkRuntimeOwner owner;

        /**
         * The address of the server.
         */
        private final URI baseUri;

        /**
         * Starts a complete control plane for the project under {@code root}: owner, read model, handler and server.
         */
        private RuntimeFixture(Path root, UUID projectId, Instant createdAt, NodeIdentity identity, OverlayMembershipSnapshot membership) throws Exception {
            Path synesis = root.resolve(".synesis");
            Path profile = synesis.resolve("local/profile");
            Files.createDirectories(profile);
            var location = new ProjectLocation(root, synesis, root.resolve("project.json"), profile, projectId, createdAt);
            var coordination = new CoordinationService(new PredictionEventStore(synesis.resolve("coordination"), projectId), identity);
            var eventHub = new ControlPlaneEventHub();
            var onboarding = new Onboarding(profile.resolve("link"), eventHub::publish);
            owner = new LinkRuntimeOwner(onboarding, identity, membership, eventHub::publish, new ProjectIdentity(projectId, createdAt));
            var readModel = new ControlPlaneReadModel(location, coordination, new ProviderApplicationService(), new DoctorService(), new LinkNetworkProjection(owner), null);
            handler = new ControlPlaneHttpHandler(readModel, coordination, owner, eventHub, ControlPlaneHttpHandler.SelectionGateway.UNAVAILABLE, null);
            server = new CoordinationHttpServer(coordination, new InetSocketAddress("127.0.0.1", 0), null, handler, null);
            server.start();
            baseUri = URI.create("http://127.0.0.1:" + server.address().getPort());
        }

        /**
         * Stops the handler, the server and the owner.
         */
        @Override
        public void close() {
            handler.close();
            server.close();
            owner.close();
        }
    }

    // endregion
}
