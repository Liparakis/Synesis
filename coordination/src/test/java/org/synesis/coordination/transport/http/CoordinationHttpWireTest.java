package org.synesis.coordination.transport.http;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.synesis.coordination.application.CoordinationService;
import org.synesis.coordination.domain.command.CoordinationCommand;
import org.synesis.coordination.domain.prediction.PredictionContract;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.link.identity.NodeIdentity;

/**
 * Pins the status codes, headers, and server-sent-event bytes of the coordination HTTP routes.
 */
final class CoordinationHttpWireTest {

    // region Constants

    /**
     * The route that accepts a signed command.
     */
    private static final String COMMAND_ROUTE = "/command";

    // endregion

    // region Tests

    /**
     * The routes answer wrong methods with 405, an empty stream and a submitted command with the pinned headers and
     * event frame bytes, and the client replays the same event.
     */
    @Test
    void routesKeepTheirStatusHeadersAndEventFrameBytes() throws Exception {
        var project = UUID.randomUUID();
        var prediction = UUID.randomUUID();
        var requester = NodeIdentity.generate();
        var service = new CoordinationService(
                new PredictionEventStore(Files.createTempDirectory("synesis-http-wire-"), project),
                NodeIdentity.generate());
        try (CoordinationHttpServer server = new CoordinationHttpServer(service,
                new InetSocketAddress("127.0.0.1", 0), null, null, null)) {
            server.start();
            var base = URI.create("http://127.0.0.1:" + server.address().getPort());
            var http = HttpClient.newHttpClient();

            HttpResponse<byte[]> wrongCommandMethod = http.send(HttpRequest.newBuilder(base.resolve(COMMAND_ROUTE))
                    .GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(405, wrongCommandMethod.statusCode());
            assertEquals(0, wrongCommandMethod.body().length);
            HttpResponse<byte[]> wrongEventsMethod = http.send(HttpRequest.newBuilder(base.resolve("/events"))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(405, wrongEventsMethod.statusCode());
            assertEquals(0, wrongEventsMethod.body().length);

            HttpResponse<String> empty = http.send(HttpRequest.newBuilder(base.resolve("/events?once=true"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, empty.statusCode());
            assertEquals("text/event-stream; charset=utf-8", empty.headers().firstValue("Content-Type").orElseThrow());
            assertEquals("no-cache", empty.headers().firstValue("Cache-Control").orElseThrow());
            assertEquals(": empty\n\n", empty.body());

            var command = CoordinationCommand.create(UUID.randomUUID(), project, prediction,
                    PredictionEventType.PREDICTION_CREATED, requester.nodeId(),
                    contract(project, prediction, requester.nodeId()).encoded(), requester);
            HttpResponse<byte[]> submitted = http.send(HttpRequest.newBuilder(base.resolve(COMMAND_ROUTE))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(command.encoded())).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, submitted.statusCode());
            assertEquals("application/octet-stream", submitted.headers().firstValue("Content-Type").orElseThrow());

            HttpResponse<String> replay = http.send(HttpRequest.newBuilder(base.resolve("/events?after=0&once=true"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals("id: 1\ndata: " + Base64.getEncoder().encodeToString(submitted.body())
                    + " PREDICTION_CREATED\n\n: empty\n\n", replay.body());

            var expected = PredictionEvent.decode(submitted.body());
            List<PredictionEvent> viaClient = new CoordinationHttpClient(base).replayAfter(0);
            assertEquals(1, viaClient.size());
            assertEquals(expected.eventId(), viaClient.get(0).eventId());
            assertEquals(List.of(), new CoordinationHttpClient(base).replayAfter(1));
        }
    }

    /**
     * A refused command, an oversized body and a bad cursor are answered with 400, 413 and 400 and their reasons.
     */
    @Test
    void refusedOversizedAndMalformedRequestsAreAnsweredWithAStatus() throws Exception {
        var project = UUID.randomUUID();
        var requester = NodeIdentity.generate();
        var service = new CoordinationService(new PredictionEventStore(Files.createTempDirectory("synesis-http-refusals-"), project),
                NodeIdentity.generate());
        try (CoordinationHttpServer server = new CoordinationHttpServer(service, new InetSocketAddress("127.0.0.1", 0), null, null, null)) {
            server.start();
            var base = URI.create("http://127.0.0.1:" + server.address().getPort());
            var http = HttpClient.newHttpClient();

            var unknownPrediction = CoordinationCommand.create(UUID.randomUUID(), project, UUID.randomUUID(),
                    PredictionEventType.PREDICTION_ROUTED, requester.nodeId(), new byte[0], requester);
            HttpResponse<String> refused = http.send(HttpRequest.newBuilder(base.resolve(COMMAND_ROUTE))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(unknownPrediction.encoded())).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, refused.statusCode());
            assertEquals("PREDICTION_NOT_FOUND", refused.body());

            HttpResponse<byte[]> oversized = http.send(HttpRequest.newBuilder(base.resolve(COMMAND_ROUTE))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[64 * 1024 + 1])).build(), HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(413, oversized.statusCode());

            HttpResponse<String> badCursor = http.send(HttpRequest.newBuilder(base.resolve("/events?after=nope&once=true")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, badCursor.statusCode());
            assertEquals("invalid cursor", badCursor.body());
        }
    }

    // endregion

    // region Helpers

    /**
     * Builds the prediction contract the created prediction carries.
     */
    private static PredictionContract contract(UUID project, UUID prediction, String node) {
        return new PredictionContract(prediction, project, node, "supervisor-a", "worker-a", UUID.randomUUID(),
                "workspace.prediction-status", node, "supervisor-a", List.of("workspace/**"), 0, "HEAD",
                List.of("workspace/**=absent"), 0, "purpose", "inputs", "outputs", "behavior", "errors", "none",
                "invariants", "compatible", "normal", "single-threaded", List.of("test"), 80, 20,
                1_900_000_000_000L);
    }

    // endregion
}
