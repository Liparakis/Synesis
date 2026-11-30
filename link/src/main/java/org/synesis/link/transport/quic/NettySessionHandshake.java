package org.synesis.link.transport.quic;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.netty.util.AttributeKey;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.link.protocol.HandshakeEnvelope;
import org.synesis.link.protocol.HandshakeException;
import org.synesis.link.protocol.HandshakeFailure;
import org.synesis.link.protocol.HandshakeFailureCode;
import org.synesis.link.protocol.HandshakeProof;
import org.synesis.link.protocol.HandshakeRole;
import org.synesis.link.protocol.HandshakeTranscript;
import org.synesis.link.protocol.LinkCompatibility;
import org.synesis.link.protocol.ProtocolVersion;
import org.synesis.link.session.InvitationAdmission;
import org.synesis.link.session.LivenessConfiguration;
import org.synesis.link.session.PeerSession;
import org.synesis.link.session.ReplayGuard;
import org.synesis.link.session.SessionAuthenticator;
import org.synesis.link.transport.control.ApplicationStreamCodec;
import org.synesis.link.transport.control.ApplicationStreamTransport;
import org.synesis.link.transport.control.DemoWorkTransport;
import org.synesis.link.transport.control.LengthPrefixedFrames;
import org.synesis.link.transport.control.NettyControlStream;

/**
 * Internal Netty adapter for the bounded authenticated control exchange.
 *
 * <p>The first stream of a connection carries the handshake and becomes its control stream; a responder accepts only
 * one. A peer with another compatibility number is refused before its envelope is parsed. Until the session is
 * authenticated a stream may carry only a handshake-sized frame, and every later stream is routed by its first frame
 * to the application or demo-work owner.
 */
public final class NettySessionHandshake {

    // region Constants

    /**
     * The responder's per-connection state, shared by every stream of the connection.
     */
    private static final AttributeKey<StreamState> SERVER_STATE = AttributeKey.valueOf("synesis-link-server-state");

    /**
     * The initiator's per-connection state, read by peer-initiated application streams.
     */
    private static final AttributeKey<StreamState> CLIENT_STATE = AttributeKey.valueOf("synesis-link-client-state");

    /**
     * Name of the control-stream owner in the pipeline.
     */
    private static final String CONTROL_HANDLER = "synesis-control";

    // endregion

    // region Constructors

    /**
     * Not instantiable: the class holds static factories.
     */
    private NettySessionHandshake() {
    }

    // endregion

    // region Initiator handlers

    /**
     * Creates the default initiator handshake stream handler.
     *
     * @param localIdentity        local node identity
     * @param expectedRemoteNodeId expected remote node identifier
     * @param transcript           handshake transcript
     * @param localProof           local handshake proof
     * @param replayGuard          replay guard
     * @param result               completion receiving the authenticated session
     * @return configured client handshake handler
     */
    public static ChannelHandler clientStreamHandler(NodeIdentity localIdentity, String expectedRemoteNodeId, HandshakeTranscript transcript, HandshakeProof localProof,
            ReplayGuard replayGuard, CompletableFuture<PeerSession> result) {
        return clientStreamHandler(localIdentity, expectedRemoteNodeId, List.of(ProtocolVersion.V1), transcript, localProof, replayGuard, result, LivenessConfiguration.DEFAULT,
                null);
    }

    /**
     * Creates the default initiator handshake stream handler with liveness and application-stream hooks.
     *
     * @param localIdentity         local node identity
     * @param expectedRemoteNodeId  expected remote node identifier
     * @param transcript            handshake transcript
     * @param localProof            local handshake proof
     * @param replayGuard           replay guard
     * @param result                completion receiving the authenticated session
     * @param livenessConfiguration liveness settings
     * @param applicationHandler    optional application-stream handler
     * @return configured client handshake handler
     */
    public static ChannelHandler clientStreamHandler(NodeIdentity localIdentity, String expectedRemoteNodeId, HandshakeTranscript transcript, HandshakeProof localProof,
            ReplayGuard replayGuard, CompletableFuture<PeerSession> result, LivenessConfiguration livenessConfiguration, PeerSession.ApplicationStreamHandler applicationHandler) {
        return clientStreamHandler(localIdentity, expectedRemoteNodeId, List.of(ProtocolVersion.V1), transcript, localProof, replayGuard, result, livenessConfiguration,
                applicationHandler);
    }

    /**
     * Creates an initiator handshake stream handler with explicit protocol support, liveness settings, and an
     * application-stream hook.
     *
     * @param localIdentity         local node identity
     * @param expectedRemoteNodeId  expected remote node identifier
     * @param supportedVersions     supported protocol versions
     * @param transcript            handshake transcript
     * @param localProof            local handshake proof
     * @param replayGuard           replay guard
     * @param result                completion receiving the authenticated session
     * @param livenessConfiguration liveness settings
     * @param applicationHandler    optional application-stream handler
     * @return configured client handshake handler
     */
    public static ChannelHandler clientStreamHandler(NodeIdentity localIdentity, String expectedRemoteNodeId, List<ProtocolVersion> supportedVersions,
            HandshakeTranscript transcript, HandshakeProof localProof, ReplayGuard replayGuard, CompletableFuture<PeerSession> result,
            LivenessConfiguration livenessConfiguration, PeerSession.ApplicationStreamHandler applicationHandler) {
        return clientStreamHandler(localIdentity, expectedRemoteNodeId, supportedVersions, transcript, localProof, replayGuard, result, livenessConfiguration,
                applicationHandler, LinkCompatibility.CURRENT);
    }

    /**
     * Test seam: an initiator that states {@code compatibility} instead of this build's number.
     *
     * @param localIdentity         local node identity
     * @param expectedRemoteNodeId  expected remote node identifier
     * @param supportedVersions     supported protocol versions
     * @param transcript            handshake transcript
     * @param localProof            local handshake proof
     * @param replayGuard           replay guard
     * @param result                completion receiving the authenticated session
     * @param livenessConfiguration liveness settings
     * @param applicationHandler    optional application-stream handler
     * @param compatibility         the compatibility number to state
     * @return configured client handshake handler
     */
    static ChannelHandler clientStreamHandler(NodeIdentity localIdentity, String expectedRemoteNodeId, List<ProtocolVersion> supportedVersions, HandshakeTranscript transcript,
            HandshakeProof localProof, ReplayGuard replayGuard, CompletableFuture<PeerSession> result, LivenessConfiguration livenessConfiguration,
            PeerSession.ApplicationStreamHandler applicationHandler, int compatibility) {
        var state = new StreamState(localIdentity, expectedRemoteNodeId, supportedVersions, transcript, localProof, replayGuard, result, HandshakeRole.INITIATOR,
                livenessConfiguration, null, applicationHandler, compatibility);
        return streamInitializer(() -> state, HandshakeRole.INITIATOR);
    }

    /**
     * Creates the default client-side handler for application streams initiated by the peer.
     *
     * <p>The handler uses the authenticated state installed by the client control-stream handshake; it does not
     * establish or accept a session on its own.
     *
     * @return configured inbound application-stream handler
     */
    public static ChannelHandler clientApplicationStreamHandler() {
        return new ChannelInitializer<QuicStreamChannel>() {
            @Override
            protected void initChannel(QuicStreamChannel channel) {
                var state = channel.parent().attr(CLIENT_STATE).get();
                if (state == null || state.session == null || state.applicationHandler == null) {
                    channel.close();
                    return;
                }

                LengthPrefixedFrames.install(channel.pipeline(), ApplicationStreamCodec.MAX_FRAME_BYTES);
                channel.pipeline().addLast(new ClientApplicationStreamHandler(state));
            }
        };
    }

    // endregion

    // region Responder handlers

    /**
     * Creates a responder handshake stream handler with explicit protocol support and default liveness settings.
     *
     * @param localIdentity        local node identity
     * @param expectedRemoteNodeId expected remote node identifier
     * @param supportedVersions    supported protocol versions
     * @param replayGuard          replay guard
     * @param result               completion receiving the authenticated session
     * @return configured server handshake handler
     */
    public static ChannelHandler serverStreamHandler(NodeIdentity localIdentity, String expectedRemoteNodeId, List<ProtocolVersion> supportedVersions, ReplayGuard replayGuard,
            CompletableFuture<PeerSession> result) {
        return serverStreamHandler(localIdentity, expectedRemoteNodeId, supportedVersions, replayGuard, result, LivenessConfiguration.DEFAULT, null);
    }

    /**
     * Creates a responder handshake stream handler with liveness and application-stream hooks.
     *
     * @param localIdentity         local node identity
     * @param expectedRemoteNodeId  expected remote node identifier
     * @param supportedVersions     supported protocol versions
     * @param replayGuard           replay guard
     * @param result                completion receiving the authenticated session
     * @param livenessConfiguration liveness settings
     * @param applicationHandler    optional application-stream handler
     * @return configured server handshake handler
     */
    public static ChannelHandler serverStreamHandler(NodeIdentity localIdentity, String expectedRemoteNodeId, List<ProtocolVersion> supportedVersions, ReplayGuard replayGuard,
            CompletableFuture<PeerSession> result, LivenessConfiguration livenessConfiguration, PeerSession.ApplicationStreamHandler applicationHandler) {
        return serverStreamHandler(localIdentity, expectedRemoteNodeId, supportedVersions, replayGuard, result, livenessConfiguration, applicationHandler,
                LinkCompatibility.CURRENT);
    }

    /**
     * Test seam: a responder that states {@code compatibility} instead of this build's number.
     *
     * @param localIdentity         local node identity
     * @param expectedRemoteNodeId  expected remote node identifier
     * @param supportedVersions     supported protocol versions
     * @param replayGuard           replay guard
     * @param result                completion receiving the authenticated session
     * @param livenessConfiguration liveness settings
     * @param applicationHandler    optional application-stream handler
     * @param compatibility         the compatibility number to state
     * @return configured server handshake handler
     */
    static ChannelHandler serverStreamHandler(NodeIdentity localIdentity, String expectedRemoteNodeId, List<ProtocolVersion> supportedVersions, ReplayGuard replayGuard,
            CompletableFuture<PeerSession> result, LivenessConfiguration livenessConfiguration, PeerSession.ApplicationStreamHandler applicationHandler, int compatibility) {
        var state = new StreamState(localIdentity, expectedRemoteNodeId, supportedVersions, null, null, replayGuard, result, HandshakeRole.RESPONDER, livenessConfiguration, null,
                applicationHandler, compatibility);
        return streamInitializer(() -> state, HandshakeRole.RESPONDER);
    }

    /**
     * Creates a responder handshake handler that allocates independent completion state for each accepted QUIC
     * connection.
     *
     * <p>This is the multi-peer server seam. Each connection still has one control stream and uses the same identity,
     * replay, liveness, and application-stream validation as the fixed-result overloads; only the caller-owned
     * completion future is allocated per connection.
     *
     * @param localIdentity         local responder identity
     * @param expectedRemoteNodeId  expected remote node identifier, or {@code null}
     * @param supportedVersions     supported protocol versions
     * @param replayGuard           shared bounded replay guard
     * @param resultFactory         factory for one fresh connection completion
     * @param livenessConfiguration liveness settings
     * @param applicationHandler    optional application-stream handler
     * @return configured multi-peer server handshake handler
     */
    public static ChannelHandler serverStreamHandler(NodeIdentity localIdentity, String expectedRemoteNodeId, List<ProtocolVersion> supportedVersions, ReplayGuard replayGuard,
            Supplier<CompletableFuture<PeerSession>> resultFactory, LivenessConfiguration livenessConfiguration, PeerSession.ApplicationStreamHandler applicationHandler) {
        Objects.requireNonNull(resultFactory, "result factory");
        return streamInitializer(() -> new StreamState(localIdentity, expectedRemoteNodeId, supportedVersions, null, null, replayGuard,
                Objects.requireNonNull(resultFactory.get(), "result"), HandshakeRole.RESPONDER, livenessConfiguration, null, applicationHandler, LinkCompatibility.CURRENT),
                HandshakeRole.RESPONDER);
    }

    /**
     * Creates the invitation-accepting responder handshake stream handler.
     *
     * @param localIdentity         local node identity
     * @param expectedRemoteNodeId  expected remote node identifier
     * @param supportedVersions     supported protocol versions
     * @param replayGuard           replay guard
     * @param result                completion receiving the authenticated session
     * @param livenessConfiguration liveness settings
     * @param admission             invitation admission state
     * @param applicationHandler    optional application-stream handler
     * @return configured invitation handshake handler
     */
    public static ChannelHandler serverInvitationStreamHandler(NodeIdentity localIdentity, String expectedRemoteNodeId, List<ProtocolVersion> supportedVersions,
            ReplayGuard replayGuard, CompletableFuture<PeerSession> result, LivenessConfiguration livenessConfiguration, InvitationAdmission admission,
            PeerSession.ApplicationStreamHandler applicationHandler) {
        return streamInitializer(() -> new StreamState(localIdentity, expectedRemoteNodeId, supportedVersions, null, null, replayGuard, result, HandshakeRole.RESPONDER,
                livenessConfiguration, admission, applicationHandler, LinkCompatibility.CURRENT), HandshakeRole.RESPONDER);
    }

    // endregion

    // region Private helpers

    /**
     * Returns the stream initializer: a responder shares one state per connection, created by its first stream; an
     * initiator records its state on the connection for peer-initiated streams.
     *
     * @param stateFactory creates the connection's state
     * @param role         the local role
     * @return the initializer
     */
    private static ChannelHandler streamInitializer(Supplier<StreamState> stateFactory, HandshakeRole role) {
        return new ChannelInitializer<QuicStreamChannel>() {
            @Override
            protected void initChannel(QuicStreamChannel channel) {
                StreamState state;
                if (role == HandshakeRole.RESPONDER) {
                    synchronized (channel.parent()) {
                        var attribute = channel.parent().attr(SERVER_STATE);
                        state = attribute.get();
                        if (state == null) {
                            state = stateFactory.get();
                            attribute.set(state);
                        }
                    }
                } else {
                    state = stateFactory.get();
                    channel.parent().attr(CLIENT_STATE).setIfAbsent(state);
                }
                // A stream opened after the session is authenticated may carry a full application frame; one opened
                // before it may carry only a handshake frame, so an unauthenticated peer cannot make this side buffer
                // more than that
                var frameBound = state.session == null ? HandshakeEnvelope.MAX_BYTES : Math.max(HandshakeEnvelope.MAX_BYTES, ApplicationStreamCodec.MAX_FRAME_BYTES);
                LengthPrefixedFrames.install(channel.pipeline(), frameBound);
                channel.pipeline().addLast(new HandshakeStreamHandler(state, frameBound));
            }
        };
    }

    /**
     * Hands an inbound post-handshake stream to its owner. Closes the stream when no session is established, when the
     * first frame is not an application frame and demo work is not accepted, or when the owner rejects it. Only the
     * responder accepts demo-work streams.
     *
     * @param context        the stream
     * @param handler        the handler to replace
     * @param state          the connection's state
     * @param bytes          the first frame
     * @param acceptDemoWork whether a non-application frame is demo work
     */
    private static void routeInboundStream(ChannelHandlerContext context, ChannelHandler handler, StreamState state, byte[] bytes, boolean acceptDemoWork) {
        if (state.session == null) {
            context.close();
            return;
        }

        try {
            if (ApplicationStreamCodec.looksLike(bytes)) {
                ApplicationStreamTransport.accept(context, handler, state.session, state.applicationHandler, state.applicationStreams, bytes);
            } else if (acceptDemoWork) {
                DemoWorkTransport.accept(context, handler, state.session, state.demoRequests, state.demoStreams, bytes);
            } else {
                context.close();
            }
        } catch (RuntimeException exception) {
            context.close();
        }
    }

    // endregion

    // region Nested types

    /**
     * Processes peer-initiated application streams after client authentication.
     */
    private static final class ClientApplicationStreamHandler extends SimpleChannelInboundHandler<ByteBuf> {

        /**
         * The connection's state.
         */
        private final StreamState state;

        /**
         * Creates the handler.
         *
         * @param state the connection's state
         */
        private ClientApplicationStreamHandler(StreamState state) {
            this.state = state;
        }

        /**
         * Routes the stream by its first frame.
         *
         * @param context the stream
         * @param message the first frame
         */
        @Override
        protected void channelRead0(ChannelHandlerContext context, ByteBuf message) {
            var bytes = new byte[message.readableBytes()];
            message.readBytes(bytes);
            routeInboundStream(context, this, state, bytes, false);
        }
    }

    /**
     * Tracks bounded handshake state for one connection.
     */
    private static final class StreamState {

        /**
         * This node's identity.
         */
        private final NodeIdentity localIdentity;

        /**
         * The only peer accepted, or {@code null} for any.
         */
        private final String expectedRemoteNodeId;

        /**
         * Protocol versions this side offers.
         */
        private final List<ProtocolVersion> supportedVersions;

        /**
         * The initiator's proof, made before the stream opened; {@code null} for a responder.
         */
        private final HandshakeProof localProof;

        /**
         * Refuses replayed transcripts.
         */
        private final ReplayGuard replayGuard;

        /**
         * Completes with the first authenticated session.
         */
        private final CompletableFuture<PeerSession> result;

        /**
         * This side's role.
         */
        private final HandshakeRole localRole;

        /**
         * Liveness timing of the session.
         */
        private final LivenessConfiguration livenessConfiguration;

        /**
         * Handles application streams, or {@code null}.
         */
        private final PeerSession.ApplicationStreamHandler applicationHandler;

        /**
         * The compatibility number this side states and requires.
         */
        private final int compatibility;

        /**
         * The invitation admission, or {@code null} for a host without one.
         */
        private final InvitationAdmission admission;

        /**
         * Whether the control stream is claimed; lives for the whole connection.
         */
        private final AtomicBoolean controlClaimed = new AtomicBoolean();

        /**
         * Demo request IDs seen on the connection.
         */
        private final Set<UUID> demoRequests = ConcurrentHashMap.newKeySet();

        /**
         * Demo streams in use.
         */
        private final AtomicInteger demoStreams = new AtomicInteger();

        /**
         * Application streams in use.
         */
        private final AtomicInteger applicationStreams = new AtomicInteger();

        /**
         * The authenticated session, once established.
         */
        private volatile PeerSession session;

        /**
         * The transcript of the handshake attempt: given to an initiator, set by the control stream of a responder.
         */
        private HandshakeTranscript transcript;

        /**
         * The invitation reservation this attempt holds, settled when it completes or fails.
         */
        private InvitationAdmission.Reservation reservation;

        /**
         * Set when the peer was admitted as one coming back, with no capability and so no reservation.
         */
        private boolean returning;

        /**
         * Creates the state.
         *
         * @param localIdentity         this node's identity
         * @param expectedRemoteNodeId  the only accepted peer, or {@code null}
         * @param supportedVersions     offered versions
         * @param transcript            the initiator's transcript, or {@code null}
         * @param localProof            the initiator's proof, or {@code null}
         * @param replayGuard           the replay guard
         * @param result                completes with the session
         * @param localRole             this side's role
         * @param livenessConfiguration liveness timing
         * @param admission             the admission, or {@code null}
         * @param applicationHandler    the application handler, or {@code null}
         * @param compatibility         the compatibility number
         */
        private StreamState(NodeIdentity localIdentity, String expectedRemoteNodeId, List<ProtocolVersion> supportedVersions, HandshakeTranscript transcript,
                HandshakeProof localProof, ReplayGuard replayGuard, CompletableFuture<PeerSession> result, HandshakeRole localRole, LivenessConfiguration livenessConfiguration,
                InvitationAdmission admission, PeerSession.ApplicationStreamHandler applicationHandler, int compatibility) {
            this.compatibility = compatibility;
            this.localIdentity = Objects.requireNonNull(localIdentity, "local identity");
            this.expectedRemoteNodeId = expectedRemoteNodeId;
            this.supportedVersions = List.copyOf(supportedVersions);
            this.transcript = transcript;
            this.localProof = localProof;
            this.replayGuard = Objects.requireNonNull(replayGuard, "replay guard");
            this.result = Objects.requireNonNull(result, "result");
            this.localRole = Objects.requireNonNull(localRole, "local role");
            this.livenessConfiguration = Objects.requireNonNull(livenessConfiguration, "liveness configuration");
            this.admission = admission;
            this.applicationHandler = applicationHandler;
        }
    }

    /**
     * Processes authenticated handshake frames on a Netty stream.
     */
    private static final class HandshakeStreamHandler extends SimpleChannelInboundHandler<ByteBuf> {

        /**
         * The connection's state.
         */
        private final StreamState state;

        /**
         * Largest accepted frame.
         */
        private final int frameBound;

        /**
         * Whether this side's envelope was sent.
         */
        private boolean sent;

        /**
         * Creates the handler.
         *
         * @param state      the connection's state
         * @param frameBound largest accepted frame
         */
        private HandshakeStreamHandler(StreamState state, int frameBound) {
            this.state = state;
            this.frameBound = frameBound;
        }

        /**
         * Sends the initiator's envelope as soon as the stream opens.
         *
         * @param context the stream
         * @throws Exception when the next handler fails
         */
        @Override
        public void channelActive(ChannelHandlerContext context) throws Exception {
            if (state.localRole == HandshakeRole.INITIATOR) {
                send(context, state.localProof);
            }
            super.channelActive(context);
        }

        /**
         * Runs the handshake on the peer's envelope, or routes a post-handshake stream.
         *
         * @param context the stream
         * @param message the frame
         */
        @Override
        protected void channelRead0(ChannelHandlerContext context, ByteBuf message) {
            try {
                var bytes = LengthPrefixedFrames.read(message, frameBound, "handshake frame exceeds supported bound");
                if (isPostHandshakeStream(bytes)) {
                    routeInboundStream(context, this, state, bytes, true);
                    return;
                }

                claimControlStream();
                var envelope = decodePeerEnvelope(bytes);
                state.transcript = negotiateTranscript(envelope);
                reserveAdmission();
                checkIdentities();
                if (state.localRole == HandshakeRole.RESPONDER) {
                    var proof = SessionAuthenticator.createProof(state.localIdentity, state.transcript, state.localRole);
                    send(context, proof);
                    complete(context, proof, envelope.proof());
                } else {
                    complete(context, state.localProof, envelope.proof());
                }
            } catch (Exception exception) {
                fail(context, exception);
            }
        }

        /**
         * Fails the handshake.
         *
         * @param context the stream
         * @param cause   the failure
         */
        @Override
        public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
            fail(context, cause);
        }

        /**
         * Returns whether a responder stream is not a handshake frame once the control stream is claimed.
         *
         * @param bytes the first frame
         * @return whether the stream is an application or demo stream
         */
        private boolean isPostHandshakeStream(byte[] bytes) {
            return state.localRole == HandshakeRole.RESPONDER && state.controlClaimed.get() && !HandshakeEnvelope.looksLike(bytes);
        }

        /**
         * Claims the responder's single control stream.
         *
         * @throws HandshakeException {@code DUPLICATE_CONTROL_STREAM} when it is already claimed
         */
        private void claimControlStream() throws HandshakeException {
            if (state.localRole == HandshakeRole.RESPONDER && !state.controlClaimed.compareAndSet(false, true)) {
                throw new HandshakeException(HandshakeFailureCode.DUPLICATE_CONTROL_STREAM);
            }
        }

        /**
         * Decodes the peer's envelope, refusing a failure frame, another compatibility number or the wrong role.
         *
         * @param bytes the frame
         * @return the envelope
         * @throws Exception when the peer failed, is incompatible, or the envelope is malformed
         */
        private HandshakeEnvelope decodePeerEnvelope(byte[] bytes) throws Exception {
            if (HandshakeFailure.looksLike(bytes)) {
                throw HandshakeFailure.decode(bytes).exception(state.compatibility);
            }

            // Before the envelope is parsed: a build with another number may have another layout
            var remote = HandshakeEnvelope.peekCompatibility(bytes);
            if (remote >= 0 && remote != state.compatibility) {
                throw new HandshakeException(state.compatibility, remote);
            }

            var envelope = HandshakeEnvelope.decode(bytes);
            if (envelope.role() != state.localRole.opposite()) {
                throw new HandshakeException(HandshakeFailureCode.MALFORMED_HANDSHAKE);
            }

            return envelope;
        }

        /**
         * Checks the envelope's transcript uses the negotiated version and, for an initiator, is this side's own.
         *
         * @param envelope the peer's envelope
         * @return the transcript
         * @throws HandshakeException {@code UNSUPPORTED_PROTOCOL_VERSION} when no version is common or the transcript
         *                            differs
         */
        private HandshakeTranscript negotiateTranscript(HandshakeEnvelope envelope) throws HandshakeException {
            ProtocolVersion selected;
            try {
                selected = ProtocolVersion.negotiate(state.supportedVersions, envelope.supportedVersions());
            } catch (IllegalArgumentException exception) {
                throw new HandshakeException(HandshakeFailureCode.UNSUPPORTED_PROTOCOL_VERSION);
            }
            var transcript = envelope.transcript();
            if (!transcript.version().equals(selected) || state.transcript != null && !Arrays.equals(transcript.encoded(), state.transcript.encoded())) {
                throw new HandshakeException(HandshakeFailureCode.UNSUPPORTED_PROTOCOL_VERSION);
            }

            return transcript;
        }

        /**
         * Reserves the invitation, or admits a returning peer, when this host has an admission.
         *
         * @throws HandshakeException {@code HANDSHAKE_REPLAY_REJECTED} when neither the capability nor the returning
         *                            rule admits the peer
         */
        private void reserveAdmission() throws HandshakeException {
            if (state.admission == null) {
                return;
            }

            // A peer coming back carries no capability (its first session used it up); the admission decides whether this
            // node ID may. Everything else needs the invitation
            if (state.transcript.invitationCapability().length == 0) {
                if (!state.admission.admitsReturning(state.transcript.nodeId(state.localRole.opposite()))) {
                    throw new HandshakeException(HandshakeFailureCode.HANDSHAKE_REPLAY_REJECTED);
                }

                state.returning = true;
                return;
            }

            state.reservation = state.admission.reserve(state.transcript).orElseThrow(() -> new HandshakeException(HandshakeFailureCode.HANDSHAKE_REPLAY_REJECTED));
        }

        /**
         * Checks the transcript names the expected peer and this node's own identity.
         *
         * @throws HandshakeException {@code IDENTITY_MISMATCH} when it does not
         */
        private void checkIdentities() throws HandshakeException {
            var remoteRole = state.localRole.opposite();
            if (state.expectedRemoteNodeId != null && !state.expectedRemoteNodeId.equals(state.transcript.nodeId(remoteRole))) {
                throw new HandshakeException(HandshakeFailureCode.IDENTITY_MISMATCH);
            }

            if (!state.localIdentity.nodeId().equals(state.transcript.nodeId(state.localRole))
                    || !Arrays.equals(state.localIdentity.publicKeyEncoded(), state.transcript.publicKeyEncoded(state.localRole))) {
                throw new HandshakeException(HandshakeFailureCode.IDENTITY_MISMATCH);
            }
        }

        /**
         * Sends this side's envelope once.
         *
         * @param context the stream
         * @param proof   this side's proof
         */
        private void send(ChannelHandlerContext context, HandshakeProof proof) {
            if (sent) {
                throw new IllegalStateException("duplicate handshake send");
            }

            sent = true;
            var envelope = HandshakeEnvelope.create(state.localRole, state.compatibility, state.supportedVersions, state.transcript, proof);
            context.writeAndFlush(Unpooled.wrappedBuffer(envelope.encoded())).addListener(future -> {
                if (!future.isSuccess()) {
                    fail(context, future.cause());
                }
            });
        }

        /**
         * Verifies both proofs, settles the admission, and turns this stream into the control stream.
         *
         * @param context     the stream
         * @param localProof  this side's proof
         * @param remoteProof the peer's proof
         * @throws Exception {@code HANDSHAKE_REPLAY_REJECTED} for a replay or a peer no longer admitted,
         *                   {@code IDENTITY_PROOF_INVALID} for an invalid proof
         */
        private void complete(ChannelHandlerContext context, HandshakeProof localProof, HandshakeProof remoteProof) throws Exception {
            if (localProof == null) {
                throw new IllegalStateException("local proof is missing");
            }

            try {
                var session = SessionAuthenticator.establish(state.localIdentity, state.expectedRemoteNodeId, state.transcript, localProof, remoteProof, state.replayGuard,
                        Instant.now());
                var ready = state.result;
                if (state.returning) {
                    // The proofs have verified the identity; the rule is asked again so that a peer removed since the claim
                    // was read is refused. The shared result belongs to the first session
                    if (!state.admission.admitsReturning(session.remoteNodeId())) {
                        throw new IllegalStateException("returning peer is no longer admitted");
                    }

                    ready = new CompletableFuture<>();
                    ready.thenAccept(state.admission::returned);
                } else if (state.admission != null) {
                    state.admission.authenticated(state.reservation);
                }
                state.session = session;
                var control = NettyControlStream.create(session, ready, () -> state.controlClaimed.set(true), state.livenessConfiguration);
                context.pipeline().replace(this, CONTROL_HANDLER, control);
                control.channelActive(context);
            } catch (IllegalStateException exception) {
                throw new HandshakeException(HandshakeFailureCode.HANDSHAKE_REPLAY_REJECTED);
            } catch (IllegalArgumentException exception) {
                throw new HandshakeException(HandshakeFailureCode.IDENTITY_PROOF_INVALID);
            }
        }

        /**
         * Releases this attempt's reservation, reports the failure, and tells the peer before closing.
         *
         * @param context the stream
         * @param failure the failure
         */
        private void fail(ChannelHandlerContext context, Throwable failure) {
            // At most once, and only the reservation this connection holds: the admission is shared, so a repeated failure
            // here must not free a later connection's reservation
            var held = state.reservation;
            if (held != null) {
                state.reservation = null;
                state.admission.releaseBeforeAuthentication(held);
            }
            var exception = failure instanceof HandshakeException value ? value : new HandshakeException(HandshakeFailureCode.MALFORMED_HANDSHAKE);
            // Invitation admission is per-attempt: a malformed or wrong-capability connection must not terminate the
            // host's shared wait for the real joiner
            if (state.admission == null) {
                state.result.completeExceptionally(exception);
            } else if (exception.mismatch() != null) {
                state.admission.incompatiblePeer(exception.mismatch());
            }
            if (!context.channel().isOpen()) {
                return;
            }

            var frame = exception.code() == HandshakeFailureCode.INCOMPATIBLE_VERSION ? HandshakeFailure.incompatible(state.compatibility) : HandshakeFailure.create(exception.code());
            context.writeAndFlush(Unpooled.wrappedBuffer(frame.encoded())).addListener(_ -> context.close());
        }
    }

    // endregion
}
