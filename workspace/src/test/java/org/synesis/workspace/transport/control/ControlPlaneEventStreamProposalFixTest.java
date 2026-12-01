package org.synesis.workspace.transport.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.coordination.application.CoordinationService;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.coordination.transport.http.CoordinationHttpServer;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.link.onboarding.Onboarding;
import org.synesis.workspace.application.project.ProjectIdentity;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.provider.ProviderApplicationService;
import org.synesis.workspace.doctor.DoctorService;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.transport.control.network.NetworkSnapshot;

/**
 * Proves that an open {@code /events} stream ends when the browser session that opened it is replaced.
 */
class ControlPlaneEventStreamProposalFixTest {

    // region Constants

    /**
     * How long the replaced session's stream may take to end: several passes of its polling loop.
     */
    private static final long END_SECONDS = 5;

    // endregion

    // region Fields

    /**
     * The test's folder.
     */
    @TempDir
    private Path temp;

    /**
     * The client every request goes through.
     */
    private final HttpClient client = HttpClient.newHttpClient();

    // endregion

    // region Tests

    /**
     * A stream opened by one session stops once a newer session replaces it, as every other request of that session
     * already does.
     *
     * @throws Exception when the control plane cannot be served
     */
    @Test
    @Timeout(20)
    void aStreamEndsWhenItsSessionIsReplaced() throws Exception {
        var projectId = UUID.randomUUID();
        var createdAt = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        var root = temp.resolve("project");
        var synesis = root.resolve(".synesis");
        var profile = Files.createDirectories(synesis.resolve("local/profile"));
        var location = new ProjectLocation(root, synesis, root.resolve("project.json"), profile, projectId, createdAt);
        var signer = NodeIdentity.generate();
        var coordination = new CoordinationService(new PredictionEventStore(location.coordinationDirectory(), projectId), signer);
        var eventHub = new ControlPlaneEventHub();
        var linkOwner = new LinkRuntimeOwner(new Onboarding(profile, eventHub::publish), signer, null, eventHub::publish, new ProjectIdentity(projectId, createdAt));
        var readModel = new ControlPlaneReadModel(location, coordination, new ProviderApplicationService(), new DoctorService(), NetworkSnapshot::empty, null, temp.resolve("state"));
        var handler = new ControlPlaneHttpHandler(readModel, coordination, linkOwner, eventHub, ControlPlaneHttpHandler.SelectionGateway.UNAVAILABLE, null);
        var server = new CoordinationHttpServer(coordination, new InetSocketAddress("127.0.0.1", 0), null, handler, null);
        server.start();
        try {
            var base = URI.create("http://127.0.0.1:" + server.address().getPort());
            var first = sessionToken(base, handler.bootstrapToken());
            var stream = client.send(HttpRequest.newBuilder(base.resolve("/api/v1/events")).header(ControlPlaneHttpHandler.SESSION_HEADER, first).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, stream.statusCode());
            try (var reader = new BufferedReader(new InputStreamReader(stream.body(), StandardCharsets.UTF_8))) {
                assertEquals("event: snapshot", reader.readLine());
                var end = CompletableFuture.supplyAsync(() -> drain(reader));

                sessionToken(base, newBootstrap(base, handler.runtimeCommandToken()));

                assertNull(end.get(END_SECONDS, TimeUnit.SECONDS), "the replaced session's stream stayed open");
            }
        } finally {
            handler.close();
            server.close();
        }
    }

    // endregion

    // region Helpers

    /**
     * Redeems a bootstrap token for a session.
     *
     * @param base      the control plane
     * @param bootstrap the bootstrap token
     * @return the session token
     * @throws Exception when the request fails
     */
    private String sessionToken(URI base, String bootstrap) throws Exception {
        var response = client.send(json(base, "/api/v1/session").POST(HttpRequest.BodyPublishers.ofString(ProviderJson.write(Map.of("bootstrapToken", bootstrap)))).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(201, response.statusCode(), response.body());
        return (String) ((Map<?, ?>) ProviderJson.parse(response.body())).get("sessionToken");
    }

    /**
     * Has the runtime owner mint a fresh bootstrap token, as reopening the page does.
     *
     * @param base    the control plane
     * @param runtime the runtime command token
     * @return the bootstrap token
     * @throws Exception when the request fails
     */
    private String newBootstrap(URI base, String runtime) throws Exception {
        var response = client.send(json(base, "/api/v1/commands/bootstrap").header(ControlPlaneHttpHandler.RUNTIME_COMMAND_HEADER, runtime).POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(201, response.statusCode(), response.body());
        return (String) ((Map<?, ?>) ProviderJson.parse(response.body())).get("bootstrapToken");
    }

    /**
     * Starts a JSON request.
     *
     * @param base the control plane
     * @param path the route
     * @return the request builder
     */
    private static HttpRequest.Builder json(URI base, String path) {
        return HttpRequest.newBuilder(base.resolve(path)).header("Content-Type", "application/json; charset=utf-8");
    }

    /**
     * Reads the stream until it ends.
     *
     * @param reader the stream
     * @return {@code null} once the stream has ended
     */
    private static String drain(BufferedReader reader) {
        try {
            while (reader.readLine() != null) {
                // Keepalives and events before the end are not what this test checks
            }
            return null;
        } catch (IOException closed) {
            return null;
        }
    }

    // endregion
}
