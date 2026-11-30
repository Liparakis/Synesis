package org.synesis.link.onboarding;

import io.netty.channel.Channel;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.synesis.link.SynesisLink;
import org.synesis.link.candidate.Candidate;
import org.synesis.link.candidate.CandidateDescriptor;
import org.synesis.link.candidate.CandidatePair;
import org.synesis.link.candidate.CandidatePairs;
import org.synesis.link.candidate.ConnectionPolicy;
import org.synesis.link.demo.DemoWorkRequest;
import org.synesis.link.identity.IdentityBootstrap;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.link.protocol.CompactAnswer;
import org.synesis.link.protocol.CompactBootstrapInvitation;
import org.synesis.link.protocol.HandshakeException;
import org.synesis.link.protocol.HandshakeRole;
import org.synesis.link.protocol.HandshakeTranscript;
import org.synesis.link.protocol.IncompatibleVersionException;
import org.synesis.link.protocol.LinkCompatibility;
import org.synesis.link.protocol.ProtocolVersion;
import org.synesis.link.session.CandidateRacer;
import org.synesis.link.session.DirectConnectionResult;
import org.synesis.link.session.LivenessConfiguration;
import org.synesis.link.session.PeerSession;
import org.synesis.link.session.ReplayGuard;
import org.synesis.link.session.SessionCloseReason;

/**
 * Link-owned synchronous onboarding façade.
 *
 * <p>This type owns the existing identity, invitation, candidate, Netty, handshake, admission, liveness, work, and
 * cleanup lifecycle. It emits facts to the supplied listener and never writes terminal output or maps process exit
 * codes. Each operation is bounded and cleans up all resources before it returns or throws.
 *
 * <p>The type is thread-confined: one operation may be active at a time, and the listener is called synchronously on
 * the operation thread. The one exception is {@link PreparedHost#importAnswer(String)}, which a user's paste delivers
 * while the host waits on another thread; its event is emitted on the calling thread, so a listener shared with a
 * waiting host must accept a call from either.
 *
 * @since 1.0
 */
public final class Onboarding {

    // region Constants

    /**
     * Environment variable naming the STUN server as {@code host:port}, or {@code off}.
     */
    public static final String STUN_SERVER_VARIABLE = "SYNESIS_STUN_SERVER";

    /**
     * STUN server used when none is configured. A STUN server only tells a machine the public address its router gives
     * it; it carries no Synesis traffic and learns nothing but that address.
     */
    static final String DEFAULT_STUN_SERVER = "stun.cloudflare.com:3478";

    /**
     * Source of nonces and capabilities.
     */
    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * Size of one handshake nonce.
     */
    private static final int NONCE_BYTES = 16;

    /**
     * Dials every endpoint of a compact invitation at once: the endpoints are alternatives of which usually one
     * answers, and waiting out a dead one before trying the next would spend the race.
     */
    private static final ConnectionPolicy COMPACT_CONNECTION_POLICY = new ConnectionPolicy(CompactBootstrapInvitation.MAX_ENDPOINTS, CompactBootstrapInvitation.MAX_ENDPOINTS,
            CompactBootstrapInvitation.MAX_ENDPOINTS, Duration.ofMillis(100), Duration.ofSeconds(10), Duration.ofSeconds(20), 16);

    /**
     * The longest one race of {@link #COMPACT_CONNECTION_POLICY} is waited for.
     */
    private static final Duration RACE_BOUND = Duration.ofSeconds(25);

    /**
     * The shortest time between the starts of two races.
     */
    private static final Duration MIN_ROUND = Duration.ofSeconds(5);

    /**
     * The longest the demo work exchange or a graceful close is waited for, in seconds.
     */
    private static final long EXCHANGE_SECONDS = 10;

    /**
     * How much longer than the invitation's lifetime the host waits for a peer, in seconds.
     */
    private static final long HOST_WAIT_SLACK_SECONDS = 30;

    /**
     * The longest the host waits for the joiner's descriptor after authentication, in seconds.
     */
    private static final long DESCRIPTOR_WAIT_SECONDS = 12;

    /**
     * The longest a one-shot host waits for the session to end, in seconds.
     */
    private static final long TERMINAL_WAIT_SECONDS = 30;

    /**
     * The highest UDP port.
     */
    private static final int MAX_PORT = 65_535;

    /**
     * The STUN setting that turns STUN off.
     */
    private static final String STUN_OFF = "off";

    /**
     * The epoch both sides state in a compact handshake.
     */
    private static final long COMPACT_EPOCH = 1;

    // endregion

    // region Fields

    /**
     * The profile directory that holds the identity.
     */
    private final Path profileDirectory;

    /**
     * The synchronous event listener.
     */
    private final Consumer<OnboardingEvent> events;

    /**
     * The STUN server, or {@code null} for none.
     */
    private final InetSocketAddress stunServer;

    /**
     * The replay guard every retained host endpoint of this facade shares.
     */
    private volatile ReplayGuard retainedReplay = new ReplayGuard(OnboardingEndpoint.RETAINED_REPLAY_ENTRIES);

    // endregion

    // region Constructors

    /**
     * Creates an onboarding façade for one profile.
     *
     * @param profileDirectory profile directory; it may be created by host or join identity bootstrap
     * @param events           synchronous operational-event listener
     */
    public Onboarding(Path profileDirectory, Consumer<OnboardingEvent> events) {
        this(profileDirectory, events, null);
    }

    /**
     * Creates an onboarding facade with an explicitly configured optional STUN server.
     *
     * <p>The server is used only for bounded server-reflexive discovery. STUN traffic is sent through the same bound
     * parent UDP channel that carries Link QUIC traffic. A {@code null} server preserves the ordinary local/manual
     * candidate path.
     *
     * @param profileDirectory profile directory; it may be created by host or join identity bootstrap
     * @param events           synchronous operational-event listener
     * @param stunServer       configured STUN endpoint, or {@code null} to disable
     */
    public Onboarding(Path profileDirectory, Consumer<OnboardingEvent> events, InetSocketAddress stunServer) {
        this.profileDirectory = Objects.requireNonNull(profileDirectory, "profile directory");
        this.events = Objects.requireNonNull(events, "events");
        this.stunServer = stunServer;
    }

    // endregion

    // region Configuration

    /**
     * Creates a façade using the platform-local default profile directory.
     *
     * @param events synchronous operational-event listener
     * @return configured façade
     */
    public static Onboarding defaults(Consumer<OnboardingEvent> events) {
        return new Onboarding(IdentityBootstrap.defaultDirectory(), events);
    }

    /**
     * Returns the STUN server the product uses: {@value #STUN_SERVER_VARIABLE} when set, otherwise
     * {@value #DEFAULT_STUN_SERVER}. The name is resolved when an invitation is created or answered.
     *
     * @return unresolved STUN server, or {@code null} when it is configured {@code off}
     * @throws IllegalArgumentException if the variable is neither {@code host:port} nor {@code off}
     */
    public static InetSocketAddress stunServerFromEnvironment() {
        return parseStunServer(System.getenv(STUN_SERVER_VARIABLE));
    }

    /**
     * Capacity of the retained host's replay guard.
     *
     * @return maximum accepted handshakes it remembers
     */
    public static int retainedReplayEntries() {
        return OnboardingEndpoint.RETAINED_REPLAY_ENTRIES;
    }

    /**
     * Replaces the replay guard that every retained host endpoint of this facade shares, so that a caller can give it
     * one restored from disk before any endpoint listens. Without it the guard is process-local.
     *
     * @param guard guard of {@link #retainedReplayEntries()} capacity
     */
    public void useRetainedReplayGuard(ReplayGuard guard) {
        this.retainedReplay = Objects.requireNonNull(guard, "guard");
    }

    /**
     * Parses a STUN setting.
     *
     * @param value {@code host:port}, {@code off}, or blank for the default
     * @return the unresolved server, or {@code null} for {@code off}
     * @throws IllegalArgumentException when the value is neither form
     */
    static InetSocketAddress parseStunServer(String value) {
        var configured = value == null || value.isBlank() ? DEFAULT_STUN_SERVER : value.trim();
        if (STUN_OFF.equalsIgnoreCase(configured)) {
            return null;
        }

        var colon = configured.lastIndexOf(':');
        try {
            var port = Integer.parseInt(configured.substring(colon + 1));
            if (colon < 1 || port < 1 || port > MAX_PORT) {
                throw new NumberFormatException();
            }

            return InetSocketAddress.createUnresolved(configured.substring(0, colon), port);
        } catch (NumberFormatException | IndexOutOfBoundsException invalid) {
            throw new IllegalArgumentException(STUN_SERVER_VARIABLE + " must be host:port or off");
        }
    }

    // endregion

    // region Identity

    /**
     * Loads or creates the local identity and emits its status and node ID.
     *
     * @return stable local node ID
     * @throws OnboardingFailure if identity storage is invalid or inaccessible
     */
    public String showIdentity() throws OnboardingFailure {
        var local = loadIdentity();
        emitIdentity(local);
        var nodeId = local.identity().nodeId();
        emit(OnboardingEventType.NODE_ID, nodeId);
        return nodeId;
    }

    // endregion

    // region Hosting

    /**
     * Opens a compact host handle with no application callback.
     *
     * @param expectedPeer optional expected responder node ID
     * @return open compact host handle
     * @throws OnboardingFailure if compact host setup fails
     */
    public PreparedHost createCompactInvitation(String expectedPeer) throws OnboardingFailure {
        return createCompactInvitation(expectedPeer, null, _ -> {
        });
    }

    /**
     * Opens a compact host handle and returns after the invite has been emitted.
     *
     * <p>The returned handle owns the listener until {@link PreparedHost#awaitConnection()} or
     * {@link PreparedHost#close()} is called. This is the non-blocking seam used by the local control-plane owner; the
     * caller then awaits or closes the handle.
     *
     * @param expectedPeer       optional expected responder node ID
     * @param applicationHandler optional handler for non-bootstrap application payloads
     * @param sessionAction      callback invoked after authenticated descriptor exchange
     * @return open compact host handle
     * @throws OnboardingFailure if identity, listener, candidate, or compact-signing setup fails
     */
    public PreparedHost createCompactInvitation(String expectedPeer, PeerSession.ApplicationStreamHandler applicationHandler, Consumer<PeerSession> sessionAction)
            throws OnboardingFailure {
        return createCompactInvitation(expectedPeer, false, applicationHandler, sessionAction);
    }

    /**
     * Opens a compact host handle, and when the user chose to, first asks the home router to forward the listening port
     * so a joiner on another network reaches this side directly.
     *
     * <p>A router that does not answer or refuses is reported through
     * {@link OnboardingEventType#ROUTER_PORT_UNAVAILABLE} and the invitation is made without the forward; the answer
     * link still helps where the network allows it.
     *
     * @param expectedPeer       optional expected responder node ID
     * @param openRouterPort     whether to ask the router for a forward, which changes a setting on the user's router
     *                           until the handle closes
     * @param applicationHandler optional handler for non-bootstrap application payloads
     * @param sessionAction      callback invoked after authenticated descriptor exchange
     * @return open compact host handle
     * @throws OnboardingFailure if identity, listener, candidate, or compact-signing setup fails
     */
    public PreparedHost createCompactInvitation(String expectedPeer, boolean openRouterPort, PeerSession.ApplicationStreamHandler applicationHandler,
            Consumer<PeerSession> sessionAction) throws OnboardingFailure {
        return createCompactInvitation(expectedPeer, openRouterPort, applicationHandler, sessionAction, null, false);
    }

    /**
     * Opens a compact host handle for sessions a runtime keeps: they run under
     * {@link org.synesis.link.session.LivenessConfiguration#RETAINED}, and the listening socket stays bound for as long
     * as the handle is open. After the invitation is used, a peer that {@code returningPeers} names may connect again
     * without one, and each such session is passed to {@code sessionAction} like the first, on another thread; a
     * session whose action throws is closed.
     *
     * <p>The rule is read at every connection, so it should be cheap, and a peer it stops naming is refused from then
     * on. A peer never named by it can use only the invitation.
     *
     * @param expectedPeer       optional expected responder node ID
     * @param openRouterPort     whether to ask the home router for a port forward
     * @param applicationHandler optional handler for non-bootstrap application payloads
     * @param sessionAction      callback invoked after authenticated descriptor exchange
     * @param returningPeers     who may reconnect without the invitation
     * @return open compact host handle
     * @throws OnboardingFailure if identity, listener, candidate, or compact-signing setup fails
     */
    public PreparedHost createRetainedInvitation(String expectedPeer, boolean openRouterPort, PeerSession.ApplicationStreamHandler applicationHandler,
            Consumer<PeerSession> sessionAction, Predicate<String> returningPeers) throws OnboardingFailure {
        return createCompactInvitation(expectedPeer, openRouterPort, applicationHandler, sessionAction, Objects.requireNonNull(returningPeers, "returning peers"), false);
    }

    /**
     * Opens a member card: a retained host whose invitation counts as used from the start, so every peer
     * {@code returningPeers} names may connect to it, again and again, and nobody can connect with the capability it
     * carries (ADR-0098 step 6, "Links"). The link it returns names this computer's key and endpoints, for the members
     * to dial.
     *
     * @param applicationHandler optional handler for non-bootstrap application payloads
     * @param sessionAction      callback invoked for each admitted session
     * @param returningPeers     who may connect; read at every connection
     * @return the open card
     * @throws OnboardingFailure if identity, listener, candidate, or compact-signing setup fails
     */
    public PreparedHost createRetainedCard(PeerSession.ApplicationStreamHandler applicationHandler, Consumer<PeerSession> sessionAction, Predicate<String> returningPeers)
            throws OnboardingFailure {
        return createCompactInvitation(null, false, applicationHandler, sessionAction, Objects.requireNonNull(returningPeers, "returning peers"), true);
    }

    /**
     * Opens the listening side of a host that restarted, on the UDP port it had, with no invitation: it admits only the
     * peers {@code returningPeers} names, as {@link #createRetainedInvitation} does after its invitation is used, and
     * nobody can connect with a capability. Each admitted session is passed to {@code sessionAction}, on another
     * thread.
     *
     * @param port               the port the host listened on before
     * @param applicationHandler optional application-stream handler
     * @param sessionAction      callback invoked for each admitted session
     * @param returningPeers     who may connect; read at every connection
     * @return the open listener
     * @throws OnboardingFailure if the identity cannot be loaded or the port cannot be bound
     */
    public ResumedHost resumeRetainedHost(int port, PeerSession.ApplicationStreamHandler applicationHandler, Consumer<PeerSession> sessionAction,
            Predicate<String> returningPeers) throws OnboardingFailure {
        Objects.requireNonNull(sessionAction, "session action");
        Objects.requireNonNull(returningPeers, "returning peers");
        var local = loadIdentity();
        try {
            return new ResumedHost(OnboardingEndpoint.openResumedServer(local.identity(), port, applicationHandler, stunServer, returningPeers,
                    session -> acceptReturning(session, sessionAction), retainedReplay));
        } catch (Exception failure) {
            throw failure(OnboardingFailureCode.CONNECTION_FAILED, failure);
        }
    }

    // endregion

    // region Joining

    /**
     * Verifies an invitation and completes one authenticated join operation.
     *
     * @param link exact signed share link supplied by the user
     * @throws OnboardingFailure for invalid invitation, unusable candidates, identity mismatch, or bounded connection
     *                           failure
     */
    public void join(String link) throws OnboardingFailure {
        join(link, null, demoWork());
    }

    /**
     * Joins one invitation and runs a bounded callback on the authenticated session.
     *
     * @param link               exact signed share link
     * @param applicationHandler optional bounded application-stream handler
     * @param sessionAction      callback invoked after control readiness
     * @throws OnboardingFailure if setup, callback, or cleanup fails
     */
    public void join(String link, PeerSession.ApplicationStreamHandler applicationHandler, Consumer<PeerSession> sessionAction) throws OnboardingFailure {
        try (var prepared = importInvitation(link, applicationHandler, sessionAction)) {
            prepared.connect();
        }
    }

    /**
     * Imports a compact invitation and keeps the local QUIC endpoint ready for the direct attempt.
     *
     * @param link exact compact link received from the host
     * @return open join handle
     * @throws OnboardingFailure if the link, identity, transport, or candidates are invalid
     */
    public PreparedJoin importInvitation(String link) throws OnboardingFailure {
        return importInvitation(link, null, demoWork());
    }

    /**
     * Imports a compact invitation with callbacks.
     *
     * @param link               exact compact link received from the host
     * @param applicationHandler optional application-stream handler
     * @param sessionAction      callback invoked after control readiness
     * @return open join handle
     * @throws OnboardingFailure if the link, identity, transport, or candidates are invalid
     */
    public PreparedJoin importInvitation(String link, PeerSession.ApplicationStreamHandler applicationHandler, Consumer<PeerSession> sessionAction) throws OnboardingFailure {
        return importCompactInvitation(link, applicationHandler, sessionAction, false, false);
    }

    /**
     * Imports a compact invitation for a session a runtime keeps: it runs under
     * {@link org.synesis.link.session.LivenessConfiguration#RETAINED}, and when it ends {@link PreparedJoin#redial()}
     * dials the host again without a new invitation.
     *
     * @param link               exact compact link received from the host
     * @param applicationHandler optional application-stream handler
     * @param sessionAction      callback invoked after control readiness, for the first session and for each one
     *                           {@code redial} makes
     * @return open join handle
     * @throws OnboardingFailure if the link, identity, transport, or candidates are invalid
     */
    public PreparedJoin importRetainedInvitation(String link, PeerSession.ApplicationStreamHandler applicationHandler, Consumer<PeerSession> sessionAction)
            throws OnboardingFailure {
        return importCompactInvitation(link, applicationHandler, sessionAction, true, false);
    }

    /**
     * Restores the join handle of a session a runtime kept before it restarted, from the invitation it was made with,
     * so that {@link PreparedJoin#redial()} dials the host again with no new invitation. The handle counts as
     * connected: the host admitted this node once, and admits it again only if its own rule still names it.
     *
     * @param link               the invitation link the first session was made with, expired or not
     * @param applicationHandler optional application-stream handler
     * @param sessionAction      callback invoked after control readiness, for each session {@code redial} makes
     * @return open join handle
     * @throws OnboardingFailure if the link is not an authentic invitation, or the transport cannot open
     */
    public PreparedJoin resumeRetainedJoin(String link, PeerSession.ApplicationStreamHandler applicationHandler, Consumer<PeerSession> sessionAction) throws OnboardingFailure {
        return importCompactInvitation(link, applicationHandler, sessionAction, true, true);
    }

    // endregion

    // region Host setup

    /**
     * Opens a host handle: identity, listening endpoint, candidates, optional router forward, and the signed
     * invitation, emitting each step.
     *
     * @param expectedPeer       optional expected responder node ID
     * @param openRouterPort     whether to ask the router for a forward
     * @param applicationHandler optional handler for non-bootstrap application payloads
     * @param sessionAction      callback invoked after authenticated descriptor exchange
     * @param returningPeers     who may reconnect, or {@code null} for a one-shot host
     * @param invitationUsed     whether the invitation counts as used from the start
     * @return open compact host handle
     * @throws OnboardingFailure if any step fails; everything opened so far is released
     */
    private PreparedHost createCompactInvitation(String expectedPeer, boolean openRouterPort, PeerSession.ApplicationStreamHandler applicationHandler,
            Consumer<PeerSession> sessionAction, Predicate<String> returningPeers, boolean invitationUsed) throws OnboardingFailure {
        Objects.requireNonNull(sessionAction, "session action");
        var local = loadIdentity();
        emitIdentity(local);
        var capability = new byte[CompactBootstrapInvitation.MINIMIZED_CAPABILITY_BYTES];
        RANDOM.nextBytes(capability);
        var issued = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        var expires = issued.plus(CompactBootstrapInvitation.MAX_LIFETIME);
        var sessionId = CompactBootstrapInvitation.sessionIdForMinimized(local.identity().publicKeyEncoded(), capability, issued, expires);
        OnboardingEndpoint endpoint = null;
        try {
            var localDescriptor = new AtomicReference<CandidateDescriptor>();
            var remoteDescriptor = new CompletableFuture<CandidateDescriptor>();
            var bootstrapHandler = CompactDescriptorExchange.compactApplicationHandler(localDescriptor, remoteDescriptor, applicationHandler);
            endpoint = OnboardingEndpoint.openServer(local.identity(), expectedPeer, sessionId, capability, bootstrapHandler, stunServer, returningPeers,
                    session -> acceptReturning(session, sessionAction), retainedReplay, invitationUsed);
            endpoint.onIncompatiblePeer(mismatch -> emit(OnboardingEventType.INCOMPATIBLE_PEER, mismatch.message()));
            emit(OnboardingEventType.SESSION_CREATED, "");
            emit(OnboardingEventType.LISTENER_READY, "");
            var candidates = new ArrayList<>(endpoint.gatherCandidates("host"));
            if (openRouterPort) {
                addRouterPort(endpoint, candidates);
            }
            emit(OnboardingEventType.CANDIDATES_GATHERED, Integer.toString(candidates.size()));
            localDescriptor.set(CandidateDescriptor.create(local.identity(), issued, expires, candidates));
            var invitation = CompactBootstrapInvitation.createMinimized(local.identity(), ProtocolVersion.V1, issued, expires, capability,
                    CompactBootstrapInvitation.selectEndpoints(candidates));
            emit(OnboardingEventType.DESCRIPTOR_CREATED, "");
            emit(OnboardingEventType.INVITE_CREATED, "");
            emit(OnboardingEventType.SHARE_LINK, invitation.shareLink());
            return new PreparedHost(invitation, remoteDescriptor, endpoint, sessionAction);
        } catch (Exception failure) {
            closeAfterFailedOpen(endpoint);
            throw failure(OnboardingFailureCode.CONNECTION_FAILED, failure);
        }
    }

    /**
     * Asks the router for a forward and adds its public endpoint to the candidates; a refusal is reported and
     * otherwise ignored.
     *
     * @param endpoint   the listening endpoint
     * @param candidates the candidates to add to
     */
    private void addRouterPort(OnboardingEndpoint endpoint, List<Candidate> candidates) {
        try {
            var forwarded = endpoint.openRouterPort();
            candidates.add(forwarded);
            emit(OnboardingEventType.ROUTER_PORT_OPENED, forwarded.address().getHostAddress() + ":" + forwarded.port());
        } catch (IOException refused) {
            emit(OnboardingEventType.ROUTER_PORT_UNAVAILABLE, String.valueOf(refused.getMessage()));
        }
    }

    /**
     * Runs the session action for a peer that came back, off the connection's event loop (the action may block on the
     * peer), and closes a session the action rejected.
     *
     * @param session       the returning session
     * @param sessionAction the session action
     */
    private void acceptReturning(PeerSession session, Consumer<PeerSession> sessionAction) {
        CompletableFuture.runAsync(() -> {
            try {
                emitSession(session);
                sessionAction.accept(session);
            } catch (RuntimeException rejected) {
                session.closeGracefully(SessionCloseReason.LOCAL_REQUEST);
            }
        });
    }

    // endregion

    // region Join setup

    /**
     * Verifies a compact invitation and opens the join handle: identity, client endpoint, candidates, descriptor and
     * answer, emitting each step.
     *
     * @param link               the invitation link
     * @param applicationHandler optional application-stream handler
     * @param sessionAction      callback invoked after control readiness
     * @param retained           whether the session is kept and may be redialed
     * @param resumed            whether this restores a handle that connected before a restart
     * @return open join handle
     * @throws OnboardingFailure if the link, identity, transport, or candidates are invalid
     */
    private PreparedJoin importCompactInvitation(String link, PeerSession.ApplicationStreamHandler applicationHandler, Consumer<PeerSession> sessionAction, boolean retained,
            boolean resumed) throws OnboardingFailure {
        Objects.requireNonNull(sessionAction, "session action");
        Objects.requireNonNull(link, "link");
        var invitation = verifiedInvitation(link, resumed);
        var local = loadIdentity();
        emitIdentity(local);
        requireAnotherHost(invitation.hostNodeId(), local);
        emit(OnboardingEventType.HOST_IDENTITY_PINNED, invitation.hostNodeId());
        OnboardingEndpoint endpoint = null;
        try {
            endpoint = OnboardingEndpoint.openClient(stunServer, retained);
            var candidates = endpoint.gatherCandidates("join");
            var descriptorExpiry = resumed ? Instant.now().plus(CompactBootstrapInvitation.MAX_LIFETIME) : invitation.expiresAt();
            var localDescriptor = CandidateDescriptor.create(local.identity(), Instant.now().truncatedTo(ChronoUnit.SECONDS), descriptorExpiry, candidates);
            var answer = CompactAnswer.create(invitation, candidates);
            emit(OnboardingEventType.LOCAL_DESCRIPTOR_CREATED, "");
            emit(OnboardingEventType.CANDIDATES_GATHERED, Integer.toString(candidates.size()));
            emit(OnboardingEventType.ANSWER_LINK, answer.shareLink());
            var prepared = new PreparedJoin(local.identity(), localDescriptor, invitation, answer, endpoint, applicationHandler, sessionAction, retained);
            if (resumed) {
                prepared.started.set(true);
            }
            return prepared;
        } catch (Exception failure) {
            closeAfterFailedOpen(endpoint);
            throw failure(OnboardingFailureCode.CONNECTION_FAILED, failure);
        }
    }

    /**
     * Parses and verifies an invitation link, emitting that it was parsed and verified.
     *
     * @param link    the invitation link
     * @param resumed whether expiry is ignored, for a handle restored after a restart
     * @return the verified invitation
     * @throws OnboardingFailure {@code INVITE_INVALID} when it is malformed, of another version, forged or expired
     */
    private CompactBootstrapInvitation verifiedInvitation(String link, boolean resumed) throws OnboardingFailure {
        try {
            var invitation = CompactBootstrapInvitation.fromShareLink(link);
            // A resumed join dials a host that already admitted this node, so the invitation is checked as of its issue time:
            // its signature and the host it pins still count, its expiry does not
            var at = resumed ? invitation.issuedAt() : Instant.now();
            if (!invitation.protocolVersion().equals(ProtocolVersion.V1) || !invitation.verifyAt(at, CompactBootstrapInvitation.DEFAULT_CLOCK_SKEW)) {
                throw new IllegalArgumentException("compact invitation is invalid or expired");
            }

            emit(OnboardingEventType.INVITE_PARSED, "");
            emit(OnboardingEventType.INVITE_VERIFIED, "");
            return invitation;
        } catch (Exception failure) {
            throw failure(OnboardingFailureCode.INVITE_INVALID, failure);
        }
    }

    /**
     * Refuses an invitation this identity created. A node cannot hold a session with itself, and a join that tried ran
     * its whole traversal and ended as an unexplained connection failure.
     *
     * @param hostNodeId the invitation's host
     * @param local      this node's identity
     * @throws OnboardingFailure {@code OWN_INVITATION} when they are the same
     */
    private void requireAnotherHost(String hostNodeId, IdentityBootstrap.Result local) throws OnboardingFailure {
        if (hostNodeId.equals(local.identity().nodeId())) {
            throw failure(OnboardingFailureCode.OWN_INVITATION, null);
        }
    }

    /**
     * Races the candidate pairs until one authenticates the host named by the transcript or the invitation expires,
     * then runs the session step.
     *
     * <p>The race is run again rather than once because, across two routers, the first rounds are expected to fail:
     * the host's router drops this side's packets until the host has the answer link and sends toward this side, and a
     * person carries that link over.
     *
     * @param identity            this node's identity
     * @param transcript          the handshake transcript, which names the host
     * @param pairs               the pairs to race
     * @param udp                 the shared UDP channel
     * @param deadline            when the invitation expires; no round starts that would end after it
     * @param applicationHandler  optional application-stream handler
     * @param sessionAction       callback invoked after control readiness
     * @param keepAlive           whether the session is kept after the action
     * @param afterAuthentication step that runs on the verified session before the path is announced
     * @param liveness            liveness timing of the session
     * @param onWinner            receives the winning pair
     * @return the session
     * @throws Exception when no session is made, the host's key differs, or a step fails
     */
    private PeerSession connectAndRun(NodeIdentity identity, HandshakeTranscript transcript, List<CandidatePair> pairs, Channel udp, Instant deadline,
            PeerSession.ApplicationStreamHandler applicationHandler, Consumer<PeerSession> sessionAction, boolean keepAlive, SessionStep afterAuthentication,
            LivenessConfiguration liveness, Consumer<CandidatePair> onWinner) throws Exception {
        var result = raceUntilConnected(identity, transcript, pairs, udp, deadline, applicationHandler, liveness);
        if (result.session() == null) {
            throw failure(OnboardingFailureCode.CONNECTION_FAILED, new IllegalStateException("candidate race failed: " + result.failureCategory() + " diagnostics=" + result.diagnostics()));
        }

        var session = result.session();
        if (!session.hasRemotePublicKey(transcript.publicKeyEncoded(HandshakeRole.RESPONDER))) {
            throw failure(OnboardingFailureCode.HOST_IDENTITY_MISMATCH, null);
        }

        afterAuthentication.run(session);
        onWinner.accept(result.winner());
        emit(OnboardingEventType.PATH_SELECTED, result.winner().identifier());
        emitSession(session);
        sessionAction.accept(session);
        if (!keepAlive) {
            session.closeGracefully(SessionCloseReason.LOCAL_REQUEST).toCompletableFuture().get(EXCHANGE_SECONDS, TimeUnit.SECONDS);
            emit(OnboardingEventType.SESSION_CLOSED, "");
        }
        return session;
    }

    /**
     * Runs race rounds, at least {@link #MIN_ROUND} apart, until one yields a session, the channel closes, or another
     * round would end after the deadline.
     *
     * @param identity           this node's identity
     * @param transcript         the handshake transcript
     * @param pairs              the pairs to race
     * @param udp                the shared UDP channel
     * @param deadline           the last instant a round may end
     * @param applicationHandler optional application-stream handler
     * @param liveness           liveness timing of the session
     * @return the last round's result
     * @throws Exception when a round cannot be waited for
     */
    private DirectConnectionResult raceUntilConnected(NodeIdentity identity, HandshakeTranscript transcript, List<CandidatePair> pairs, Channel udp, Instant deadline,
            PeerSession.ApplicationStreamHandler applicationHandler, LivenessConfiguration liveness) throws Exception {
        var hostNodeId = transcript.nodeId(HandshakeRole.RESPONDER);
        var waitingAnnounced = false;
        while (true) {
            var roundStart = System.nanoTime();
            DirectConnectionResult result;
            try (var racer = new CandidateRacer(COMPACT_CONNECTION_POLICY)) {
                result = racer.race(pairs, hostNodeId, pair -> ClientQuicConnectionAttempt.attempt(identity, hostNodeId, transcript, udp, pair, applicationHandler, liveness))
                        .completion()
                        .toCompletableFuture()
                        .get(RACE_BOUND.toSeconds(), TimeUnit.SECONDS);
            }
            if (result.session() != null || !udp.isOpen() || Instant.now().plus(RACE_BOUND).isAfter(deadline)) {
                return result;
            }

            if (!waitingAnnounced) {
                emit(OnboardingEventType.WAITING_FOR_HOST, "");
                waitingAnnounced = true;
            }
            // A round that fails at once, as with no route, must not turn the wait into a busy loop
            var elapsed = System.nanoTime() - roundStart;
            TimeUnit.NANOSECONDS.sleep(Math.max(0, MIN_ROUND.toNanos() - elapsed));
        }
    }

    // endregion

    // region Private helpers

    /**
     * Returns the session action of the demo join: one fixed work request, whose status is emitted.
     *
     * @return the action
     */
    private Consumer<PeerSession> demoWork() {
        return session -> {
            try {
                var work = session.requestDemoWork(new DemoWorkRequest(UUID.randomUUID(), DemoWorkRequest.DESCRIBE_SESSION)).toCompletableFuture().get(EXCHANGE_SECONDS, TimeUnit.SECONDS);
                emit(OnboardingEventType.WORK_RESULT, work.status().toString());
            } catch (Exception failure) {
                throw new IllegalStateException("demo work failed", failure);
            }
        };
    }

    /**
     * Builds a compact handshake transcript with fresh nonces.
     *
     * @param identity      this node's identity
     * @param sessionId     the session ID
     * @param capability    the invitation capability, or empty for a redial
     * @param hostNodeId    the host's node ID
     * @param hostPublicKey the host's public key
     * @return the transcript
     */
    private static HandshakeTranscript handshakeTranscript(NodeIdentity identity, UUID sessionId, byte[] capability, String hostNodeId, byte[] hostPublicKey) {
        return HandshakeTranscript.create(ProtocolVersion.V1, SynesisLink.ALPN, sessionId, COMPACT_EPOCH, COMPACT_EPOCH, randomBytes(), randomBytes(), capability, identity.nodeId(),
                identity.publicKeyEncoded(), hostNodeId, hostPublicKey);
    }

    /**
     * Returns a fresh nonce.
     *
     * @return {@value #NONCE_BYTES} random bytes
     */
    private static byte[] randomBytes() {
        var value = new byte[NONCE_BYTES];
        RANDOM.nextBytes(value);
        return value;
    }

    /**
     * Builds the failure, upgrading it to {@code INCOMPATIBLE_VERSION} when the cause chain shows a compatibility
     * mismatch, so no caller can report one as an invalid invitation or a lost connection.
     *
     * @param code  the failure code
     * @param cause the cause, or {@code null}
     * @return the failure
     */
    private static OnboardingFailure failure(OnboardingFailureCode code, Throwable cause) {
        for (var link = cause; link != null; link = link.getCause()) {
            LinkCompatibility.Mismatch mismatch = switch (link) {
                case IncompatibleVersionException value -> value.mismatch();
                case HandshakeException value -> value.mismatch();
                default -> null;
            };
            if (mismatch != null) {
                return new OnboardingFailure(code, cause, mismatch);
            }
        }
        return new OnboardingFailure(code, cause);
    }

    /**
     * Closes an endpoint a failed setup opened.
     *
     * @param endpoint the endpoint, or {@code null} when none was opened
     */
    private static void closeAfterFailedOpen(OnboardingEndpoint endpoint) {
        if (endpoint != null) {
            endpoint.close();
        }
    }

    /**
     * Loads or creates the local identity.
     *
     * @return the identity and whether it was created
     * @throws OnboardingFailure {@code IDENTITY_FAILED} when storage is invalid or inaccessible
     */
    private IdentityBootstrap.Result loadIdentity() throws OnboardingFailure {
        try {
            return new IdentityBootstrap(profileDirectory).loadOrCreate();
        } catch (Exception failure) {
            throw failure(OnboardingFailureCode.IDENTITY_FAILED, failure);
        }
    }

    /**
     * Emits whether the identity was created or loaded.
     *
     * @param local the identity
     */
    private void emitIdentity(IdentityBootstrap.Result local) {
        emit(local.created() ? OnboardingEventType.IDENTITY_CREATED : OnboardingEventType.IDENTITY_LOADED, "");
    }

    /**
     * Emits the facts of an established session.
     *
     * @param session the session
     */
    private void emitSession(PeerSession session) {
        emit(OnboardingEventType.PEER_CONNECTED, "");
        emit(OnboardingEventType.PEER_IDENTITY_VERIFIED, session.remoteNodeId());
        emit(OnboardingEventType.CONTROL_READY, Boolean.toString(session.isUsable()));
        emit(OnboardingEventType.LIVENESS, session.livenessState().toString());
    }

    /**
     * Emits one event.
     *
     * @param type  the event type
     * @param value the event value
     */
    private void emit(OnboardingEventType type, String value) {
        events.accept(new OnboardingEvent(type, value));
    }

    // endregion

    // region Nested types

    /**
     * A step run on a verified session.
     */
    @FunctionalInterface
    private interface SessionStep {

        /**
         * Runs the step.
         *
         * @param session the session
         * @throws Exception when the step fails
         */
        void run(PeerSession session) throws Exception;
    }

    /**
     * Open host-side state for one compact invitation.
     *
     * <p>The instance is single-use: it serves one authenticated session.
     */
    public final class PreparedHost implements AutoCloseable {

        /**
         * The signed invitation.
         */
        private final CompactBootstrapInvitation compactInvitation;

        /**
         * Completes with the joiner's verified descriptor.
         */
        private final CompletableFuture<CandidateDescriptor> remoteDescriptor;

        /**
         * The listening endpoint this handle owns.
         */
        private final OnboardingEndpoint endpoint;

        /**
         * Callback invoked after descriptor exchange.
         */
        private final Consumer<PeerSession> sessionAction;

        /**
         * Completes when the wait finishes, fails or is closed.
         */
        private final CompletableFuture<Void> compactCompletion = new CompletableFuture<>();

        /**
         * Whether {@link #close()} has run.
         */
        private final AtomicBoolean closed = new AtomicBoolean();

        /**
         * Creates the handle.
         *
         * @param compactInvitation the signed invitation
         * @param remoteDescriptor  completes with the joiner's descriptor
         * @param endpoint          the listening endpoint
         * @param sessionAction     callback invoked after descriptor exchange
         */
        private PreparedHost(CompactBootstrapInvitation compactInvitation, CompletableFuture<CandidateDescriptor> remoteDescriptor, OnboardingEndpoint endpoint,
                Consumer<PeerSession> sessionAction) {
            this.compactInvitation = compactInvitation;
            this.remoteDescriptor = remoteDescriptor;
            this.endpoint = endpoint;
            this.sessionAction = sessionAction;
        }

        /**
         * Returns the exact compact invitation link.
         *
         * @return copyable signed invitation link
         */
        public String invitationLink() {
            return compactInvitation.shareLink();
        }

        /**
         * Returns the UDP port this host listens on, which a restarted host binds again.
         *
         * @return local UDP port
         */
        public int listeningPort() {
            return endpoint.port();
        }

        /**
         * Waits for the session and closes it after the callback.
         *
         * @throws OnboardingFailure if the session or descriptor exchange fails
         */
        public void awaitConnection() throws OnboardingFailure {
            awaitConnection(false);
        }

        /**
         * Waits for the session while retaining the authenticated endpoint.
         *
         * @return authenticated control-ready session
         * @throws OnboardingFailure if the session or descriptor exchange fails
         */
        public PeerSession awaitConnectionAndKeepAlive() throws OnboardingFailure {
            return awaitConnection(true);
        }

        /**
         * Returns the completion stage for the host wait, which completes after descriptor exchange and the configured
         * session callback have finished. A failed wait completes it with the {@link OnboardingFailure} the wait threw,
         * and {@link #close()} with a cancellation.
         *
         * @return host wait completion
         */
        public CompletionStage<Void> completion() {
            return compactCompletion;
        }

        /**
         * Accepts the joiner's answer link and starts sending toward the addresses it names, so this side's router lets
         * the joiner's connection attempts through. It returns at once; the session still arrives through
         * {@link #awaitConnection()}. Pasting the answer again starts the sending again.
         *
         * @param link exact answer link the joiner's user sent back
         * @throws OnboardingFailure {@code ANSWER_INVALID} if the link is malformed or answers another invitation
         */
        public void importAnswer(String link) throws OnboardingFailure {
            CompactAnswer answer;
            try {
                answer = CompactAnswer.fromShareLink(link);
            } catch (IOException invalid) {
                throw failure(OnboardingFailureCode.ANSWER_INVALID, invalid);
            }
            if (!answer.sessionId().equals(compactInvitation.sessionId())) {
                throw failure(OnboardingFailureCode.ANSWER_INVALID, new IllegalArgumentException("answer belongs to another invitation"));
            }

            if (closed.get()) {
                throw failure(OnboardingFailureCode.ANSWER_INVALID, new IllegalStateException("host handle is closed"));
            }

            endpoint.punch(answer.endpoints());
            emit(OnboardingEventType.ANSWER_VERIFIED, "");
        }

        /**
         * Releases the bound endpoint and host admission state.
         */
        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                compactCompletion.completeExceptionally(new CancellationException("host handle closed"));
                endpoint.close();
            }
        }

        /**
         * Waits for the peer and its descriptor, runs the session action, and, unless kept, waits for the session to
         * end.
         *
         * @param keepAlive whether the session is kept
         * @return the session
         * @throws OnboardingFailure {@code HOST_TIMEOUT} when nobody connected, otherwise {@code CONNECTION_FAILED}
         */
        private PeerSession awaitConnection(boolean keepAlive) throws OnboardingFailure {
            try {
                PeerSession session;
                try {
                    session = endpoint.established().get(CompactBootstrapInvitation.MAX_LIFETIME.toSeconds() + HOST_WAIT_SLACK_SECONDS, TimeUnit.SECONDS);
                } catch (TimeoutException nobody) {
                    throw failure(OnboardingFailureCode.HOST_TIMEOUT, nobody);
                }
                // A peer that authenticated and then sent no descriptor did connect: that is a failed connection, not a host nobody joined
                remoteDescriptor.get(DESCRIPTOR_WAIT_SECONDS, TimeUnit.SECONDS);
                emit(OnboardingEventType.DESCRIPTORS_EXCHANGED, "");
                emitSession(session);
                sessionAction.accept(session);
                if (!keepAlive) {
                    session.terminalCompletion().toCompletableFuture().get(TERMINAL_WAIT_SECONDS, TimeUnit.SECONDS);
                    emit(OnboardingEventType.SESSION_CLOSED, "");
                }
                compactCompletion.complete(null);
                return session;
            } catch (OnboardingFailure failure) {
                compactCompletion.completeExceptionally(failure);
                throw failure;
            } catch (Exception cause) {
                var failure = failure(OnboardingFailureCode.CONNECTION_FAILED, cause);
                compactCompletion.completeExceptionally(failure);
                throw failure;
            }
        }
    }

    /**
     * The listening side of a host that restarted, owned until {@link #close()}.
     */
    public static final class ResumedHost implements AutoCloseable {

        /**
         * The listening endpoint this handle owns.
         */
        private final OnboardingEndpoint endpoint;

        /**
         * Wraps an open endpoint.
         *
         * @param endpoint the endpoint
         */
        private ResumedHost(OnboardingEndpoint endpoint) {
            this.endpoint = endpoint;
        }

        /**
         * Returns the UDP port this listener is bound to.
         *
         * @return local UDP port
         */
        public int listeningPort() {
            return endpoint.port();
        }

        /**
         * Releases the endpoint.
         */
        @Override
        public void close() {
            endpoint.close();
        }
    }

    /**
     * Opens join-side state for one invitation.
     *
     * <p>The instance is single-use: it keeps the local endpoint ready for the direct race, and {@link #connect()}
     * starts that race once.
     */
    public final class PreparedJoin implements AutoCloseable {

        /**
         * This node's identity.
         */
        private final NodeIdentity identity;

        /**
         * This node's signed descriptor.
         */
        private final CandidateDescriptor localDescriptor;

        /**
         * The verified invitation.
         */
        private final CompactBootstrapInvitation compactInvitation;

        /**
         * The answer for the host's user.
         */
        private final CompactAnswer answer;

        /**
         * The client endpoint this handle owns.
         */
        private final OnboardingEndpoint endpoint;

        /**
         * Optional application-stream handler.
         */
        private final PeerSession.ApplicationStreamHandler applicationHandler;

        /**
         * Callback invoked after control readiness.
         */
        private final Consumer<PeerSession> sessionAction;

        /**
         * Whether {@link #connect()} was used, or the handle was restored as connected.
         */
        private final AtomicBoolean started = new AtomicBoolean();

        /**
         * Whether {@link #close()} has run.
         */
        private final AtomicBoolean closed = new AtomicBoolean();

        /**
         * Whether sessions are kept and may be redialed.
         */
        private final boolean retained;

        /**
         * The host endpoint the last session was made over; redialed first.
         */
        private volatile Candidate lastRemote;

        /**
         * Creates the handle.
         *
         * @param identity           this node's identity
         * @param localDescriptor    this node's descriptor
         * @param compactInvitation  the verified invitation
         * @param answer             the answer
         * @param endpoint           the client endpoint
         * @param applicationHandler optional application-stream handler
         * @param sessionAction      callback invoked after control readiness
         * @param retained           whether sessions are kept
         */
        private PreparedJoin(NodeIdentity identity, CandidateDescriptor localDescriptor, CompactBootstrapInvitation compactInvitation, CompactAnswer answer, OnboardingEndpoint endpoint,
                PeerSession.ApplicationStreamHandler applicationHandler, Consumer<PeerSession> sessionAction, boolean retained) {
            this.retained = retained;
            this.identity = identity;
            this.answer = answer;
            this.localDescriptor = localDescriptor;
            this.compactInvitation = compactInvitation;
            this.endpoint = endpoint;
            this.applicationHandler = applicationHandler;
            this.sessionAction = sessionAction;
        }

        /**
         * Returns the answer link for the host's user. It is needed only when the two sides are on different networks
         * and the host has to send toward this side before either can connect.
         *
         * @return copyable answer link
         */
        public String answerLink() {
            return answer.shareLink();
        }

        /**
         * Returns the node ID of the host this handle dials.
         *
         * @return the host's node ID
         */
        public String hostNodeId() {
            return compactInvitation.hostNodeId();
        }

        /**
         * Dials the host until one authenticated session is made or the invitation expires, runs the session callback,
         * and closes the session.
         *
         * @throws OnboardingFailure if this handle was already used, no candidate is usable, or no session is made before
         *                           the invitation expires
         */
        public void connect() throws OnboardingFailure {
            connect(false);
        }

        /**
         * Dials the host like {@link #connect()} and returns after authentication while retaining the live Link
         * endpoint and session for an owning runtime.
         *
         * @return authenticated control-ready session
         * @throws OnboardingFailure if this handle was already used, no candidate is usable, or no session is made before
         *                           the invitation expires
         */
        public PeerSession connectAndKeepAlive() throws OnboardingFailure {
            return connect(true);
        }

        /**
         * Dials the host again after the session this handle made has ended, with no new invitation, and keeps the new
         * session. One round of attempts is made, at the endpoint the last session was made over first and then the
         * invitation's others; the caller decides when to try again and when to stop.
         *
         * <p>The dial carries no capability: the invitation was used up by the first session. The host admits it only if
         * its own rule names this node (see {@link Onboarding#createRetainedInvitation}), and it authenticates both
         * identities as for the first session, with a fresh session ID and fresh nonces, so a recorded dial cannot be
         * replayed. The session action runs as for the first session, and a session it rejects is closed.
         *
         * @return the new authenticated, control-ready session
         * @throws OnboardingFailure if this handle never connected or is closed, or no endpoint answers or admits this
         *                           node
         */
        public PeerSession redial() throws OnboardingFailure {
            if (!retained || !started.get() || closed.get()) {
                throw failure(OnboardingFailureCode.CONNECTION_FAILED, new IllegalStateException("redial needs an open, retained handle that connected"));
            }

            try {
                var remotes = new ArrayList<>(compactInvitation.endpoints());
                var last = lastRemote;
                if (last != null && remotes.remove(last)) {
                    remotes.addFirst(last);
                }
                var pairs = usablePairs(remotes);
                var transcript = handshakeTranscript(identity, UUID.randomUUID(), new byte[0], compactInvitation.hostNodeId(), compactInvitation.publicKeyEncoded());
                emit(OnboardingEventType.TRAVERSAL_STARTED, "");
                return connectAndRun(identity, transcript, pairs, endpoint.udp(), Instant.now(), applicationHandler, this::runOrClose, true, session -> {
                }, liveness(), winner -> lastRemote = winner.remote());
            } catch (OnboardingFailure failure) {
                throw failure;
            } catch (Exception failure) {
                throw failure(OnboardingFailureCode.CONNECTION_FAILED, failure);
            }
        }

        /**
         * Releases the bound endpoint and candidate resources.
         */
        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                endpoint.close();
            }
        }

        /**
         * Dials the host with the invitation's capability, exchanges descriptors, and runs the session action.
         *
         * @param keepAlive whether the session is kept
         * @return the session
         * @throws OnboardingFailure if this handle was already used, no candidate is usable, or no session is made
         */
        private PeerSession connect(boolean keepAlive) throws OnboardingFailure {
            if (!started.compareAndSet(false, true)) {
                throw failure(OnboardingFailureCode.ANSWER_INVALID, new IllegalStateException("answer has already been used"));
            }

            try {
                var pairs = usablePairs(compactInvitation.endpoints());
                var transcript = handshakeTranscript(identity, compactInvitation.sessionId(), compactInvitation.capability(), compactInvitation.hostNodeId(),
                        compactInvitation.publicKeyEncoded());
                emit(OnboardingEventType.TRAVERSAL_STARTED, "");
                return connectAndRun(identity, transcript, pairs, endpoint.udp(), compactInvitation.expiresAt(), applicationHandler, sessionAction, keepAlive,
                        this::exchangeDescriptors, liveness(), winner -> lastRemote = winner.remote());
            } catch (OnboardingFailure failure) {
                throw failure;
            } catch (Exception failure) {
                throw failure(OnboardingFailureCode.CONNECTION_FAILED, failure);
            }
        }

        /**
         * Pairs this node's candidates with the given host endpoints.
         *
         * @param remotes the host endpoints in the order to try
         * @return the pairs
         * @throws OnboardingFailure {@code NO_USABLE_CANDIDATE} when none pairs
         */
        private List<CandidatePair> usablePairs(List<Candidate> remotes) throws OnboardingFailure {
            var pairs = CandidatePairs.onePerRemote(localDescriptor.candidates(), remotes);
            if (pairs.isEmpty()) {
                throw failure(OnboardingFailureCode.NO_USABLE_CANDIDATE, null);
            }

            return pairs;
        }

        /**
         * Exchanges descriptors on the first session and emits that they were exchanged.
         *
         * @param session the session
         * @throws Exception when the exchange fails or the host's descriptor is not bound to the invitation
         */
        private void exchangeDescriptors(PeerSession session) throws Exception {
            CompactDescriptorExchange.exchangeDescriptor(session, localDescriptor, compactInvitation.hostNodeId(), compactInvitation.publicKeyEncoded(),
                    compactInvitation.expiresAt());
            emit(OnboardingEventType.DESCRIPTORS_EXCHANGED, "");
        }

        /**
         * Runs the session action on a redialed session, closing the session when the action rejects it.
         *
         * @param session the session
         */
        private void runOrClose(PeerSession session) {
            try {
                sessionAction.accept(session);
            } catch (RuntimeException rejected) {
                session.closeGracefully(SessionCloseReason.LOCAL_REQUEST);
                throw rejected;
            }
        }

        /**
         * Returns the liveness timing of this handle's sessions.
         *
         * @return {@link LivenessConfiguration#RETAINED} for a retained handle, otherwise the default
         */
        private LivenessConfiguration liveness() {
            return retained ? LivenessConfiguration.RETAINED : LivenessConfiguration.DEFAULT;
        }
    }

    // endregion
}
