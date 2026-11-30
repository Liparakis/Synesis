package org.synesis.cli.daemon;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.transport.control.ControlPlaneHttpHandler;

/**
 * The daemon's handle on one project runtime it started as a child process.
 *
 * <p>The runtime is ready once it prints its ready line, which names its endpoint and command token; it is reachable
 * while the process lives and its health route answers. Commands to it carry the command token, which never leaves this
 * handle except to a local client the daemon has authenticated.</p>
 */
final class ProcessRuntimeHandle implements DaemonServer.RuntimeHandle {

    // region Constants

    /**
     * How long a new runtime has to print its ready line.
     */
    private static final Duration RUNTIME_START_TIMEOUT = Duration.ofSeconds(20);

    /**
     * How long a stopping runtime has at each step, first to exit and then to be killed.
     */
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(2);

    /**
     * How long a health check may take to connect.
     */
    private static final int HEALTH_CONNECT_MILLIS = 500;

    /**
     * How long a health check may wait for the answer.
     */
    private static final int HEALTH_READ_MILLIS = 1_000;

    /**
     * How long a command may take to connect.
     */
    private static final Duration COMMAND_CONNECT_TIMEOUT = Duration.ofMillis(750);

    /**
     * How long a command may take in all.
     */
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(15);

    /**
     * The runtime's health route.
     */
    private static final String HEALTH_ROUTE = "/api/v1/health";

    /**
     * The command that issues a one-time UI bootstrap token.
     */
    private static final String BOOTSTRAP_ROUTE = "/api/v1/commands/bootstrap";

    /**
     * The command that hands the runtime a deep link.
     */
    private static final String DEEP_LINK_ROUTE = "/api/v1/commands/deep-link";

    /**
     * The status of a successfully issued bootstrap token.
     */
    private static final int CREATED = 201;

    /**
     * One client for every command, because each client holds a selector thread until it is collected.
     */
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(COMMAND_CONNECT_TIMEOUT).build();

    // endregion

    // region Fields

    /**
     * The runtime's process.
     */
    private final Process process;

    /**
     * The runtime's endpoint, without a trailing slash.
     */
    private final URI endpoint;

    /**
     * The secret that authenticates commands to the runtime.
     */
    private final String commandToken;

    // endregion

    // region Constructors

    /**
     * Creates a handle on a runtime that printed its ready line.
     */
    private ProcessRuntimeHandle(Process process, URI endpoint, String commandToken) {
        this.process = process;
        this.endpoint = normalizeEndpoint(endpoint);
        this.commandToken = commandToken;
    }

    // endregion

    // region Process

    /**
     * Returns the runtime's command line for one project.
     *
     * <p>Nothing here reads the runtime's standard error. Left a pipe, it fills (a few kilobytes on Windows) and the
     * runtime's next warning blocks its logging thread for good: in the PC + VM run of 2026-10-18 that was the log
     * exchange, which then never pulled the other computer's log again while the session still showed connected. The
     * runtime's warnings go wherever this daemon's own go.</p>
     *
     * @param project the project folder
     * @return the process builder, not yet started
     */
    static ProcessBuilder command(Path project) {
        return CliChildJvm.builder(true, List.of("coordination", "serve", "--project", project.toString(), "--port", "0", "--parent-pid", Long.toString(ProcessHandle.current().pid())))
                .redirectError(ProcessBuilder.Redirect.INHERIT);
    }

    /**
     * Starts a project's runtime and waits for its ready line; a runtime that is not ready in time is killed.
     *
     * @param project the project folder
     * @return the handle on the ready runtime
     * @throws IOException when the runtime cannot start or is not ready in time
     */
    static DaemonServer.RuntimeHandle start(Path project) throws IOException {
        var process = command(project).start();
        try {
            var ready = waitForReady(process);
            Thread.ofPlatform().name("synesis-project-runtime-output").daemon().start(() -> drain(process.getInputStream()));
            return new ProcessRuntimeHandle(process, ready.endpoint(), ready.commandToken());
        } catch (IOException failure) {
            process.destroyForcibly();
            try {
                process.waitFor(STOP_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                failure.addSuppressed(interrupted);
            }

            throw failure;
        }
    }

    /**
     * Stops the runtime: asks it to exit, then kills it if it has not exited in time.
     */
    @Override
    public void close() {
        if (!process.isAlive()) {
            return;
        }

        process.destroy();
        try {
            if (!process.waitFor(STOP_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                process.waitFor(STOP_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException interrupted) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    // endregion

    // region Runtime handle

    /**
     * Reports whether the process lives and its health route answers.
     *
     * @return whether the runtime is reachable
     */
    @Override
    public boolean reachable() {
        return process.isAlive() && runtimeReachable(endpoint);
    }

    /**
     * Asks the runtime for a fresh one-time bootstrap token. The runtime outlives every browser tab, so a link built
     * from an earlier token would be spent or expired.
     *
     * @return the UI address with the token in its fragment
     * @throws IOException when the runtime does not issue one
     */
    @Override
    public URI uiUri() throws IOException {
        var response = command(BOOTSTRAP_ROUTE, Map.of());
        if (response.statusCode() != CREATED || !(body(response).get("bootstrapToken") instanceof String bootstrap)) {
            throw new IOException("runtime_bootstrap_unavailable");
        }

        return URI.create(endpoint + "/#bootstrap=" + URLEncoder.encode(bootstrap, StandardCharsets.UTF_8));
    }

    /**
     * Hands a deep link to the runtime.
     *
     * @param uri the exact incoming link
     * @return the runtime's answer with {@code ok}, or a refusal naming the runtime's error code
     * @throws IOException when the runtime cannot be asked or answers malformed
     */
    @Override
    public Map<String, Object> dispatchUri(String uri) throws IOException {
        var response = command(DEEP_LINK_ROUTE, Map.of("uri", uri));
        var body = body(response);
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            return Map.of("ok", false, "error", "URI_REJECTED", "authorityCode", errorCode(body));
        }

        body.put("ok", true);
        return body;
    }

    /**
     * Returns the runtime's command token.
     *
     * @return the command token
     */
    @Override
    public String commandToken() {
        return commandToken;
    }

    /**
     * Returns the runtime's endpoint.
     *
     * @return the endpoint without a trailing slash
     */
    @Override
    public URI endpoint() {
        return endpoint;
    }

    // endregion

    // region Package helpers

    /**
     * Drops the trailing slashes of an endpoint, so routes can be appended to it.
     *
     * @param endpoint the endpoint as printed
     * @return the endpoint without trailing slashes
     */
    static URI normalizeEndpoint(URI endpoint) {
        var value = Objects.requireNonNull(endpoint, "endpoint").toString();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }

        return URI.create(value);
    }

    /**
     * Reports whether a runtime's health route answers 200, without following redirects.
     *
     * @param endpoint the runtime's endpoint
     * @return whether it answered in time
     */
    static boolean runtimeReachable(URI endpoint) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) endpoint.resolve(HEALTH_ROUTE).toURL().openConnection();
            connection.setConnectTimeout(HEALTH_CONNECT_MILLIS);
            connection.setReadTimeout(HEALTH_READ_MILLIS);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("GET");
            return connection.getResponseCode() == HttpURLConnection.HTTP_OK;
        } catch (IOException failure) {
            return false;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    // endregion

    // region Helpers

    /**
     * Reads the runtime's output until its ready line, within {@link #RUNTIME_START_TIMEOUT}.
     */
    private static RuntimeReadyLine.Parsed waitForReady(Process process) throws IOException {
        // Not closed with try-with-resources, which would wait for a reader still blocked on the output
        var reader = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("synesis-project-runtime-ready").daemon().factory());
        try {
            return reader.submit(() -> readyLine(process)).get(RUNTIME_START_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException failure) {
            throw new IOException("project_runtime_start_timeout", failure);
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof IOException io) {
                throw io;
            }

            throw new IOException("project_runtime_start_failed", failure.getCause());
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IOException("project_runtime_start_interrupted", failure);
        } finally {
            reader.shutdownNow();
        }
    }

    /**
     * Reads output lines until the ready line.
     */
    private static RuntimeReadyLine.Parsed readyLine(Process process) throws IOException {
        // Not closed: the drain thread reads the rest of the same output once the runtime is ready
        var reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            if (RuntimeReadyLine.isReady(line)) {
                return RuntimeReadyLine.parse(line);
            }
        }

        throw new IOException("project_runtime_exited_before_ready");
    }

    /**
     * Discards the runtime's output until it exits, so a full pipe never blocks it.
     */
    private static void drain(InputStream input) {
        try (input) {
            input.transferTo(OutputStream.nullOutputStream());
        } catch (IOException ignored) {
            // Runtime termination closes the stream
        }
    }

    /**
     * Sends one runtime-owned command, authenticated by the command token.
     */
    private HttpResponse<String> command(String path, Map<String, Object> payload) throws IOException {
        var request = HttpRequest.newBuilder(endpoint.resolve(path))
                .timeout(COMMAND_TIMEOUT)
                .header("Content-Type", "application/json; charset=utf-8")
                .header(ControlPlaneHttpHandler.RUNTIME_COMMAND_HEADER, commandToken)
                .POST(HttpRequest.BodyPublishers.ofString(ProviderJson.write(payload)))
                .build();
        try {
            return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("runtime command interrupted", interrupted);
        }
    }

    /**
     * Parses a command's JSON object answer into a mutable map.
     */
    private static Map<String, Object> body(HttpResponse<String> response) throws IOException {
        Object parsed;
        try {
            parsed = ProviderJson.parse(response.body());
        } catch (RuntimeException malformed) {
            throw new IOException("runtime command response is malformed", malformed);
        }

        if (!(parsed instanceof Map<?, ?> raw)) {
            throw new IOException("runtime command response is malformed");
        }

        @SuppressWarnings("unchecked") var body = new LinkedHashMap<>((Map<String, Object>) raw);
        return body;
    }

    /**
     * Returns the error code of a refused command's answer.
     */
    private static String errorCode(Map<String, Object> body) {
        return body.get("error") instanceof Map<?, ?> error && error.get("code") instanceof String code ? code : "RUNTIME_COMMAND_REJECTED";
    }

    // endregion
}
