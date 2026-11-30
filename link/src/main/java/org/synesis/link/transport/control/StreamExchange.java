package org.synesis.link.transport.control;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.netty.handler.codec.quic.QuicStreamType;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import org.synesis.link.session.PeerSession;

/**
 * One bounded request and one reply over a bidirectional QUIC stream, shared by the application and demo-work streams.
 * The client holds a stream slot until the stream ends and gives up after {@link #OPERATION_TIMEOUT_MILLIS}; the
 * server answers once, within the same deadline, and closes.
 *
 * <p>The client ends its own half with a FIN right after the request, and both sides allow half-closure so that FIN
 * does not close the server before it replies. A QUIC peer returns a stream to the other side's stream limit only when
 * both halves have ended; a request half that is merely abandoned never ends, so every exchange used to cost one
 * stream for good and the connection refused new ones after {@code initialMaxStreamsBidirectional} (64).
 */
@SuppressWarnings("resource")
final class StreamExchange {

    // region Constants

    /**
     * Most exchanges one session runs at once, in each direction.
     */
    static final int MAX_STREAMS = 4;

    /**
     * Deadline of one exchange, in milliseconds.
     */
    static final int OPERATION_TIMEOUT_MILLIS = 5_000;

    // endregion

    // region Constructors

    /**
     * Not instantiable: the class holds static operations.
     */
    private StreamExchange() {
    }

    // endregion

    // region Exchanges

    /**
     * Takes one of the {@link #MAX_STREAMS} slots.
     *
     * @param active the session's slot counter
     * @return action releasing the slot at most once, or {@code null} when no slot is free
     */
    static Runnable acquire(AtomicInteger active) {
        if (active.incrementAndGet() > MAX_STREAMS) {
            active.decrementAndGet();
            return null;
        }

        var released = new AtomicBoolean();
        return () -> {
            if (released.compareAndSet(false, true)) {
                active.decrementAndGet();
            }
        };
    }

    /**
     * Opens a stream, sends the request frame, and completes with the decoded reply.
     *
     * @param controlContext the control stream, whose parent is the QUIC connection
     * @param active         the session's slot counter
     * @param label          stream kind named in failure messages
     * @param maxFrameBytes  largest unprefixed frame in either direction
     * @param request        produces the unprefixed request frame once the stream is active
     * @param reply          decodes the unprefixed reply frame
     * @param <R>            the reply type
     * @return the reply, or the failure
     */
    static <R> CompletionStage<R> open(ChannelHandlerContext controlContext, AtomicInteger active, String label, int maxFrameBytes, Supplier<byte[]> request,
            Function<byte[], R> reply) {
        var release = acquire(active);
        if (release == null) {
            return CompletableFuture.failedFuture(new IllegalStateException(label + " stream limit exceeded"));
        }

        if (!(controlContext.channel().parent() instanceof QuicChannel connection)) {
            release.run();
            return CompletableFuture.failedFuture(new IllegalStateException("QUIC connection is unavailable"));
        }

        var result = new CompletableFuture<R>();
        connection.createStream(QuicStreamType.BIDIRECTIONAL, new ChannelInitializer<QuicStreamChannel>() {
            @Override
            protected void initChannel(QuicStreamChannel channel) {
                channel.config().setOption(ChannelOption.ALLOW_HALF_CLOSURE, true);
                LengthPrefixedFrames.install(channel.pipeline(), maxFrameBytes);
                channel.pipeline().addLast(new ClientHandler<>(label, maxFrameBytes, request, reply, result, release));
            }
        }).addListener(future -> {
            if (!future.isSuccess()) {
                release.run();
                result.completeExceptionally(future.cause());
            }
        });
        return result;
    }

    /**
     * Takes a slot, replaces the bootstrap handler with the stream owner, and serves the first frame.
     *
     * @param context       the stream
     * @param oldHandler    the bootstrap handler to replace
     * @param handlerName   pipeline name of the stream owner
     * @param session       the authenticated session
     * @param active        the session's slot counter
     * @param label         stream kind named in failure messages
     * @param maxFrameBytes largest unprefixed frame
     * @param serve         maps the unprefixed request frame to the unprefixed reply frame
     * @param firstFrame    the already-read request frame
     */
    static void accept(ChannelHandlerContext context, ChannelHandler oldHandler, String handlerName, PeerSession session, AtomicInteger active, String label, int maxFrameBytes,
            Function<byte[], CompletionStage<byte[]>> serve, byte[] firstFrame) {
        var release = acquire(active);
        if (release == null) {
            context.close();
            return;
        }

        context.channel().config().setOption(ChannelOption.ALLOW_HALF_CLOSURE, true);
        var server = new ServerHandler(label, maxFrameBytes, session, serve, release);
        context.pipeline().replace(oldHandler, handlerName, server);
        server.respond(context, firstFrame);
    }

    // endregion

    // region Handlers

    /**
     * The client side: sends the request, half-closes, and completes with the one reply.
     *
     * @param <R> the reply type
     */
    static final class ClientHandler<R> extends SimpleChannelInboundHandler<ByteBuf> {

        /**
         * Stream kind named in failure messages.
         */
        private final String label;

        /**
         * Largest reply frame.
         */
        private final int maxFrameBytes;

        /**
         * Produces the request frame.
         */
        private final Supplier<byte[]> request;

        /**
         * Decodes the reply frame.
         */
        private final Function<byte[], R> reply;

        /**
         * Completes with the reply or the failure.
         */
        private final CompletableFuture<R> result;

        /**
         * Releases the stream slot.
         */
        private final Runnable release;

        /**
         * The exchange deadline, once the stream is active.
         */
        private ScheduledFuture<?> timeout;

        /**
         * Creates the handler.
         *
         * @param label         stream kind
         * @param maxFrameBytes largest reply frame
         * @param request       produces the request frame
         * @param reply         decodes the reply frame
         * @param result        completes with the reply
         * @param release       releases the stream slot
         */
        ClientHandler(String label, int maxFrameBytes, Supplier<byte[]> request, Function<byte[], R> reply, CompletableFuture<R> result, Runnable release) {
            this.label = label;
            this.maxFrameBytes = maxFrameBytes;
            this.request = request;
            this.reply = reply;
            this.result = result;
            this.release = release;
        }

        /**
         * Arms the deadline, then sends the request and ends this side's half.
         *
         * @param context the stream
         */
        @Override
        public void channelActive(ChannelHandlerContext context) {
            timeout = context.executor().schedule(() -> {
                if (result.completeExceptionally(new IllegalStateException(label + " stream timed out"))) {
                    context.close();
                }
            }, OPERATION_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
            context.writeAndFlush(Unpooled.wrappedBuffer(request.get())).addListener(QuicStreamChannel.SHUTDOWN_OUTPUT);
        }

        /**
         * Completes with the decoded reply and closes the stream.
         *
         * @param context the stream
         * @param message the reply frame
         */
        @Override
        protected void channelRead0(ChannelHandlerContext context, ByteBuf message) {
            try {
                result.complete(reply.apply(LengthPrefixedFrames.read(message, maxFrameBytes, label + " frame is oversized")));
            } catch (RuntimeException exception) {
                result.completeExceptionally(exception);
            }
            context.close();
        }

        /**
         * Releases the slot and fails a result the stream ended without.
         *
         * @param context the stream
         */
        @Override
        public void channelInactive(ChannelHandlerContext context) {
            if (timeout != null) {
                timeout.cancel(false);
            }
            release.run();
            if (!result.isDone()) {
                result.completeExceptionally(new IllegalStateException(label + " stream closed"));
            }
        }

        /**
         * Fails the result and closes the stream.
         *
         * @param context the stream
         * @param cause   the failure
         */
        @Override
        public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
            result.completeExceptionally(cause);
            context.close();
        }
    }

    /**
     * The server side: answers the first request once, within the deadline, on a usable session.
     */
    private static final class ServerHandler extends SimpleChannelInboundHandler<ByteBuf> {

        /**
         * Stream kind named in failure messages.
         */
        private final String label;

        /**
         * Largest request frame.
         */
        private final int maxFrameBytes;

        /**
         * The authenticated session.
         */
        private final PeerSession session;

        /**
         * Maps the request frame to the reply frame.
         */
        private final Function<byte[], CompletionStage<byte[]>> serve;

        /**
         * Releases the stream slot.
         */
        private final Runnable release;

        /**
         * Whether the one request was taken.
         */
        private boolean responded;

        /**
         * The reply deadline, once a request is served.
         */
        private ScheduledFuture<?> timeout;

        /**
         * Creates the handler.
         *
         * @param label         stream kind
         * @param maxFrameBytes largest request frame
         * @param session       the authenticated session
         * @param serve         maps the request to the reply
         * @param release       releases the stream slot
         */
        private ServerHandler(String label, int maxFrameBytes, PeerSession session, Function<byte[], CompletionStage<byte[]>> serve, Runnable release) {
            this.label = label;
            this.maxFrameBytes = maxFrameBytes;
            this.session = session;
            this.serve = serve;
            this.release = release;
        }

        /**
         * Serves a request frame.
         *
         * @param context the stream
         * @param message the request frame
         */
        @Override
        protected void channelRead0(ChannelHandlerContext context, ByteBuf message) {
            respond(context, LengthPrefixedFrames.read(message, maxFrameBytes, label + " frame is oversized"));
        }

        /**
         * Releases the slot.
         *
         * @param context the stream
         */
        @Override
        public void channelInactive(ChannelHandlerContext context) {
            if (timeout != null) {
                timeout.cancel(false);
            }
            release.run();
        }

        /**
         * Closes the stream.
         *
         * @param context the stream
         * @param cause   the failure
         */
        @Override
        public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
            context.close();
        }

        /**
         * Answers one request, closing the stream instead for a second request, an unusable session, a failing
         * service, or a reply that does not come within the deadline.
         *
         * @param context the stream
         * @param frame   the request frame
         */
        private void respond(ChannelHandlerContext context, byte[] frame) {
            if (responded || !session.isUsable()) {
                context.close();
                return;
            }

            responded = true;
            CompletionStage<byte[]> response;
            try {
                response = serve.apply(frame);
            } catch (RuntimeException exception) {
                response = null;
            }
            if (response == null) {
                context.close();
                return;
            }

            timeout = context.executor().schedule(() -> context.close(), OPERATION_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
            response.whenComplete((value, failure) -> context.executor().execute(() -> {
                if (failure != null || value == null) {
                    context.close();
                    return;
                }

                timeout.cancel(false);
                context.writeAndFlush(Unpooled.wrappedBuffer(value)).addListener(ChannelFutureListener.CLOSE);
            }));
        }
    }

    // endregion
}
