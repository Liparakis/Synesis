package org.synesis.link.transport.quic;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * One pending datagram exchange on a UDP channel that Link's QUIC codec also uses.
 *
 * <p>The handler sits before the QUIC codec. A datagram it does not recognize is passed on untouched, so QUIC keeps
 * ownership of its own traffic. At most one exchange is pending; the slot is cleared by completion, timeout, close,
 * or channel inactivity. The handler owns no socket and never closes the parent channel.
 *
 * @param <S> per-exchange state a subclass needs to match a reply
 * @param <R> value the exchange completes with
 */
abstract class NettyDatagramExchange<S, R> extends SimpleChannelInboundHandler<DatagramPacket> implements AutoCloseable {

    // region Fields

    /**
     * The shared UDP channel.
     */
    final Channel channel;

    /**
     * Deadline of one exchange.
     */
    private final Duration timeout;

    /**
     * The failure message of an exchange cut short by {@link #close()}.
     */
    private final String closeMessage;

    /**
     * The pending exchange, or {@code null}.
     */
    private final AtomicReference<Pending<S, R>> pending = new AtomicReference<>();

    /**
     * Whether {@link #close()} has run.
     */
    private final AtomicBoolean closed = new AtomicBoolean();

    // endregion

    // region Constructors

    /**
     * Creates the exchange; the subclass installs it.
     *
     * @param channel      the shared UDP channel
     * @param timeout      deadline of one exchange
     * @param kind         the exchange kind, for messages
     * @param closeMessage the failure message of an exchange cut short by close
     * @throws IllegalArgumentException when the timeout is not positive
     */
    NettyDatagramExchange(Channel channel, Duration timeout, String kind, String closeMessage) {
        this.channel = Objects.requireNonNull(channel, "channel");
        this.timeout = Objects.requireNonNull(timeout, "timeout");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException(kind + " timeout must be positive");
        }

        this.closeMessage = closeMessage;
    }

    // endregion

    // region Netty events

    /**
     * Passes on what this exchange does not recognize and handles the rest.
     *
     * @param context the channel
     * @param packet  the datagram
     */
    @Override
    protected final void channelRead0(ChannelHandlerContext context, DatagramPacket packet) {
        if (!recognizes(packet.content())) {
            context.fireChannelRead(packet.retain());
            return;
        }

        onRecognized(packet);
    }

    /**
     * Fails the pending exchange when the channel goes inactive.
     *
     * @param context the channel
     * @throws Exception when the next handler fails
     */
    @Override
    public final void channelInactive(ChannelHandlerContext context) throws Exception {
        var value = pending.getAndSet(null);
        if (value != null) {
            value.result.completeExceptionally(new IllegalStateException("parent UDP channel is inactive"));
        }
        super.channelInactive(context);
    }

    /**
     * Removes the handler and fails any pending exchange without closing the parent channel.
     */
    @Override
    public final void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }

        var value = pending.getAndSet(null);
        if (value != null) {
            value.result.completeExceptionally(new CancellationException(closeMessage));
        }
        onEventLoop(() -> {
            if (channel.pipeline().context(this) != null) {
                channel.pipeline().remove(this);
            }
        });
    }

    // endregion

    // region Subclass contract

    /**
     * Whether a datagram belongs to this exchange; anything else is forwarded.
     *
     * @param content the datagram content
     * @return whether it is this exchange's
     */
    abstract boolean recognizes(ByteBuf content);

    /**
     * Handles a recognized datagram: match it against {@link #current()} and complete it, answer it, or drop it.
     *
     * @param packet the datagram
     */
    abstract void onRecognized(DatagramPacket packet);

    /**
     * Installs this handler at the front of the pipeline. Subclasses call it last, once their own fields are set,
     * because the handler can receive a datagram as soon as it is installed.
     *
     * <p>The handler is added on the event loop and this method waits for it. Added from another thread, Netty only
     * queues the activation, and it reads sockets before it runs queued tasks: a datagram already waiting would skip
     * the handler, reach the QUIC codec, and be dropped.
     *
     * @param handlerName the pipeline name
     */
    final void install(String handlerName) {
        Runnable add = () -> channel.pipeline().addFirst(handlerName, this);
        if (channel.eventLoop().inEventLoop()) {
            add.run();
        } else {
            channel.eventLoop().submit(add).syncUninterruptibly();
        }
    }

    /**
     * Returns whether no exchange can start.
     *
     * @return true after close or once the channel closed
     */
    final boolean unavailable() {
        return closed.get() || !channel.isOpen();
    }

    /**
     * Returns the pending exchange.
     *
     * @return the exchange, or {@code null}
     */
    final Pending<S, R> current() {
        return pending.get();
    }

    /**
     * Claims the pending slot and runs {@code send} on the event loop.
     *
     * @param state       the exchange's state
     * @param busyMessage the failure message when an exchange is already pending
     * @param send        sends the request
     * @return the result
     */
    final CompletionStage<R> begin(S state, String busyMessage, Consumer<Pending<S, R>> send) {
        var value = new Pending<S, R>(state);
        if (!pending.compareAndSet(null, value)) {
            return CompletableFuture.failedFuture(new IllegalStateException(busyMessage));
        }

        try {
            channel.eventLoop().execute(() -> send.accept(value));
        } catch (RuntimeException exception) {
            fail(value, exception);
        }
        value.result.whenComplete((ignored, ignoredFailure) -> {
            var timer = value.timer;
            if (timer != null) {
                timer.cancel(false);
            }
            pending.compareAndSet(value, null);
        });
        return value.result;
    }

    /**
     * Arms the timeout and writes {@code payload} to every target. The exchange fails at once only when every write
     * failed; a target that accepted the write can still answer.
     *
     * @param value          the exchange
     * @param timeoutMessage the failure message at the deadline
     * @param payload        the datagram payload
     * @param targets        where to send it
     */
    final void dispatch(Pending<S, R> value, String timeoutMessage, byte[] payload, List<InetSocketAddress> targets) {
        value.timer = channel.eventLoop().schedule(() -> fail(value, new TimeoutException(timeoutMessage)), timeout.toNanos(), TimeUnit.NANOSECONDS);
        var failedWrites = new AtomicInteger();
        for (var target : targets) {
            channel.writeAndFlush(new DatagramPacket(Unpooled.wrappedBuffer(payload.clone()), target)).addListener(future -> {
                if (!future.isSuccess() && failedWrites.incrementAndGet() == targets.size()) {
                    fail(value, future.cause());
                }
            });
        }
    }

    /**
     * Completes an exchange that is still pending.
     *
     * @param value  the exchange
     * @param result its result
     */
    final void complete(Pending<S, R> value, R result) {
        if (pending.compareAndSet(value, null)) {
            value.result.complete(result);
        }
    }

    /**
     * Fails an exchange that is still pending.
     *
     * @param value   the exchange
     * @param failure the failure
     */
    final void fail(Pending<S, R> value, Throwable failure) {
        if (pending.compareAndSet(value, null)) {
            value.result.completeExceptionally(failure);
        }
    }

    // endregion

    // region Private helpers

    /**
     * Runs an action on the event loop, at once when already on it.
     *
     * @param action the action
     */
    private void onEventLoop(Runnable action) {
        if (channel.eventLoop().inEventLoop()) {
            action.run();
        } else {
            channel.eventLoop().execute(action);
        }
    }

    // endregion

    /**
     * One pending exchange.
     *
     * @param <S> the exchange state type
     * @param <R> the result type
     */
    static final class Pending<S, R> {

        /**
         * The state a reply is matched against.
         */
        final S state;

        /**
         * Completes once with the result.
         */
        private final CompletableFuture<R> result = new CompletableFuture<>();

        /**
         * The deadline, once armed.
         */
        private volatile ScheduledFuture<?> timer;

        /**
         * Creates the exchange.
         *
         * @param state the state
         */
        private Pending(S state) {
            this.state = state;
        }
    }
}
