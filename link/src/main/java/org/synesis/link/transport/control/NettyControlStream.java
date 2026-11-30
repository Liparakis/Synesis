package org.synesis.link.transport.control;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.synesis.link.demo.DemoWorkRequest;
import org.synesis.link.demo.DemoWorkResult;
import org.synesis.link.protocol.HandshakeException;
import org.synesis.link.protocol.HandshakeFailureCode;
import org.synesis.link.session.LivenessConfiguration;
import org.synesis.link.session.LivenessEventDispatcher;
import org.synesis.link.session.LivenessListener;
import org.synesis.link.session.LivenessMetrics;
import org.synesis.link.session.LivenessScheduler;
import org.synesis.link.session.LivenessState;
import org.synesis.link.session.LivenessTracker;
import org.synesis.link.session.PeerSession;
import org.synesis.link.session.SessionCloseReason;

/**
 * Internal bounded control-stream owner, heartbeat loop, and close state machine.
 *
 * <p>The session becomes usable only after both sides exchanged CONTROL_READY for this session. Every malformed or
 * out-of-order message fails the session closed with a PROTOCOL_ERROR; the terminal completion is signalled exactly
 * once, whichever way the stream ends. All protocol state is touched on the stream's event loop.
 */
@SuppressWarnings("resource")
public final class NettyControlStream extends SimpleChannelInboundHandler<ByteBuf> implements PeerSession.ControlBinding, PeerSession.DemoWorkBinding,
        PeerSession.ApplicationStreamBinding {

    // region Constants

    /**
     * Maximum graceful-close wait before the control stream is forced closed.
     */
    static final int MAX_CLOSE_MILLIS = 2_000;

    /**
     * The sequence that means none was sent, acknowledged or received yet.
     */
    private static final long NO_SEQUENCE = -1;

    /**
     * The next-sequence value once the sequence space is used up.
     */
    private static final long EXHAUSTED = -1;

    /**
     * The metrics of a stream whose liveness has not started.
     */
    private static final LivenessMetrics NO_METRICS = new LivenessMetrics(0, 0, 0, 0, 0, Duration.ZERO, Duration.ZERO, 0, 0, 0, 0, 0);

    /**
     * The failure message of a frame longer than {@link ControlFrame#MAX_FRAME}.
     */
    private static final String OVERSIZED = "frame too large";

    // endregion

    // region Fields

    /**
     * The authenticated session.
     */
    private final PeerSession session;

    /**
     * Completes when the control stream becomes ready.
     */
    private final CompletableFuture<PeerSession> established;

    /**
     * Claims the session's single control stream.
     */
    private final Runnable claim;

    /**
     * The session ID every payload must carry.
     */
    private final UUID sessionId;

    /**
     * Timing of the heartbeat loop.
     */
    private final LivenessConfiguration livenessConfiguration;

    /**
     * Whether the peer's CONTROL_READY was accepted.
     */
    private final AtomicBoolean ready = new AtomicBoolean();

    /**
     * Whether this side asked for a graceful close.
     */
    private final AtomicBoolean goodbyeSent = new AtomicBoolean();

    /**
     * Whether the terminal completion was signalled.
     */
    private final AtomicBoolean terminalOnce = new AtomicBoolean();

    /**
     * The first close reason selected.
     */
    private final AtomicReference<SessionCloseReason> reason = new AtomicReference<>();

    /**
     * Demo streams in use.
     */
    private final AtomicInteger activeDemoStreams = new AtomicInteger();

    /**
     * Application streams in use.
     */
    private final AtomicInteger activeApplicationStreams = new AtomicInteger();

    /**
     * Completes once when the stream ends.
     */
    private final CompletableFuture<Void> terminal = new CompletableFuture<>();

    /**
     * Delivers liveness transitions off the event loop.
     */
    private final EventDispatcher events = new EventDispatcher();

    /**
     * The stream context, once active.
     */
    private ChannelHandlerContext context;

    /**
     * The liveness tracker, once ready.
     */
    private LivenessTracker liveness;

    /**
     * The next heartbeat sequence, or {@link #EXHAUSTED}.
     */
    private long nextHeartbeatSequence;

    /**
     * The highest heartbeat sequence sent.
     */
    private long highestSentSequence = NO_SEQUENCE;

    /**
     * The highest heartbeat sequence the peer acknowledged.
     */
    private long highestAcknowledgedSequence = NO_SEQUENCE;

    /**
     * The highest heartbeat sequence received from the peer.
     */
    private long highestReceivedSequence = NO_SEQUENCE;

    /**
     * The marker of the last heartbeat sent, echoed by its acknowledgement.
     */
    private long lastHeartbeatMarker;

    // endregion

    // region Constructors

    /**
     * Creates the owner.
     *
     * @param session               authenticated session
     * @param established           completes when ready
     * @param claim                 claims the control stream
     * @param livenessConfiguration heartbeat timing
     */
    private NettyControlStream(PeerSession session, CompletableFuture<PeerSession> established, Runnable claim, LivenessConfiguration livenessConfiguration) {
        this.session = session;
        this.established = established;
        this.claim = claim;
        this.sessionId = session.sessionId();
        this.livenessConfiguration = livenessConfiguration;
    }

    /**
     * Creates the bounded Netty control-stream owner for an authenticated Link session.
     *
     * @param session               authenticated Link session
     * @param established           completion signaled when the control stream becomes ready
     * @param claim                 callback claiming the session's control stream
     * @param livenessConfiguration liveness settings for the heartbeat loop
     * @return configured control-stream owner
     */
    public static NettyControlStream create(PeerSession session, CompletableFuture<PeerSession> established, Runnable claim, LivenessConfiguration livenessConfiguration) {
        return new NettyControlStream(session, established, claim, livenessConfiguration);
    }

    // endregion

    // region Netty events

    /**
     * Sends this side's CONTROL_READY.
     *
     * @param context the stream
     */
    @Override
    public void channelActive(ChannelHandlerContext context) {
        this.context = context;
        write(ControlFrame.of(ControlMessageType.CONTROL_READY, SessionPayload.ready(sessionId)));
    }

    /**
     * Dispatches one control frame; any failure to parse it fails the session.
     *
     * @param context the stream
     * @param message the frame
     */
    @Override
    protected void channelRead0(ChannelHandlerContext context, ByteBuf message) {
        try {
            var frame = ControlFrame.decode(LengthPrefixedFrames.read(message, ControlFrame.MAX_FRAME, OVERSIZED));
            switch (frame.type) {
                case CONTROL_READY -> receiveReady(frame.payload);
                case GOODBYE -> receiveGoodbye(frame.payload);
                case GOODBYE_ACK -> receiveGoodbyeAck(frame.payload);
                case PROTOCOL_ERROR -> receiveProtocolError(frame.payload);
                case HEARTBEAT -> receiveHeartbeat(frame.payload);
                case HEARTBEAT_ACK -> receiveHeartbeatAck(frame.payload);
            }
        } catch (Exception exception) {
            protocolFailure(ControlErrorCode.MALFORMED_FRAME);
        }
    }

    /**
     * Records the close and signals the terminal completion.
     *
     * @param context the stream
     */
    @Override
    public void channelInactive(ChannelHandlerContext context) {
        if (reason.get() == null) {
            setReason(SessionCloseReason.TRANSPORT_CLOSED);
        }
        if (liveness != null && !livenessState().equals(LivenessState.EXPIRED)) {
            stopLiveness(LivenessState.FAILED);
        }
        if (!established.isDone()) {
            established.completeExceptionally(new HandshakeException(HandshakeFailureCode.MALFORMED_HANDSHAKE));
        }
        finishTerminal();
    }

    /**
     * Ends the session as a protocol failure.
     *
     * @param context the stream
     * @param cause   the failure
     */
    @Override
    public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
        setReason(SessionCloseReason.PROTOCOL_ERROR);
        stopLiveness(LivenessState.CLOSED_BY_PROTOCOL);
        finishTerminal();
        context.close();
    }

    // endregion

    // region Control binding

    /**
     * Reports whether the peer's CONTROL_READY was accepted.
     *
     * @return whether the session is ready
     */
    @Override
    public boolean isReady() {
        return ready.get();
    }

    /**
     * Returns this stream as the demo binding.
     *
     * @return this
     */
    @Override
    public PeerSession.DemoWorkBinding demoWorkBinding() {
        return this;
    }

    /**
     * Returns this stream as the application binding.
     *
     * @return this
     */
    @Override
    public PeerSession.ApplicationStreamBinding applicationStreamBinding() {
        return this;
    }

    /**
     * Opens one demo stream on a live session.
     *
     * @param request the request
     * @return the correlated result, or the failure
     */
    @Override
    public CompletionStage<DemoWorkResult> request(DemoWorkRequest request) {
        if (!isReady() || terminal.isDone()) {
            return CompletableFuture.failedFuture(new IllegalStateException("demo work requires a live control stream"));
        }

        return DemoWorkTransport.open(context, request, activeDemoStreams);
    }

    /**
     * Opens one application stream on a live session.
     *
     * @param payload the request payload
     * @return the response payload, or the failure
     */
    @Override
    public CompletionStage<byte[]> exchange(byte[] payload) {
        if (!isReady() || terminal.isDone()) {
            return CompletableFuture.failedFuture(new IllegalStateException("application stream requires a live control stream"));
        }

        return ApplicationStreamTransport.open(context, payload, activeApplicationStreams);
    }

    /**
     * Sends GOODBYE once and closes the stream when the peer acknowledges it or after {@link #MAX_CLOSE_MILLIS}.
     *
     * @param closeReason the close reason
     * @return the terminal completion
     */
    @Override
    public CompletionStage<Void> closeGracefully(SessionCloseReason closeReason) {
        if (!goodbyeSent.compareAndSet(false, true)) {
            return terminal;
        }

        setReason(Objects.requireNonNull(closeReason, "close reason"));
        stopLiveness(LivenessState.CLOSED_GRACEFULLY);
        if (context == null) {
            closeTransport();
            return terminal;
        }

        Runnable close = () -> {
            if (!terminal.isDone() && context.channel().isOpen()) {
                write(ControlFrame.of(ControlMessageType.GOODBYE, SessionPayload.goodbye(sessionId, closeReason)));
                context.executor().schedule(this::closeTransport, MAX_CLOSE_MILLIS, TimeUnit.MILLISECONDS);
            } else {
                closeTransport();
            }
        };
        if (context.executor().inEventLoop()) {
            close.run();
        } else {
            context.executor().execute(close);
        }
        return terminal;
    }

    /**
     * Returns the terminal completion.
     *
     * @return completes once when the stream ends
     */
    @Override
    public CompletionStage<Void> terminalCompletion() {
        return terminal;
    }

    /**
     * Returns the first close reason.
     *
     * @return the reason, or {@code null} while open
     */
    @Override
    public SessionCloseReason closeReason() {
        return reason.get();
    }

    /**
     * Returns the liveness state.
     *
     * @return the state, {@link LivenessState#CONNECTING} before ready
     */
    @Override
    public LivenessState livenessState() {
        return liveness == null ? LivenessState.CONNECTING : liveness.state();
    }

    /**
     * Returns the heartbeat timing.
     *
     * @return the configuration
     */
    @Override
    public LivenessConfiguration livenessConfiguration() {
        return livenessConfiguration;
    }

    /**
     * Returns the liveness metrics.
     *
     * @return the metrics, all zero before ready
     */
    @Override
    public LivenessMetrics livenessMetrics() {
        return liveness == null ? NO_METRICS : liveness.metrics();
    }

    /**
     * Adds a liveness listener once liveness has started.
     *
     * @param listener the listener
     */
    @Override
    public void addLivenessListener(LivenessListener listener) {
        if (liveness != null) {
            liveness.addListener(listener);
        }
    }

    /**
     * Removes a liveness listener.
     *
     * @param listener the listener
     */
    @Override
    public void removeLivenessListener(LivenessListener listener) {
        if (liveness != null) {
            liveness.removeListener(listener);
        }
    }

    // endregion

    // region Receiving

    /**
     * Accepts the peer's CONTROL_READY once, claims the control stream and starts liveness.
     *
     * @param payload the payload
     * @throws HandshakeException when the payload is malformed or names another session
     */
    private void receiveReady(byte[] payload) throws HandshakeException {
        if (SessionPayload.readyMaximumPayload(payload, sessionId) != ControlFrame.MAX_PAYLOAD || !ready.compareAndSet(false, true)) {
            protocolFailure(ControlErrorCode.ILLEGAL_STATE);
            return;
        }

        claim.run();
        session.attachControl(this);
        startLiveness();
        established.complete(session);
    }

    /**
     * Acknowledges a heartbeat, refusing one that acknowledges what was never sent or skips a sequence.
     *
     * @param payload the payload
     */
    private void receiveHeartbeat(byte[] payload) {
        try {
            var heartbeat = HeartbeatMessage.decode(payload, sessionId, false);
            if (heartbeat.relatedSequence() > highestSentSequence || heartbeat.sequence() > highestReceivedSequence + 1 && highestReceivedSequence != Long.MAX_VALUE) {
                protocolFailure(ControlErrorCode.INVALID_HEARTBEAT);
                return;
            }

            var newest = heartbeat.sequence() > highestReceivedSequence;
            if (newest) {
                highestReceivedSequence = heartbeat.sequence();
            }
            if (liveness != null) {
                liveness.recordHeartbeatReceived(newest);
                if (newest) {
                    liveness.validPeerActivity();
                }
            }
            var acknowledgement = HeartbeatMessage.acknowledgement(sessionId, heartbeat.sequence(), highestReceivedSequence, heartbeat.marker());
            write(ControlFrame.of(ControlMessageType.HEARTBEAT_ACK, acknowledgement.encoded()));
        } catch (IllegalArgumentException exception) {
            protocolFailure(ControlErrorCode.INVALID_HEARTBEAT);
        }
    }

    /**
     * Records a heartbeat acknowledgement, and the round trip when it echoes the last heartbeat.
     *
     * @param payload the payload
     */
    private void receiveHeartbeatAck(byte[] payload) {
        try {
            var acknowledgement = HeartbeatMessage.decode(payload, sessionId, true);
            if (acknowledgement.sequence() > highestSentSequence) {
                protocolFailure(ControlErrorCode.INVALID_HEARTBEAT);
                return;
            }

            var newest = acknowledgement.sequence() > highestAcknowledgedSequence;
            if (newest) {
                highestAcknowledgedSequence = acknowledgement.sequence();
            }
            if (liveness == null) {
                return;
            }

            liveness.recordAcknowledged(newest);
            if (newest) {
                liveness.validPeerActivity();
                if (acknowledgement.sequence() == highestSentSequence && acknowledgement.marker() == lastHeartbeatMarker) {
                    liveness.recordRtt(Math.max(0, System.nanoTime() - acknowledgement.marker()));
                }
            }
        } catch (IllegalArgumentException exception) {
            protocolFailure(ControlErrorCode.INVALID_HEARTBEAT);
        }
    }

    /**
     * Acknowledges the peer's GOODBYE and closes.
     *
     * @param payload the payload
     * @throws HandshakeException when the payload is malformed or names another session
     */
    private void receiveGoodbye(byte[] payload) throws HandshakeException {
        if (SessionPayload.goodbyeReason(payload, sessionId) == null) {
            protocolFailure(ControlErrorCode.MALFORMED_FRAME);
            return;
        }

        if (terminal.isDone()) {
            return;
        }

        if (!ready.get()) {
            protocolFailure(ControlErrorCode.ILLEGAL_STATE);
            return;
        }

        setReason(SessionCloseReason.REMOTE_REQUEST);
        stopLiveness(LivenessState.CLOSED_BY_PEER);
        write(ControlFrame.of(ControlMessageType.GOODBYE_ACK, SessionPayload.acknowledgement(sessionId)));
        closeTransport();
    }

    /**
     * Closes after the peer acknowledged this side's GOODBYE.
     *
     * @param payload the payload
     * @throws HandshakeException when the payload is malformed or names another session
     */
    private void receiveGoodbyeAck(byte[] payload) throws HandshakeException {
        SessionPayload.requireAcknowledgement(payload, sessionId);
        if (!goodbyeSent.get()) {
            protocolFailure(ControlErrorCode.ILLEGAL_STATE);
            return;
        }

        closeTransport();
    }

    /**
     * Closes after the peer reported a protocol error.
     *
     * @param payload the payload
     * @throws HandshakeException when the payload is malformed, names another session or carries an unknown code
     */
    private void receiveProtocolError(byte[] payload) throws HandshakeException {
        SessionPayload.requireProtocolError(payload, sessionId);
        setReason(SessionCloseReason.PROTOCOL_ERROR);
        stopLiveness(LivenessState.CLOSED_BY_PROTOCOL);
        closeTransport();
    }

    // endregion

    // region Liveness

    /**
     * Starts the liveness tracker on the stream's event loop.
     */
    private void startLiveness() {
        LivenessScheduler scheduler = (action, delay) -> {
            var future = context.executor().schedule(action, delay.toNanos(), TimeUnit.NANOSECONDS);
            return () -> future.cancel(false);
        };
        liveness = new LivenessTracker(livenessConfiguration, System::nanoTime, scheduler, new LivenessTracker.Sink() {
            @Override
            public void heartbeatDue() {
                sendHeartbeat();
            }

            @Override
            public void expired() {
                expireFromLiveness();
            }
        }, null, events);
        liveness.start();
    }

    /**
     * Sends the next heartbeat, failing the session once the sequence space is used up.
     */
    private void sendHeartbeat() {
        if (liveness == null || !liveness.isRunning() || terminal.isDone() || !ready.get()) {
            return;
        }

        if (nextHeartbeatSequence == EXHAUSTED) {
            protocolFailure(ControlErrorCode.HEARTBEAT_SEQUENCE_EXHAUSTED);
            return;
        }

        var sequence = nextHeartbeatSequence;
        nextHeartbeatSequence = sequence == Long.MAX_VALUE ? EXHAUSTED : sequence + 1;
        var marker = Math.max(0, System.nanoTime());
        lastHeartbeatMarker = marker;
        highestSentSequence = sequence;
        var write = write(ControlFrame.of(ControlMessageType.HEARTBEAT, HeartbeatMessage.heartbeat(sessionId, sequence, highestReceivedSequence, marker).encoded()));
        if (write == null) {
            liveness.recordSendFailure();
            return;
        }

        liveness.recordHeartbeatSent();
        write.addListener(future -> {
            if (!future.isSuccess() && liveness != null) {
                liveness.recordSendFailure();
            }
        });
    }

    /**
     * Closes a session whose peer went silent for too long.
     */
    private void expireFromLiveness() {
        if (terminal.isDone() || reason.get() != null) {
            return;
        }

        setReason(SessionCloseReason.LIVENESS_EXPIRED);
        closeTransport();
    }

    /**
     * Stops liveness in a terminal state, once it has started.
     *
     * @param state the terminal state
     */
    private void stopLiveness(LivenessState state) {
        if (liveness != null) {
            liveness.stop(state);
        }
    }

    // endregion

    // region Private helpers

    /**
     * Fails the session: reports the error to the peer when the stream is open, then closes.
     *
     * @param code the error code
     */
    private void protocolFailure(ControlErrorCode code) {
        setReason(SessionCloseReason.PROTOCOL_ERROR);
        stopLiveness(LivenessState.CLOSED_BY_PROTOCOL);
        if (!established.isDone()) {
            established.completeExceptionally(new HandshakeException(HandshakeFailureCode.MALFORMED_HANDSHAKE));
        }
        if (isOpen()) {
            write(ControlFrame.of(ControlMessageType.PROTOCOL_ERROR, SessionPayload.protocolError(sessionId, code)));
            context.close();
        } else {
            finishTerminal();
        }
    }

    /**
     * Writes a frame when the stream is open.
     *
     * @param frame the frame
     * @return the write, or {@code null} when the stream is not open
     */
    private ChannelFuture write(ControlFrame frame) {
        return isOpen() ? context.writeAndFlush(Unpooled.wrappedBuffer(frame.encoded())) : null;
    }

    /**
     * Closes the stream, or signals the terminal completion when it is already closed.
     */
    private void closeTransport() {
        if (isOpen()) {
            context.close();
        } else {
            finishTerminal();
        }
    }

    /**
     * Returns whether the stream is active and open.
     *
     * @return whether frames can be written
     */
    private boolean isOpen() {
        return context != null && context.channel().isOpen();
    }

    /**
     * Signals the terminal completion once and stops the event dispatcher.
     */
    private void finishTerminal() {
        if (terminalOnce.compareAndSet(false, true)) {
            events.close();
            terminal.complete(null);
        }
    }

    /**
     * Selects the close reason unless one was selected already.
     *
     * @param value the reason
     */
    private void setReason(SessionCloseReason value) {
        reason.compareAndSet(null, value);
    }

    // endregion

    /**
     * Per-session bounded callback executor; it never becomes protocol backpressure.
     */
    private static final class EventDispatcher implements LivenessEventDispatcher {

        /**
         * Events queued at most; more are dropped.
         */
        private static final int QUEUE_CAPACITY = 32;

        /**
         * One daemon thread that ends a second after the queue drains.
         */
        private final ThreadPoolExecutor executor = new ThreadPoolExecutor(0, 1, 1, TimeUnit.SECONDS, new ArrayBlockingQueue<>(QUEUE_CAPACITY), runnable -> {
            var thread = new Thread(runnable, "synesis-link-liveness");
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());

        /**
         * Queues an event.
         *
         * @param action the event delivery
         * @return false when the queue is full or the dispatcher is closed
         */
        @Override
        public boolean dispatch(Runnable action) {
            try {
                executor.execute(action);
                return true;
            } catch (RejectedExecutionException exception) {
                return false;
            }
        }

        /**
         * Stops delivery.
         */
        private void close() {
            executor.shutdownNow();
        }
    }
}
