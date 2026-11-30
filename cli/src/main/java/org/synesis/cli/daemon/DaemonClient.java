package org.synesis.cli.daemon;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.synesis.workspace.infrastructure.json.ProviderJson;

/**
 * Client used by CLI launchers to attach to the per-user installation daemon.
 *
 * <p>The client trusts only a daemon of its own build: every answer names the daemon's build, and an answer from
 * another build is refused with {@link DaemonBuildMismatchException} rather than used, because that daemon would start
 * project runtimes of the other build.</p>
 */
public final class DaemonClient {

    // region Constants

    /**
     * How long connecting to the daemon may take.
     */
    private static final int CONNECT_TIMEOUT_MILLIS = 750;

    /**
     * How long an answer may take once connected.
     */
    private static final int READ_TIMEOUT_MILLIS = 30_000;

    /**
     * How long a daemon this client started has to publish its endpoint.
     */
    private static final Duration START_TIMEOUT = Duration.ofSeconds(10);

    /**
     * How long to wait between looks for a starting daemon's endpoint.
     */
    private static final long START_POLL_MILLIS = 50L;

    /**
     * The largest answer accepted, in UTF-8 bytes.
     */
    private static final int MAX_RESPONSE_BYTES = 32 * 1024;

    // endregion

    // region Constructors

    /**
     * Not instantiable.
     */
    private DaemonClient() {
    }

    // endregion

    // region Public methods

    /**
     * Ensures the daemon is running and sends one bounded operation.
     *
     * @param operationName operation name to send
     * @param project       project path, when required
     * @param uri           deep-link URI, when required
     * @param openBrowser   whether the daemon may open the browser
     * @return daemon response
     * @throws IOException when startup or IPC fails
     */
    public static Map<String, Object> request(String operationName, Path project, String uri, boolean openBrowser) throws IOException {
        Objects.requireNonNull(operationName, "operationName");
        DaemonProtocol.Operation operation;
        try {
            operation = DaemonProtocol.Operation.valueOf(operationName);
        } catch (IllegalArgumentException failure) {
            throw new IOException("daemon operation is unsupported", failure);
        }

        var endpoint = connectExisting();
        if (endpoint == null) {
            endpoint = startDaemon();
        }

        var request = request(endpoint, operation);
        request.put("openBrowser", openBrowser);
        if (project != null) {
            request.put("project", project.toAbsolutePath().normalize().toString());
        }

        if (uri != null) {
            request.put("uri", uri);
        }

        return exchange(endpoint, request);
    }

    /**
     * Stops a project's runtime when a daemon is already running and holds one. A daemon is never started for this.
     *
     * @param project project directory
     * @return whether a runtime was stopped; it starts again, with the project's current settings, when next needed
     * @throws IOException when the daemon answers with an error
     */
    public static boolean stopProjectRuntime(Path project) throws IOException {
        Objects.requireNonNull(project, "project");
        var endpoint = connectExisting();
        if (endpoint == null) {
            return false;
        }

        var request = request(endpoint, DaemonProtocol.Operation.STOP_PROJECT_RUNTIME);
        request.put("project", project.toAbsolutePath().normalize().toString());
        return "STOPPED".equals(exchange(endpoint, request).get("state"));
    }

    /**
     * Asks whether a daemon that is already running holds a runtime for the project. A daemon is never started for this.
     *
     * @param project project directory
     * @return {@code false} when no daemon runs, it holds none for the project, or it cannot be asked (a daemon of another build is not asked)
     */
    public static boolean holdsProjectRuntime(Path project) {
        Objects.requireNonNull(project, "project");
        try {
            var endpoint = DaemonEndpoint.read();
            // The status answer is the daemon's liveness check too, so it is asked once
            var status = exchange(endpoint, request(endpoint, DaemonProtocol.Operation.STATUS));
            return status.get("projects") instanceof List<?> projects && projects.contains(project.toAbsolutePath().normalize().toString());
        } catch (IOException failure) {
            return false;
        }
    }

    /**
     * Reads one pending selection through an already running daemon.
     *
     * @param selectionId pending selection identifier
     * @return safe selection projection
     * @throws IOException when the daemon is unavailable or rejects the request
     */
    public static Map<String, Object> describeSelection(UUID selectionId) throws IOException {
        return selectionRequest(DaemonProtocol.Operation.GET_SELECTION, selectionId, null);
    }

    /**
     * Claims one pending selection through an already running daemon.
     *
     * @param selectionId pending selection identifier
     * @param projectId   selected project identifier
     * @return daemon routing result
     * @throws IOException when the daemon is unavailable or rejects the request
     */
    public static Map<String, Object> selectProject(UUID selectionId, UUID projectId) throws IOException {
        return selectionRequest(DaemonProtocol.Operation.SELECT_PROJECT, selectionId, projectId);
    }

    // endregion

    // region Package helpers

    /**
     * Refuses an answer from a daemon of another build. A daemon that names no build (one older than this check) is another build.
     *
     * @param reply     the daemon's answer
     * @param daemonPid the daemon's process, named in the refusal
     * @throws DaemonBuildMismatchException when the answer names another build or none
     */
    static void requireSameBuild(Map<String, Object> reply, long daemonPid) throws DaemonBuildMismatchException {
        var own = BuildInfo.identity();
        if (!own.equals(reply.get("build"))) {
            throw new DaemonBuildMismatchException(reply.get("build") instanceof String named ? named : null, own, daemonPid);
        }
    }

    // endregion

    // region Helpers

    /**
     * Sends a selection request, returning a refusal as an answer rather than an exception.
     */
    private static Map<String, Object> selectionRequest(DaemonProtocol.Operation operation, UUID selectionId, UUID projectId) throws IOException {
        Objects.requireNonNull(selectionId, "selectionId");
        var endpoint = DaemonEndpoint.read();
        var request = request(endpoint, operation);
        request.put("selectionId", selectionId.toString());
        if (projectId != null) {
            request.put("projectId", projectId.toString());
        }

        return exchangeAllowError(endpoint, request);
    }

    /**
     * Starts a daemon and waits for it to answer.
     */
    private static DaemonEndpoint.Record startDaemon() throws IOException {
        var builder = CliChildJvm.builder(false, List.of("daemon", "--foreground"));
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.start();
        var deadline = System.nanoTime() + START_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            var endpoint = connectExisting();
            if (endpoint != null) {
                return endpoint;
            }

            try {
                Thread.sleep(START_POLL_MILLIS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("daemon startup interrupted", interrupted);
            }
        }

        throw new IOException("daemon_not_ready");
    }

    /**
     * Returns the endpoint of a daemon that answers its status, or {@code null} when none does.
     *
     * @throws DaemonBuildMismatchException when the daemon that answers is another build
     */
    private static DaemonEndpoint.Record connectExisting() throws DaemonBuildMismatchException {
        try {
            var endpoint = DaemonEndpoint.read();
            exchange(endpoint, request(endpoint, DaemonProtocol.Operation.STATUS));
            return endpoint;
        } catch (DaemonBuildMismatchException otherBuild) {
            throw otherBuild;
        } catch (IOException failure) {
            return null;
        }
    }

    /**
     * Starts a request with the endpoint's token and the operation.
     */
    private static Map<String, Object> request(DaemonEndpoint.Record endpoint, DaemonProtocol.Operation operation) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("token", endpoint.token());
        request.put("operation", operation.name());
        return request;
    }

    /**
     * Sends one request and fails on a refusal.
     */
    private static Map<String, Object> exchange(DaemonEndpoint.Record endpoint, Map<String, Object> values) throws IOException {
        var answer = exchangeAllowError(endpoint, values);
        if (Boolean.FALSE.equals(answer.get("ok"))) {
            throw new IOException(String.valueOf(answer.getOrDefault("error", "daemon request failed")));
        }

        return answer;
    }

    /**
     * Sends one request line and reads one answer line from a daemon of this build.
     */
    private static Map<String, Object> exchangeAllowError(DaemonEndpoint.Record endpoint, Map<String, Object> values) throws IOException {
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), endpoint.port()), CONNECT_TIMEOUT_MILLIS);
            socket.setSoTimeout(READ_TIMEOUT_MILLIS);
            try (var writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
                    var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
                writer.write(DaemonProtocol.writeRequest(values));
                writer.newLine();
                writer.flush();
                var response = reader.readLine();
                if (response == null || response.getBytes(StandardCharsets.UTF_8).length > MAX_RESPONSE_BYTES) {
                    throw new IOException("daemon response is missing or oversized");
                }

                if (!(ProviderJson.parse(response) instanceof Map<?, ?> map)) {
                    throw new IOException("daemon response is malformed");
                }

                @SuppressWarnings("unchecked") var typed = (Map<String, Object>) map;
                requireSameBuild(typed, endpoint.pid());
                return Map.copyOf(typed);
            }
        } catch (SocketTimeoutException failure) {
            throw new IOException("daemon_timeout", failure);
        } catch (RuntimeException failure) {
            throw new IOException("daemon response is malformed", failure);
        }
    }

    // endregion
}
