package org.synesis.link.onboarding;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.handler.codec.quic.QuicStreamType;
import io.netty.util.concurrent.Future;
import java.net.InetSocketAddress;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.synesis.link.candidate.CandidateCancellation;
import org.synesis.link.candidate.CandidatePair;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.link.protocol.HandshakeRole;
import org.synesis.link.protocol.HandshakeTranscript;
import org.synesis.link.session.ConnectionAttempt;
import org.synesis.link.session.LivenessConfiguration;
import org.synesis.link.session.PeerSession;
import org.synesis.link.session.ReplayGuard;
import org.synesis.link.session.SessionAuthenticator;
import org.synesis.link.transport.quic.NettySessionHandshake;

/**
 * Builds the initiator-side {@link ConnectionAttempt} that the candidate race runs per pair.
 *
 * <p>This is separate from {@link Onboarding} because both the legacy and compact join paths hand the same QUIC
 * connect, handshake-proof and cancellation behaviour to the candidate racer, and it needs none of the facade's state.
 * A cancelled attempt closes its connection however far it got, so it can never consume the invitation later.
 */
final class ClientQuicConnectionAttempt {

    // region Constructors

    /**
     * Not instantiable: the class holds one static factory.
     */
    private ClientQuicConnectionAttempt() {
    }

    // endregion

    // region Factory

    /**
     * Creates the attempt for one pair.
     *
     * @param identity           this node's identity
     * @param hostNodeId         the host's expected node ID
     * @param transcript         the handshake transcript
     * @param udp                the shared UDP channel to dial from
     * @param pair               the pair to dial
     * @param applicationHandler handles the host's application streams, or {@code null}
     * @param liveness           liveness timing of the session
     * @return the attempt
     */
    static ConnectionAttempt attempt(NodeIdentity identity, String hostNodeId, HandshakeTranscript transcript, Channel udp, CandidatePair pair,
            PeerSession.ApplicationStreamHandler applicationHandler, LivenessConfiguration liveness) {
        return new Attempt(identity, hostNodeId, transcript, udp, pair, applicationHandler, liveness);
    }

    // endregion

    /**
     * One QUIC dial and handshake.
     */
    private static final class Attempt implements ConnectionAttempt {

        /**
         * This node's identity.
         */
        private final NodeIdentity identity;

        /**
         * The host's expected node ID.
         */
        private final String hostNodeId;

        /**
         * The handshake transcript.
         */
        private final HandshakeTranscript transcript;

        /**
         * The shared UDP channel.
         */
        private final Channel udp;

        /**
         * The pair to dial.
         */
        private final CandidatePair pair;

        /**
         * Handles the host's application streams, or {@code null}.
         */
        private final PeerSession.ApplicationStreamHandler applicationHandler;

        /**
         * Liveness timing of the session.
         */
        private final LivenessConfiguration liveness;

        /**
         * Known from registration on, before the first packet leaves, so a connection still dialing can be closed.
         */
        private volatile Channel connection;

        /**
         * Whether the race gave up on this attempt.
         */
        private volatile boolean cancelled;

        /**
         * Creates the attempt.
         *
         * @param identity           this node's identity
         * @param hostNodeId         the host's expected node ID
         * @param transcript         the handshake transcript
         * @param udp                the shared UDP channel
         * @param pair               the pair to dial
         * @param applicationHandler application stream handler, or {@code null}
         * @param liveness           liveness timing
         */
        private Attempt(NodeIdentity identity, String hostNodeId, HandshakeTranscript transcript, Channel udp, CandidatePair pair,
                PeerSession.ApplicationStreamHandler applicationHandler, LivenessConfiguration liveness) {
            this.identity = identity;
            this.hostNodeId = hostNodeId;
            this.transcript = transcript;
            this.udp = udp;
            this.pair = pair;
            this.applicationHandler = applicationHandler;
            this.liveness = liveness;
        }

        /**
         * Dials the pair's remote endpoint and runs the initiator handshake on a new stream.
         *
         * @param cancellation cooperative race cancellation
         * @return the authenticated session, or the failure
         */
        @Override
        public CompletionStage<PeerSession> connect(CandidateCancellation cancellation) {
            var result = new CompletableFuture<PeerSession>();
            QuicChannel.newBootstrap(udp)
                    .handler(new ChannelInboundHandlerAdapter() {
                        @Override
                        public void handlerAdded(ChannelHandlerContext context) {
                            connection = context.channel();
                            if (cancelled) {
                                context.close();
                            }
                        }
                    })
                    .streamHandler(NettySessionHandshake.clientApplicationStreamHandler())
                    .remoteAddress(new InetSocketAddress(pair.remote().address(), pair.remote().port()))
                    .connect()
                    .addListener(future -> connected(future, result));
            return result;
        }

        /**
         * Closes the connection, whether it is dialing or connected.
         */
        @Override
        public void cancel() {
            cancelled = true;
            var dialing = connection;
            if (dialing != null) {
                dialing.close().addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
            }
        }

        /**
         * Starts the handshake once the QUIC connection is up.
         *
         * @param future the connect outcome
         * @param result completes with the session or the failure
         */
        private void connected(Future<?> future, CompletableFuture<PeerSession> result) {
            if (!future.isSuccess()) {
                result.completeExceptionally(future.cause());
                return;
            }

            var connected = (QuicChannel) future.getNow();
            // A race that gave up on this attempt dials again with the same transcript. Were this connection to get
            // through later, as when the host's firewall opens for the answer, its handshake would use up the
            // single-use invitation on a session nobody waits for, and the live attempt would be refused
            if (cancelled) {
                connected.close();
                result.completeExceptionally(new CancellationException("connection attempt cancelled"));
                return;
            }

            var established = new CompletableFuture<PeerSession>();
            try {
                var proof = SessionAuthenticator.createProof(identity, transcript, HandshakeRole.INITIATOR);
                connected.createStream(QuicStreamType.BIDIRECTIONAL,
                        NettySessionHandshake.clientStreamHandler(identity, hostNodeId, transcript, proof, new ReplayGuard(), established, liveness, applicationHandler));
                established.whenComplete((session, failure) -> {
                    if (failure == null) {
                        result.complete(session);
                    } else {
                        result.completeExceptionally(failure);
                    }
                });
            } catch (Exception exception) {
                result.completeExceptionally(exception);
            }
        }
    }
}
