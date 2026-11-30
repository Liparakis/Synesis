package org.synesis.workspace.lifecycle.codex;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.synesis.workspace.lifecycle.codex.protocol.LifecycleControlRequestEnvelope;
import org.synesis.workspace.lifecycle.codex.protocol.LifecycleControlResponse;

/**
 * Bounded signed HTTP adapter for the Codex-only loopback lifecycle route.
 *
 * <p>Request bodies are read incrementally and rejected above 64 KiB before
 * JSON parsing or signature verification. WAIT is delegated to the host, which registers its waiter
 * under the lifecycle lock and waits outside it with bounded per-binding and per-host capacity. A
 * disconnected client cannot block protocol reading or lifecycle transitions. The adapter is
 * thread-safe.
 *
 * @since 1.0
 */
final class CodexLifecycleHttpAdapter implements HttpHandler {

    // region Constants

    /**
     * Maximum raw lifecycle-control body bytes.
     */
    public static final int MAX_REQUEST_BYTES = 64 * 1024;

    // region Fields

    /**
     * Lifecycle owner each request is handed to.
     */
    private final ProjectRuntimeHost host;

    /**
     * Requests refused for size.
     */
    private final AtomicLong oversizedRequests = new AtomicLong();

    // region Constructors

    /**
     * Creates an adapter bound to the retained production lifecycle owner.
     *
     * @param host retained production lifecycle owner
     */
    CodexLifecycleHttpAdapter(ProjectRuntimeHost host) {
        this.host = Objects.requireNonNull(host, "host");
    }

    // region Methods

    /**
     * Reads a request body, failing as soon as it passes the bound.
     *
     * @param input request body
     * @return body bytes
     * @throws IOException {@code lifecycle_control_request_oversized}
     */
    private static byte[] readBounded(InputStream input) throws IOException {
        try (input) {
            var output = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (output.size() + read > MAX_REQUEST_BYTES) {
                    throw new IOException("lifecycle_control_request_oversized");
                }
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        }
    }

    /**
     * Writes a response, replaced by an overflow failure when it is too large.
     *
     * @param output   response body
     * @param response response
     * @throws IOException if writing fails
     */
    private static void writeResponse(OutputStream output, LifecycleControlResponse response) throws IOException {
        byte[] encoded = response.encoded();
        if (encoded.length > LifecycleControlResponse.MAX_RESPONSE_BYTES) {
            encoded = new LifecycleControlResponse(false, "lifecycle_response_overflow", "FAILED", 0L, null, null, Map.of()).encoded();
        }
        output.write(encoded);
        output.flush();
    }

    /**
     * Sends a complete JSON response.
     *
     * @param exchange exchange
     * @param status   HTTP status
     * @param body     body
     * @throws IOException if sending fails
     */
    private static void send(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, body.length);
        try (var output = exchange.getResponseBody()) {
            output.write(body);
        }
    }

    /**
     * Maps a failure to an HTTP status by its code.
     *
     * @param failure failure
     * @return 413, 401, 409 or 400
     */
    private static int diagnosticStatus(Exception failure) {
        String message = String.valueOf(failure.getMessage());
        return message.contains("oversized") ? 413 : message.contains("signature") || message.contains("owner") ? 401 : message.contains("conflict") ? 409 : 400;
    }

    /**
     * Bounds a failure's message to 1024 characters.
     *
     * @param failure failure
     * @return diagnostic
     */
    private static String diagnostic(Exception failure) {
        String message = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
        return message.length() > 1_024 ? message.substring(0, 1_024) : message;
    }

    /**
     * Handles one loopback POST request.
     *
     * @param exchange HTTP exchange
     * @throws IOException when response writing fails
     */
    @Override
    public void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, new byte[0]);
                return;
            }
            byte[] body;
            try {
                body = readBounded(exchange.getRequestBody());
            } catch (IOException failure) {
                if (String.valueOf(failure.getMessage()).contains("oversized")) {
                    oversizedRequests.incrementAndGet();
                    send(exchange, 413, new LifecycleControlResponse(false, "lifecycle_control_request_oversized", "FAILED", 0L, null, null, Map.of("maxBytes", MAX_REQUEST_BYTES)).encoded());
                    return;
                }
                throw failure;
            }
            LifecycleControlResponse response;
            int status = 200;
            try {
                LifecycleControlRequestEnvelope.SignedEnvelope signed = LifecycleControlRequestEnvelope.SignedEnvelope.decode(body);
                if (signed.request().operation() == LifecycleControlRequestEnvelope.Operation.WAIT) {
                    handleWait(exchange, signed);
                    return;
                }
                response = host.handle(signed);
                if (!response.success()) {
                    status = 409;
                }
            } catch (Exception failure) {
                status = diagnosticStatus(failure);
                response = new LifecycleControlResponse(false, diagnostic(failure), "FAILED", 0L, null, null, java.util.Map.of());
            }
            byte[] encoded = response.encoded();
            if (encoded.length > LifecycleControlResponse.MAX_RESPONSE_BYTES) {
                status = 500;
                encoded = new LifecycleControlResponse(false, "lifecycle_response_overflow", "FAILED", 0L, null, null, java.util.Map.of()).encoded();
            }
            send(exchange, status, encoded);
        }
    }

    /**
     * Returns the number of lifecycle-control bodies rejected before parsing.
     *
     * @return bounded oversized-body count
     */
    long oversizedRequestCount() {
        return oversizedRequests.get();
    }

    /**
     * Answers a wait request on a streamed response, writing a space every quarter second so the connection stays open
     * until the result or the caller's deadline.
     *
     * @param exchange exchange
     * @param signed   verified wait request
     * @throws IOException if the caller disconnected
     */
    private void handleWait(HttpExchange exchange, LifecycleControlRequestEnvelope.SignedEnvelope signed) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(200, 0);
        try (var output = exchange.getResponseBody()) {
            FutureTask<LifecycleControlResponse> result = new FutureTask<>(() -> host.handle(signed));
            Thread waitThread = new Thread(result, "synesis-codex-http-wait-bridge");
            waitThread.setDaemon(true);
            waitThread.start();
            byte[] heartbeat = new byte[]{' '};
            long nextHeartbeat = System.nanoTime();
            try {
                while (!result.isDone()) {
                    long remaining = signed.request().callerDeadlineEpochMillis() - System.currentTimeMillis();
                    if (remaining <= 0) {
                        break;
                    }
                    long waitMillis = Math.min(250L, remaining);
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(waitMillis));
                    if (Thread.interrupted()) {
                        result.cancel(true);
                        waitThread.interrupt();
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (!result.isDone() && System.nanoTime() >= nextHeartbeat) {
                        output.write(heartbeat);
                        output.flush();
                        nextHeartbeat = System.nanoTime() + 250_000_000L;
                    }
                }
                if (!result.isDone()) {
                    result.cancel(true);
                    waitThread.interrupt();
                    writeResponse(output, new LifecycleControlResponse(false, "lifecycle_wait_deadline_expired", "FAILED", 0L, null, null, Map.of()));
                    return;
                }
                LifecycleControlResponse response;
                try {
                    response = result.get();
                } catch (InterruptedException interrupted) {
                    result.cancel(true);
                    waitThread.interrupt();
                    Thread.currentThread().interrupt();
                    return;
                } catch (ExecutionException failure) {
                    response = new LifecycleControlResponse(false, diagnostic(failure), "FAILED", 0L, null, null, Map.of());
                } catch (CancellationException cancelled) {
                    response = new LifecycleControlResponse(false, "lifecycle_wait_cancelled", "FAILED", 0L, null, null, Map.of());
                }
                writeResponse(output, response);
            } catch (IOException disconnected) {
                result.cancel(true);
                waitThread.interrupt();
                throw disconnected;
            }
        }
    }
}
