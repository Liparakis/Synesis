package org.synesis.cli.command.link;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;

import org.synesis.cli.daemon.DaemonClient;

import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.transport.control.ControlPlaneHttpHandler;

/**
 * Reaches a runtime's control plane over loopback with the runtime command token, which the installation daemon
 * hands to a local client that holds the daemon's own token.
 */
final class HttpRuntimeControl implements RuntimeControl {

    // region Constants

    /**
     * How long connecting to the runtime may take.
     */
    private static final Duration CONNECT_TIMEOUT = Duration.ofMillis(750);

    /**
     * How long one request may take.
     */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);

    // endregion

    // region Fields

    /**
     * The runtime's endpoint.
     */
    private final URI endpoint;

    /**
     * The secret that authenticates runtime-owned commands.
     */
    private final String commandToken;

    /**
     * The client of this control plane.
     */
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();

    // endregion

    // region Constructors

    /**
     * Creates a client of one runtime's control plane.
     *
     * @param endpoint the runtime's endpoint
     * @param commandToken the runtime command token
     */
    HttpRuntimeControl(URI endpoint, String commandToken) {
        this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
        this.commandToken = Objects.requireNonNull(commandToken, "commandToken");
    }

    // endregion

    // region Public methods

    /**
     * Runs one control-plane command.
     *
     * @param name command name
     * @param body JSON-compatible request body
     * @return the JSON response
     * @throws IOException when the runtime cannot be reached or answers with something that is not JSON
     * @throws Rejected    when the runtime refuses the command
     */
    @Override
    public Map<String, Object> command(String name, Map<String, Object> body) throws IOException, Rejected {
        return send(HttpRequest.newBuilder(route("commands/" + name)).header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(ProviderJson.write(body))));
    }

    /**
     * Reads one control-plane route.
     *
     * @param route route below {@code /api/v1/}
     * @return the JSON response
     * @throws IOException when the runtime cannot be reached or answers with something that is not JSON
     * @throws Rejected    when the runtime refuses the read
     */
    @Override
    public Map<String, Object> read(String route) throws IOException, Rejected {
        return send(HttpRequest.newBuilder(route(route)).GET());
    }

    // endregion

    // region Package methods

    /**
     * The runtime the installation daemon owns for a project; the daemon starts it when it is not running.
     *
     * @return the source used by the commands
     */
    static Source daemon() {
        return project -> {
            Map<String, Object> answer = DaemonClient.request("PROJECT_RUNTIME", project, null, false);
            if (!(answer.get("endpoint") instanceof String endpoint) || !(answer.get("commandToken") instanceof String token)) {
                throw new IOException("project_runtime_unavailable");
            }
            return new HttpRuntimeControl(URI.create(endpoint), token);
        };
    }

    // endregion

    // region Helpers

    /**
     * Returns a route below {@code /api/v1/}.
     */
    private URI route(String path) {
        return endpoint.resolve("/api/v1/" + path);
    }

    /**
     * Sends a request with the command token, refusing an answer that is not 2xx with its error code.
     */
    private Map<String, Object> send(HttpRequest.Builder request) throws IOException, Rejected {
        HttpResponse<String> response;
        try {
            response = client.send(request.timeout(REQUEST_TIMEOUT).header(ControlPlaneHttpHandler.RUNTIME_COMMAND_HEADER, commandToken).build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("runtime request interrupted", interrupted);
        }
        Map<String, Object> body = parse(response.body());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new Rejected(body.get("error") instanceof Map<?, ?> error && error.get("code") instanceof String code ? code : "RUNTIME_REQUEST_REJECTED");
        }
        return body;
    }

    /**
     * Parses a JSON object answer.
     */
    private static Map<String, Object> parse(String text) throws IOException {
        try {
            if (ProviderJson.parse(text) instanceof Map<?, ?> raw) {
                @SuppressWarnings("unchecked") Map<String, Object> body = (Map<String, Object>) raw;
                return body;
            }
        } catch (RuntimeException malformed) {
            throw new IOException("runtime response is malformed", malformed);
        }
        throw new IOException("runtime response is malformed");
    }

    // endregion
}
