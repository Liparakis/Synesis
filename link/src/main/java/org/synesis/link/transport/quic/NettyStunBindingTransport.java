package org.synesis.link.transport.quic;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.channel.Channel;
import io.netty.channel.socket.DatagramPacket;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.synesis.link.candidate.CandidateCancellation;
import org.synesis.link.candidate.StunBindingMessage;
import org.synesis.link.candidate.StunBindingTransport;

/**
 * Same-socket Netty adapter for bounded STUN Binding transactions.
 *
 * <p>The adapter is inserted before Link's QUIC codec on the caller-provided parent datagram channel. It consumes only
 * STUN-shaped datagrams and forwards all other datagrams, allowing the existing QUIC dispatcher to retain ownership of
 * QUIC traffic. The adapter owns no socket and does not close the parent channel. A response is accepted only from the
 * server the request went to and only with the request's transaction ID.
 */
public final class NettyStunBindingTransport extends NettyDatagramExchange<NettyStunBindingTransport.Target, byte[]> implements StunBindingTransport, AutoCloseable {

    // region Constants

    /**
     * Name of the adapter in the pipeline.
     */
    private static final String HANDLER_NAME = "synesis-stun-binding";

    /**
     * Size of a STUN header, and of the only request this adapter sends.
     */
    private static final int HEADER_BYTES = 20;

    /**
     * Offset of the magic cookie in the header.
     */
    private static final int COOKIE_OFFSET = 4;

    /**
     * Offset of the transaction ID in the header.
     */
    private static final int TRANSACTION_OFFSET = 8;

    /**
     * The two high bits of the message type, zero in every STUN message, which tells STUN from QUIC.
     */
    private static final int STUN_TYPE_MASK = 0xC000;

    // endregion

    // region Constructors

    /**
     * Installs a same-socket STUN adapter at the front of a Netty channel pipeline.
     *
     * @param channel parent UDP channel already used or reserved for QUIC
     * @param timeout per-request timeout
     */
    public NettyStunBindingTransport(Channel channel, Duration timeout) {
        super(channel, timeout, "STUN", "STUN transport closed");
        install(HANDLER_NAME);
    }

    // endregion

    // region Public methods

    /**
     * Sends one Binding request through the provided parent channel.
     *
     * @param server       configured STUN server endpoint
     * @param request      canonical 20-byte Binding request
     * @param cancellation cooperative cancellation signal
     * @return complete response bytes
     */
    @Override
    public CompletionStage<byte[]> request(InetSocketAddress server, byte[] request, CandidateCancellation cancellation) {
        Objects.requireNonNull(server, "STUN server");
        Objects.requireNonNull(request, "STUN request");
        Objects.requireNonNull(cancellation, "cancellation");
        if (request.length != HEADER_BYTES || cancellation.isCancelled()) {
            return CompletableFuture.failedFuture(new CancellationException("STUN request is cancelled or malformed"));
        }

        if (unavailable()) {
            return CompletableFuture.failedFuture(new IllegalStateException("parent UDP channel is closed"));
        }

        var transactionId = Arrays.copyOfRange(request, TRANSACTION_OFFSET, HEADER_BYTES);
        var datagram = request.clone();
        return begin(new Target(server, transactionId), "one STUN request is already active", value -> send(value, datagram, cancellation));
    }

    // endregion

    // region Exchange

    /**
     * Recognizes a STUN message by its type bits and magic cookie.
     *
     * @param content the datagram content
     * @return whether it is a STUN message
     */
    @Override
    boolean recognizes(ByteBuf content) {
        return content.readableBytes() >= HEADER_BYTES && (content.getUnsignedShort(content.readerIndex()) & STUN_TYPE_MASK) == 0
                && content.getInt(content.readerIndex() + COOKIE_OFFSET) == StunBindingMessage.MAGIC_COOKIE;
    }

    /**
     * Completes the pending request with a response from its server carrying its transaction ID, and drops anything
     * else.
     *
     * @param packet the datagram
     */
    @Override
    void onRecognized(DatagramPacket packet) {
        var content = packet.content();
        var value = current();
        if (value == null || !value.state.server().equals(packet.sender()) || !matchesTransaction(content, value.state.transactionId())) {
            return;
        }

        complete(value, ByteBufUtil.getBytes(content, content.readerIndex(), content.readableBytes()));
    }

    // endregion

    // region Private helpers

    /**
     * Sends the request unless it was cancelled or superseded meanwhile.
     *
     * @param value        the exchange
     * @param request      the request datagram
     * @param cancellation cooperative cancellation signal
     */
    private void send(Pending<Target, byte[]> value, byte[] request, CandidateCancellation cancellation) {
        if (current() != value || cancellation.isCancelled()) {
            fail(value, new CancellationException("STUN request cancelled"));
            return;
        }

        dispatch(value, "STUN Binding response timed out", request, List.of(value.state.server()));
    }

    /**
     * Returns whether a message carries a transaction ID.
     *
     * @param content       the message
     * @param transactionId the expected ID
     * @return whether they match
     */
    private static boolean matchesTransaction(ByteBuf content, byte[] transactionId) {
        var actual = new byte[StunBindingMessage.TRANSACTION_ID_BYTES];
        content.getBytes(content.readerIndex() + TRANSACTION_OFFSET, actual);
        return Arrays.equals(actual, transactionId);
    }

    // endregion

    /**
     * The server a Binding request went to and the transaction id its response must echo.
     *
     * @param server        configured STUN server endpoint
     * @param transactionId 12-byte transaction id of the request
     */
    record Target(InetSocketAddress server, byte[] transactionId) {
    }
}
