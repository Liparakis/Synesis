package org.synesis.link.cli;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.codec.quic.InsecureQuicTokenHandler;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.handler.codec.quic.QuicSslContextBuilder;
import io.netty.handler.codec.quic.QuicStreamType;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.util.concurrent.Future;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import org.synesis.link.SynesisLink;
import org.synesis.link.candidate.Candidate;
import org.synesis.link.candidate.CandidateCancellation;
import org.synesis.link.candidate.CandidateDescriptor;
import org.synesis.link.candidate.CandidateGatherer;
import org.synesis.link.candidate.CandidateGatheringPolicy;
import org.synesis.link.candidate.CandidatePair;
import org.synesis.link.candidate.CandidatePairs;
import org.synesis.link.candidate.ConnectionPolicy;
import org.synesis.link.candidate.LocalInterfaceCandidateProvider;
import org.synesis.link.demo.DemoWorkRequest;
import org.synesis.link.identity.FileIdentityStore;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.link.protocol.HandshakeRole;
import org.synesis.link.protocol.HandshakeTranscript;
import org.synesis.link.protocol.ProtocolVersion;
import org.synesis.link.session.CandidateRacer;
import org.synesis.link.session.ConnectionAttempt;
import org.synesis.link.session.LivenessConfiguration;
import org.synesis.link.session.PeerSession;
import org.synesis.link.session.ReplayGuard;
import org.synesis.link.session.SessionAuthenticator;
import org.synesis.link.session.SessionCloseReason;
import org.synesis.link.transport.quic.NettyQuicTransport;
import org.synesis.link.transport.quic.NettySessionHandshake;

/**
 * Source-run validation CLI for the first physical Synesis Link demonstration.
 *
 * <p>This is not a production management CLI. It uses explicit identity, descriptor, and TLS-keystore files,
 * performs one bounded direct race, sends one fixed demo request, and prints only safe identifiers and statuses.
 */
public final class DemoCli {

    // region Constants

    /**
     * Event loop threads.
     */
    private static final int EVENT_LOOP_THREADS = 2;

    /**
     * Lifetime of the server's descriptor, in seconds.
     */
    private static final long DESCRIPTOR_SECONDS = 3_600;

    /**
     * Longest the server waits for the client, in seconds.
     */
    private static final long ACCEPT_SECONDS = 60;

    /**
     * Longest the server waits for the session to end, in seconds.
     */
    private static final long TERMINAL_SECONDS = 30;

    /**
     * Longest the client waits for the race, in seconds.
     */
    private static final long RACE_SECONDS = 35;

    /**
     * Longest a gathering, demo request or close is waited for, in seconds.
     */
    private static final long STEP_SECONDS = 10;

    /**
     * Most pairs the client races.
     */
    private static final int MAX_PAIRS = 8;

    /**
     * The race: one attempt at a time, each up to 20 seconds, 30 in all.
     */
    private static final ConnectionPolicy RACE_POLICY = new ConnectionPolicy(MAX_PAIRS, 1, 1, Duration.ZERO, Duration.ofSeconds(20), Duration.ofSeconds(30), 16);

    /**
     * The command-line usage.
     */
    private static final String USAGE = "identity --identity FILE | server --identity FILE --descriptor FILE --expected-client ID "
            + "--tls-keystore FILE [--tls-password-env NAME] [--port PORT] | client --identity FILE --descriptor FILE --expected-node ID";

    // endregion

    // region Constructors

    /**
     * Not instantiable: the class is a command-line entry point.
     */
    private DemoCli() {
    }

    // endregion

    // region Entry point

    /**
     * Runs {@code identity}, {@code server}, or {@code client} with explicit file arguments.
     *
     * @param arguments command-line arguments
     * @throws Exception if files, TLS, transport, or authentication fail
     */
    public static void main(String[] arguments) throws Exception {
        if (arguments.length == 1 && "--help".equals(arguments[0])) {
            System.out.println(USAGE);
            return;
        }

        var options = options(arguments);
        var mode = options.getOrDefault("mode", arguments.length == 0 ? "" : arguments[0]);
        switch (mode) {
            case "identity" -> System.out.println("NODE_ID=" + identity(required(options, "identity")).nodeId());
            case "server" -> runServer(options);
            case "client" -> runClient(options);
            default -> throw new IllegalArgumentException(USAGE);
        }
    }

    // endregion

    // region Modes

    /**
     * Listens, writes a descriptor, and serves one session until the client closes it.
     *
     * @param options parsed options
     * @throws Exception when a step fails
     */
    private static void runServer(Map<String, String> options) throws Exception {
        var identity = identity(options.get("identity"));
        var descriptorPath = Path.of(required(options, "descriptor"));
        var expectedClient = required(options, "expected-client");
        var tls = TlsMaterial.load(Path.of(required(options, "tls-keystore")), password(options));
        var group = new MultiThreadIoEventLoopGroup(EVENT_LOOP_THREADS, NioIoHandler.newFactory());
        Channel udp = null;
        try {
            var established = new CompletableFuture<PeerSession>();
            var ssl = QuicSslContextBuilder.forServer(tls.key(), null, tls.certificate()).applicationProtocols(SynesisLink.ALPN).build();
            var streams = NettySessionHandshake.serverStreamHandler(identity, expectedClient, List.of(ProtocolVersion.V1), new ReplayGuard(), established);
            udp = new Bootstrap().group(group)
                    .channel(NioDatagramChannel.class)
                    .handler(NettyQuicTransport.serverCodec(ssl, InsecureQuicTokenHandler.INSTANCE, new ChannelInboundHandlerAdapter(), streams))
                    .bind(new InetSocketAddress(Integer.parseInt(options.getOrDefault("port", "0"))))
                    .sync()
                    .channel();
            var candidates = gather("server", ((InetSocketAddress) udp.localAddress()).getPort());
            var descriptor = CandidateDescriptor.create(identity, Instant.now(), Instant.now().plusSeconds(DESCRIPTOR_SECONDS), candidates);
            Files.write(descriptorPath, descriptor.encoded());
            System.out.println("NODE_ID=" + identity.nodeId());
            System.out.println("DESCRIPTOR_READY=true");
            System.out.println("CANDIDATES=" + candidates.size());
            var session = established.get(ACCEPT_SECONDS, TimeUnit.SECONDS);
            printSession(session);
            session.terminalCompletion().toCompletableFuture().get(TERMINAL_SECONDS, TimeUnit.SECONDS);
            System.out.println("TERMINAL_REASON=" + session.closeReason());
            System.out.println("CLEANUP=true");
        } finally {
            if (udp != null) {
                udp.close().syncUninterruptibly();
            }
            group.shutdownGracefully().syncUninterruptibly();
        }
    }

    /**
     * Races to the server named by a descriptor, sends one demo request, and closes.
     *
     * @param options parsed options
     * @throws Exception when a step fails
     */
    private static void runClient(Map<String, String> options) throws Exception {
        var identity = identity(options.get("identity"));
        var descriptor = CandidateDescriptor.decode(Files.readAllBytes(Path.of(required(options, "descriptor"))));
        if (!descriptor.isValidAt(Instant.now(), CandidateDescriptor.DEFAULT_CLOCK_SKEW)) {
            throw new IllegalArgumentException("descriptor is not authentic and current");
        }

        var expected = required(options, "expected-node");
        if (!expected.equals(descriptor.nodeId())) {
            throw new IllegalArgumentException("expected identity mismatch");
        }

        var group = new MultiThreadIoEventLoopGroup(EVENT_LOOP_THREADS, NioIoHandler.newFactory());
        Channel udp = null;
        try {
            var ssl = QuicSslContextBuilder.forClient().trustManager(InsecureTrustManagerFactory.INSTANCE).applicationProtocols(SynesisLink.ALPN).build();
            udp = new Bootstrap().group(group).channel(NioDatagramChannel.class).handler(NettyQuicTransport.clientCodec(ssl)).bind(new InetSocketAddress(0)).sync().channel();
            var clientUdp = udp;
            var local = gather("client", ((InetSocketAddress) udp.localAddress()).getPort());
            var pairs = CandidatePairs.generate(local, descriptor.candidates(), MAX_PAIRS);
            System.out.println("NODE_ID=" + identity.nodeId());
            System.out.println("EXPECTED_NODE_ID=" + expected);
            System.out.println("CANDIDATES=" + local.size());
            System.out.println("COMPATIBLE_PAIRS=" + pairs.size());
            if (pairs.isEmpty()) {
                throw new IllegalStateException("no compatible direct candidate pair");
            }

            // A demonstration only: the nonces are fixed, so the transcript is not fresh across runs
            var transcript = HandshakeTranscript.create(ProtocolVersion.V1, SynesisLink.ALPN, UUID.randomUUID(), 1, 1, new byte[]{1, 2, 3, 4}, new byte[]{5, 6, 7, 8}, identity.nodeId(),
                    identity.publicKeyEncoded(), descriptor.nodeId(), descriptor.publicKeyEncoded());
            try (var racer = new CandidateRacer(RACE_POLICY)) {
                var connection = racer.race(pairs, expected, value -> attempt(identity, descriptor, transcript, clientUdp, value))
                        .completion()
                        .toCompletableFuture()
                        .get(RACE_SECONDS, TimeUnit.SECONDS);
                if (connection.session() == null) {
                    throw new IllegalStateException("direct race failed: " + connection.failureCategory());
                }

                var session = connection.session();
                printSession(session);
                System.out.println("SELECTED_PAIR=" + pairs.getFirst().identifier());
                var work = session.requestDemoWork(new DemoWorkRequest(UUID.randomUUID(), DemoWorkRequest.DESCRIBE_SESSION)).toCompletableFuture().get(STEP_SECONDS, TimeUnit.SECONDS);
                System.out.println("WORK_RESULT=" + work.status());
                session.closeGracefully(SessionCloseReason.LOCAL_REQUEST).toCompletableFuture().get(STEP_SECONDS, TimeUnit.SECONDS);
                System.out.println("TERMINAL_REASON=" + session.closeReason());
                System.out.println("CLEANUP=true");
            }
        } finally {
            if (udp != null) {
                udp.close().syncUninterruptibly();
            }
            group.shutdownGracefully().syncUninterruptibly();
        }
    }

    // endregion

    // region Private helpers

    /**
     * Creates the attempt for one pair: a QUIC dial and the initiator handshake.
     *
     * @param identity   this node's identity
     * @param descriptor the server's descriptor
     * @param transcript the handshake transcript
     * @param udp        the shared UDP channel
     * @param pair       the pair
     * @return the attempt
     */
    private static ConnectionAttempt attempt(NodeIdentity identity, CandidateDescriptor descriptor, HandshakeTranscript transcript, Channel udp, CandidatePair pair) {
        return new ConnectionAttempt() {
            /**
             * The connection, once it is up.
             */
            private volatile QuicChannel connection;

            @Override
            public CompletionStage<PeerSession> connect(CandidateCancellation cancellation) {
                var result = new CompletableFuture<PeerSession>();
                QuicChannel.newBootstrap(udp)
                        .handler(new ChannelInboundHandlerAdapter())
                        .streamHandler(NettySessionHandshake.clientApplicationStreamHandler())
                        .remoteAddress(new InetSocketAddress(pair.remote().address(), pair.remote().port()))
                        .connect()
                        .addListener(future -> handshake(future, result));
                return result;
            }

            @Override
            public void cancel() {
                if (connection != null) {
                    connection.close().addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
                }
            }

            /**
             * Runs the initiator handshake once the connection is up.
             *
             * @param future the connect outcome
             * @param result completes with the session or the failure
             * @throws GeneralSecurityException when the proof cannot be signed
             */
            private void handshake(Future<?> future, CompletableFuture<PeerSession> result) throws GeneralSecurityException {
                if (!future.isSuccess()) {
                    result.completeExceptionally(future.cause());
                    return;
                }

                connection = (QuicChannel) future.getNow();
                var established = new CompletableFuture<PeerSession>();
                try {
                    var proof = SessionAuthenticator.createProof(identity, transcript, HandshakeRole.INITIATOR);
                    var handler = NettySessionHandshake.clientStreamHandler(identity, descriptor.nodeId(), List.of(ProtocolVersion.V1), transcript, proof, new ReplayGuard(), established,
                            LivenessConfiguration.DEFAULT, null);
                    connection.createStream(QuicStreamType.BIDIRECTIONAL, handler).addListener(stream -> {
                        if (!stream.isSuccess()) {
                            established.completeExceptionally(stream.cause());
                        }
                    });
                    established.whenComplete((session, failure) -> {
                        if (failure == null) {
                            result.complete(session);
                        } else {
                            result.completeExceptionally(failure);
                        }
                    });
                } catch (RuntimeException exception) {
                    result.completeExceptionally(exception);
                }
            }
        };
    }

    /**
     * Gathers the local interface candidates on a port.
     *
     * @param id   the provider ID
     * @param port the UDP port
     * @return the candidates
     * @throws Exception when gathering fails
     */
    private static List<Candidate> gather(String id, int port) throws Exception {
        try (var gatherer = new CandidateGatherer(CandidateGatheringPolicy.defaults())) {
            return gatherer.gather(List.of(new LocalInterfaceCandidateProvider(id, port, 0))).completion().toCompletableFuture().get(STEP_SECONDS, TimeUnit.SECONDS).candidates();
        }
    }

    /**
     * Loads the identity in a file, creating it when the file cannot be loaded.
     *
     * @param value the file path
     * @return the identity
     * @throws Exception when the identity can be neither loaded nor created
     */
    private static NodeIdentity identity(String value) throws Exception {
        if (value == null) {
            throw new IllegalArgumentException("--identity is required");
        }

        var store = new FileIdentityStore(Path.of(value));
        try {
            return store.load();
        } catch (IOException missing) {
            var created = NodeIdentity.generate();
            store.save(created);
            return created;
        }
    }

    /**
     * Prints the safe facts of a session.
     *
     * @param session the session
     */
    private static void printSession(PeerSession session) {
        System.out.println("AUTHENTICATED_REMOTE=" + session.remoteNodeId());
        System.out.println("SESSION_ID=" + session.sessionId());
        System.out.println("CONTROL_READY=" + session.isUsable());
        System.out.println("LIVENESS=" + session.livenessState());
    }

    /**
     * Reads the TLS keystore password from the named environment variable, or prompts for it.
     *
     * @param options parsed options
     * @return the password
     * @throws IllegalArgumentException when the named variable is empty
     * @throws IllegalStateException    when no console can prompt
     */
    private static String password(Map<String, String> options) {
        var variable = options.get("tls-password-env");
        if (variable != null) {
            var value = System.getenv(variable);
            if (value == null || value.isEmpty()) {
                throw new IllegalArgumentException("TLS password environment variable is empty");
            }

            return value;
        }

        var console = System.console();
        if (console == null) {
            throw new IllegalStateException("interactive TLS password prompt unavailable");
        }

        return new String(console.readPassword("TLS keystore password: "));
    }

    /**
     * Returns a required option.
     *
     * @param options parsed options
     * @param key     the option name
     * @return its value
     * @throws IllegalArgumentException when it is missing or blank
     */
    private static String required(Map<String, String> options, String key) {
        var value = options.get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("--" + key + " is required");
        }

        return value;
    }

    /**
     * Parses {@code --name value} pairs, and a leading bare word as the mode.
     *
     * @param arguments command-line arguments
     * @return the options
     */
    private static Map<String, String> options(String[] arguments) {
        var values = new HashMap<String, String>();
        for (var index = 0; index < arguments.length; index++) {
            if (!arguments[index].startsWith("--") || index + 1 >= arguments.length) {
                continue;
            }

            values.put(arguments[index].substring(2), arguments[++index]);
        }
        if (arguments.length > 0 && !arguments[0].startsWith("--")) {
            values.put("mode", arguments[0]);
        }
        return values;
    }

    // endregion

    /**
     * The server's TLS key and certificate, loaded from a PKCS12 keystore.
     *
     * @param key         the private key
     * @param certificate the certificate
     */
    private record TlsMaterial(PrivateKey key, X509Certificate certificate) {

        /**
         * Loads the first entry of a keystore.
         *
         * @param path     the keystore
         * @param password its password
         * @return the material
         * @throws Exception when the keystore cannot be read
         */
        private static TlsMaterial load(Path path, String password) throws Exception {
            var store = KeyStore.getInstance("PKCS12");
            try (var input = Files.newInputStream(path)) {
                store.load(input, password.toCharArray());
            }
            var alias = store.aliases().nextElement();
            return new TlsMaterial((PrivateKey) store.getKey(alias, password.toCharArray()), (X509Certificate) store.getCertificate(alias));
        }
    }
}
