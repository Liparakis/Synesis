package org.synesis.coordination.persistence;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.synesis.coordination.exception.CoordinationNullException;

/**
 * How a process of a shared project reaches its computer's coordination server: an HTTP POST to the loopback
 * address the server wrote to {@code replication.endpoint} in the coordination folder when it started.
 *
 * <p>Only the coordination server holds the Link sessions, so a process that needs the connected computers, to
 * have a claim checked (ADR-0098 step 4), asks through it. A missing, stale or non-loopback endpoint is "nothing
 * sent", a {@link java.net.ConnectException}: no computer is connected. The file is never trusted to name a host that
 * is not loopback.</p>
 */
public final class LoopbackExchange implements ReplicationExchange {

    /**
     * Name of the file the coordination server writes in the coordination folder.
     */
    public static final String ENDPOINT_FILE = "replication.endpoint";

    /**
     * How long a connection to the loopback server may take; on loopback a refusal is immediate.
     */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);

    /**
     * How long a replication request waits: it waits for one Link exchange, which gives up after five seconds.
     */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(12);

    /**
     * How long a code request waits: the server's ten-minute bound for moving code, with a margin for the answer.
     */
    private static final Duration CODE_REQUEST_TIMEOUT = Duration.ofMinutes(11);

    /**
     * The route of replication requests.
     */
    private static final String REPLICATION_ROUTE = "/replication";

    /**
     * The route of code requests.
     */
    private static final String CODE_ROUTE = "/code";

    /**
     * The status with which the server says it has nothing attached to forward to.
     */
    private static final int NOTHING_ATTACHED = 503;

    /**
     * Holds the one shared client, created on first use.
     */
    private static final class Client {

        /**
         * The client every exchange of this process uses.
         */
        private static final HttpClient INSTANCE = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    }

    /**
     * The coordination folder that holds {@value #ENDPOINT_FILE}.
     */
    private final Path root;

    /**
     * The route requests are posted to.
     */
    private final String route;

    /**
     * How long a request waits for its answer.
     */
    private final Duration timeout;

    /**
     * Binds the exchange to one coordination folder, for replication requests.
     *
     * @param root the folder holding {@code events}
     */
    public LoopbackExchange(Path root) {
        this(root, REPLICATION_ROUTE, REQUEST_TIMEOUT);
    }

    /**
     * Binds an exchange to one folder and route.
     *
     * @param root    the folder holding {@code events}
     * @param route   the route requests are posted to
     * @param timeout how long a request waits for its answer
     */
    private LoopbackExchange(Path root, String route, Duration timeout) {
        this.root = CoordinationNullException.requireNonNull(root, "root");
        this.route = route;
        this.timeout = timeout;
    }

    /**
     * Binds an exchange to one coordination folder, for code requests: the {@code /code} route, waiting up to
     * eleven minutes for the answer.
     *
     * @param root the folder holding {@code events}
     * @return the exchange
     */
    public static LoopbackExchange forCode(Path root) {
        return new LoopbackExchange(root, CODE_ROUTE, CODE_REQUEST_TIMEOUT);
    }

    /**
     * Records where this computer's coordination server listens, so that processes opening the project's log can
     * reach it.
     *
     * @param root    the folder holding {@code events}
     * @param address the server's loopback address
     * @throws IOException when the file cannot be written
     */
    public static void recordEndpoint(Path root, InetSocketAddress address) throws IOException {
        String host = address.getAddress().getHostAddress();
        Files.writeString(root.resolve(ENDPOINT_FILE),
                (host.contains(":") ? "[" + host + "]" : host) + ":" + address.getPort() + "\n",
                StandardCharsets.UTF_8);
    }

    /**
     * Tells whether the coordination server of this folder answers on the address it recorded. A file left by a server
     * that stopped without removing it names an address nobody listens on, so the file alone does not say.
     *
     * @return the server's loopback address as a URI when a connection to it is accepted, otherwise empty
     */
    public java.util.Optional<URI> runningServer() {
        try {
            URI endpoint = endpoint();
            try (java.net.Socket socket = new java.net.Socket()) {
                socket.connect(new InetSocketAddress(InetAddress.getByName(endpoint.getHost().replace("[", "").replace("]", "")), endpoint.getPort()), (int) CONNECT_TIMEOUT.toMillis());
                return java.util.Optional.of(endpoint);
            }
        } catch (IOException | RuntimeException notRunning) {
            return java.util.Optional.empty();
        }
    }

    /**
     * Posts one request to the server this folder names and returns its answer.
     *
     * @param request the encoded request
     * @return the encoded answer
     * @throws ConnectException when no server is running, the endpoint is not loopback, or the server has nothing
     *                          attached to forward to: nothing was sent
     * @throws IOException      when the server answers with another failure or the wait is interrupted
     */
    @Override
    public byte[] exchange(byte[] request) throws IOException {
        URI endpoint = endpoint();
        HttpRequest post = HttpRequest.newBuilder(endpoint.resolve(route)).timeout(timeout)
                .header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofByteArray(request)).build();
        HttpResponse<byte[]> response;
        try {
            response = Client.INSTANCE.send(post, HttpResponse.BodyHandlers.ofByteArray());
        } catch (HttpConnectTimeoutException notConnected) {
            throw new ConnectException(notConnected.getMessage());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted waiting for the coordination server", interrupted);
        }
        if (response.statusCode() == NOTHING_ATTACHED) {
            // The server has no relay attached: nothing was forwarded.
            throw new ConnectException("coordination server has no " + (CODE_ROUTE.equals(route) ? "code exchange" : "leader link"));
        }
        if (response.statusCode() != 200) {
            throw new IOException("coordination server answered " + response.statusCode());
        }
        return response.body();
    }

    /**
     * Reads the endpoint the server recorded. Only {@code 127.0.0.1} and {@code [::1]} are accepted, so a file
     * written by anyone else can never send a request off this computer.
     *
     * @return the server's base URI
     * @throws ConnectException when the file is missing, malformed, or names a host that is not loopback
     */
    private URI endpoint() throws IOException {
        String text;
        try {
            text = Files.readString(root.resolve(ENDPOINT_FILE), StandardCharsets.UTF_8).trim();
        } catch (IOException missing) {
            throw new ConnectException("no coordination server is running for this project");
        }
        int colon = text.lastIndexOf(':');
        try {
            String host = text.substring(0, colon);
            int port = Integer.parseInt(text.substring(colon + 1));
            if (port < 1 || port > 65_535 || !(host.equals("127.0.0.1") || host.equals("[::1]"))
                    || !InetAddress.getByName(host.replace("[", "").replace("]", "")).isLoopbackAddress()) {
                throw new ConnectException("coordination endpoint is not loopback");
            }
            return URI.create("http://" + host + ":" + port + "/");
        } catch (RuntimeException malformed) {
            throw new ConnectException("coordination endpoint is malformed");
        }
    }
}
