package org.synesis.coordination.transport.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.synesis.coordination.application.CoordinationService;
import org.synesis.coordination.domain.command.CoordinationCommand;
import org.synesis.coordination.exception.CoordinationArgumentException;
import org.synesis.coordination.exception.CoordinationNullException;
import org.synesis.coordination.persistence.ReplicationExchange;
import org.synesis.coordination.persistence.ReplicationMessage;

/**
 * Loopback HTTP adapter of one coordinator: signed commands, the server-sent event stream, and the requests this
 * computer's processes relay to its replication and code exchanges.
 *
 * <p>The listener binds only a loopback address, so every caller is a process of this computer. A command is
 * trusted for its signature, never for reaching this port; every request body is read against a fixed bound before
 * anything decodes it, and every request is answered with a status, so a refused command never surfaces to its
 * sender as a dropped connection.</p>
 */
public final class CoordinationHttpServer implements AutoCloseable {

    // region Constants

    /**
     * Largest signed command body: a 64 KiB event payload is the most a command can carry.
     */
    private static final int MAX_COMMAND_BYTES = 64 * 1024;

    /**
     * Largest code request body; a code request names a project and a commit, never code.
     */
    private static final int MAX_CODE_REQUEST_BYTES = 1024;

    /**
     * Connections the listener queues before the executor takes them.
     */
    private static final int BACKLOG = 16;

    /**
     * Name of the threads that answer requests.
     */
    private static final String THREAD_NAME = "synesis-coordination-http";

    /**
     * Content type of command answers and relayed answers.
     */
    private static final String OCTET_STREAM = "application/octet-stream";

    /**
     * Content type of the event stream.
     */
    private static final String EVENT_STREAM = "text/event-stream; charset=utf-8";

    /**
     * Cache policy of the event stream, whose content is never the same twice.
     */
    private static final String NO_CACHE = "no-cache";

    /**
     * The response length that tells the exchange a body of unknown length follows, streamed until it closes.
     */
    private static final long STREAMED = 0;

    /**
     * An empty response body.
     */
    private static final byte[] NO_BODY = new byte[0];

    /**
     * Query parameter holding the exclusive event cursor.
     */
    private static final String AFTER = "after";

    /**
     * Query parameter that, when {@code true}, ends the stream once the queued events are sent.
     */
    private static final String ONCE = "once";

    /**
     * Body of the answer to an event request whose query cannot be read.
     */
    private static final byte[] INVALID_CURSOR = "invalid cursor".getBytes(StandardCharsets.UTF_8);

    // region Fields

    /**
     * The coordinator that judges commands and owns the event log.
     */
    private final CoordinationService service;

    /**
     * The JDK listener bound to the loopback address.
     */
    private final HttpServer server;

    /**
     * The threads that answer requests; an event stream holds one for as long as it is open.
     */
    private final ExecutorService executor;

    /**
     * Where this computer's processes send proposals and pulls for a leader, or null when this computer has none.
     */
    private volatile ReplicationExchange relay;

    /**
     * Where this computer's processes ask for code of a shared project, or null when this computer has no peers.
     */
    private volatile ReplicationExchange code;

    // region Constructors

    /**
     * Creates a loopback-only server.
     *
     * @param service coordination service
     * @param address local bind address; only loopback addresses are accepted
     * @throws IOException when the listener cannot be created
     */
    public CoordinationHttpServer(CoordinationService service, InetSocketAddress address) throws IOException {
        this(service, address, null);
    }

    /**
     * Creates the coordination listener with an optional Codex-only lifecycle route. The handler is injected by the
     * production owner, so no provider abstraction lives in this coordination module.
     *
     * @param service               coordination service
     * @param address               local loopback address
     * @param codexLifecycleHandler retained Codex handler, or {@code null}
     * @throws IOException when the listener cannot be created
     */
    public CoordinationHttpServer(CoordinationService service, InetSocketAddress address, HttpHandler codexLifecycleHandler) throws IOException {
        this(service, address, codexLifecycleHandler, null);
    }

    /**
     * Creates the loopback coordination listener with optional lifecycle and versioned local-control handlers.
     *
     * @param service               coordination service
     * @param address               local loopback address
     * @param codexLifecycleHandler retained Codex handler, or {@code null}
     * @param controlPlaneHandler   local control-plane handler, or {@code null}
     * @throws IOException when the listener cannot be created
     */
    public CoordinationHttpServer(CoordinationService service, InetSocketAddress address, HttpHandler codexLifecycleHandler, HttpHandler controlPlaneHandler)
            throws IOException {
        this(service, address, codexLifecycleHandler, controlPlaneHandler, null);
    }

    /**
     * Creates the loopback coordination listener with optional lifecycle, versioned local-control, and packaged web UI
     * handlers.
     *
     * @param service               coordination service
     * @param address               local loopback address
     * @param codexLifecycleHandler retained Codex handler, or {@code null}
     * @param controlPlaneHandler   local control-plane handler, or {@code null}
     * @param webUiHandler          packaged static UI handler, or {@code null}
     * @throws IOException                   when the listener cannot be created
     * @throws CoordinationArgumentException when {@code address} is not a loopback address
     */
    public CoordinationHttpServer(CoordinationService service,
            InetSocketAddress address,
            HttpHandler codexLifecycleHandler,
            HttpHandler controlPlaneHandler,
            HttpHandler webUiHandler) throws IOException {
        this.service = CoordinationNullException.requireNonNull(service, "service");
        CoordinationNullException.requireNonNull(address, "address");
        var host = address.getAddress();
        if (host == null || !host.isLoopbackAddress()) {
            throw new CoordinationArgumentException("loopback address required");
        }

        this.server = HttpServer.create(address, BACKLOG);
        this.executor = Executors.newCachedThreadPool(runnable -> {
            var thread = new Thread(runnable, THREAD_NAME);
            thread.setDaemon(true);
            return thread;
        });
        server.setExecutor(executor);
        server.createContext("/command", this::command);
        server.createContext("/events", this::events);
        // The field is read per request, so a relay set or removed later takes effect at once
        server.createContext("/replication", exchange -> forward(exchange, relay, ReplicationMessage.MAX_BYTES));
        server.createContext("/code", exchange -> forward(exchange, code, MAX_CODE_REQUEST_BYTES));
        if (codexLifecycleHandler != null) {
            server.createContext("/codex-lifecycle/v1", codexLifecycleHandler);
        }
        if (controlPlaneHandler != null) {
            server.createContext("/api/v1", controlPlaneHandler);
        }
        if (webUiHandler != null) {
            server.createContext("/", webUiHandler);
        }
    }

    // region Public methods

    /**
     * Sets, or with null removes, where this computer's processes relay proposals and pulls for the project's
     * leader. Only a member computer's coordination server has one.
     *
     * @param exchange the relay, or null
     */
    public void relay(ReplicationExchange exchange) {
        this.relay = exchange;
    }

    /**
     * Sets, or with null removes, what answers this computer's processes when they ask for code of a shared project
     * (ADR-0098 step 3): the coordination server moves it over Link and answers once it is here.
     *
     * @param exchange the answerer, or null
     */
    public void code(ReplicationExchange exchange) {
        this.code = exchange;
    }

    /**
     * Starts listening for commands and event streams.
     */
    public void start() {
        server.start();
    }

    /**
     * Returns the bound address, including an ephemeral port when requested.
     *
     * @return bound address
     */
    public InetSocketAddress address() {
        return server.getAddress();
    }

    /**
     * Stops the server and releases its executor.
     */
    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    // region Routes

    /**
     * Decodes and submits one signed coordination command, answering 200 with the resulting event, 413 for a body
     * over {@link #MAX_COMMAND_BYTES}, and 400 with the reason for a command that is malformed or refused.
     *
     * @param exchange current HTTP exchange
     * @throws IOException when the answer cannot be written
     */
    private void command(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            send(exchange, 405, NO_BODY);
            return;
        }

        var body = readBounded(exchange, MAX_COMMAND_BYTES);
        if (body.isEmpty()) {
            send(exchange, 413, NO_BODY);
            return;
        }

        byte[] event;
        try {
            event = service.submit(CoordinationCommand.decode(body.get())).encoded();
        } catch (GeneralSecurityException | IOException | IllegalArgumentException | IllegalStateException refused) {
            // A refusal of the log is an IOException as well; its sender needs the reason, not a dropped connection
            var reason = Objects.requireNonNullElse(refused.getMessage(), refused.getClass().getSimpleName());
            send(exchange, 400, reason.getBytes(StandardCharsets.UTF_8));
            return;
        }

        send(exchange, 200, event);
    }

    /**
     * Streams durable events after the requested cursor, answering 400 for a cursor that is not a number. A stream
     * ends after the queued events when {@code once=true}, and always when its subscriber queue overflowed.
     *
     * @param exchange current HTTP exchange
     * @throws IOException when the stream cannot be written
     */
    private void events(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            send(exchange, 405, NO_BODY);
            return;
        }

        var uri = exchange.getRequestURI();
        long after;
        boolean once;
        try {
            after = cursor(uri);
            once = Boolean.parseBoolean(queryParam(uri, ONCE));
        } catch (IllegalArgumentException malformed) {
            send(exchange, 400, INVALID_CURSOR);
            return;
        }

        exchange.getResponseHeaders().set("Content-Type", EVENT_STREAM);
        exchange.getResponseHeaders().set("Cache-Control", NO_CACHE);
        exchange.sendResponseHeaders(200, STREAMED);
        try (exchange; var subscription = service.subscribe(after); var output = exchange.getResponseBody()) {
            while (!Thread.currentThread().isInterrupted()) {
                if (subscription.overflowed()) {
                    output.write(EventFrames.REFRESH_REQUIRED);
                    output.flush();
                    return;
                }

                var event = once ? subscription.poll() : subscription.take();
                if (event == null) {
                    output.write(EventFrames.EMPTY);
                    output.flush();
                    return;
                }

                output.write(EventFrames.encode(event));
                output.flush();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Hands one request of a local process to {@code current} and returns its answer: a replication request relayed
     * to the leader, or a code request. Answers 503 when there is no {@code current}, which tells the caller that
     * nothing was sent, 413 for a body over {@code maxBytes}, and 502 when {@code current} lost the request.
     *
     * @param exchange current HTTP exchange
     * @param current  the exchange that answers, or null
     * @param maxBytes largest accepted request body
     * @throws IOException when the request body cannot be read or the answer cannot be written
     */
    private static void forward(HttpExchange exchange, ReplicationExchange current, int maxBytes) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            send(exchange, 405, NO_BODY);
            return;
        }

        if (current == null) {
            send(exchange, 503, NO_BODY);
            return;
        }

        var body = readBounded(exchange, maxBytes);
        if (body.isEmpty()) {
            send(exchange, 413, NO_BODY);
            return;
        }

        byte[] answer;
        try {
            answer = current.exchange(body.get());
        } catch (IOException lost) {
            send(exchange, 502, NO_BODY);
            return;
        }

        send(exchange, 200, answer);
    }

    // region Request and response helpers

    /**
     * Reads the request body, stopping as soon as it passes {@code limit}, so a caller cannot make the server buffer
     * more than the bound whatever length it declares.
     *
     * @param exchange current HTTP exchange
     * @param limit    largest accepted body in bytes
     * @return the body, or empty when it is larger than {@code limit}
     * @throws IOException when the body cannot be read
     */
    private static Optional<byte[]> readBounded(HttpExchange exchange, int limit) throws IOException {
        try (InputStream input = exchange.getRequestBody()) {
            var body = new ByteArrayOutputStream();
            var buffer = new byte[8192];
            for (var read = input.read(buffer); read >= 0; read = input.read(buffer)) {
                if (body.size() + read > limit) {
                    return Optional.empty();
                }

                body.write(buffer, 0, read);
            }
            return Optional.of(body.toByteArray());
        }
    }

    /**
     * Writes a status, the octet-stream content type and a body, and completes the exchange.
     *
     * @param exchange current HTTP exchange
     * @param status   HTTP status
     * @param body     response body, possibly empty
     * @throws IOException when the answer cannot be written
     */
    private static void send(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", OCTET_STREAM);
        exchange.sendResponseHeaders(status, body.length);
        try (var output = exchange.getResponseBody()) {
            output.write(body);
        }
    }

    /**
     * Parses the exclusive event cursor, which defaults to the start of the log.
     *
     * @param uri request URI
     * @return the cursor
     * @throws IllegalArgumentException when the query is not percent-decodable or the cursor is not a number
     */
    private static long cursor(URI uri) {
        var after = queryParam(uri, AFTER);
        return after == null ? 0L : Long.parseLong(after);
    }

    /**
     * Returns the decoded value of the first {@code key=value} pair of the query.
     *
     * @param uri request URI
     * @param key parameter name
     * @return the value, or {@code null} when the query does not name {@code key}
     * @throws IllegalArgumentException when a name or value is not percent-decodable
     */
    private static String queryParam(URI uri, String key) {
        var query = uri.getRawQuery();
        if (query == null) {
            return null;
        }

        for (var part : query.split("&")) {
            var pair = part.split("=", 2);
            if (pair.length == 2 && URLDecoder.decode(pair[0], StandardCharsets.UTF_8).equals(key)) {
                return URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
            }
        }
        return null;
    }

}
