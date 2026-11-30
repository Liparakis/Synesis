package org.synesis.link.transport.control;

import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import org.synesis.link.demo.DemoWorkCodec;
import org.synesis.link.demo.DemoWorkRequest;
import org.synesis.link.demo.DemoWorkResult;
import org.synesis.link.demo.DemoWorkStatus;
import org.synesis.link.session.PeerSession;

/**
 * Internal Netty adapter for one bounded demo request/result stream.
 *
 * <p>A request ID seen before on the session is answered as a duplicate, and a result is accepted only for the
 * request it correlates with.
 */
public final class DemoWorkTransport {

    // region Constants

    /**
     * Stream kind named in failure messages.
     */
    private static final String LABEL = "demo";

    /**
     * Name of the stream owner in the pipeline.
     */
    private static final String HANDLER_NAME = "demo-work";

    // endregion

    // region Constructors

    /**
     * Not instantiable: the class holds static operations.
     */
    private DemoWorkTransport() {
    }

    // endregion

    // region Streams

    /**
     * Accepts one inbound demo-work stream and replaces the bootstrap handler with the stream owner.
     *
     * @param context    stream context
     * @param oldHandler bootstrap handler to replace
     * @param session    authenticated Link session
     * @param seen       idempotency set of observed demo requests
     * @param active     active-stream counter enforcing the stream limit
     * @param firstFrame first already-read frame bytes
     */
    public static void accept(ChannelHandlerContext context, ChannelHandler oldHandler, PeerSession session, Set<UUID> seen, AtomicInteger active, byte[] firstFrame) {
        StreamExchange.accept(context, oldHandler, HANDLER_NAME, session, active, LABEL, DemoWorkCodec.MAX_FRAME_BYTES, frame -> {
            var request = DemoWorkCodec.decodeRequest(frame);
            var fresh = seen.add(request.requestId());
            var result = fresh ? new DemoWorkResult(request.requestId(), DemoWorkStatus.OK, "accepted") : new DemoWorkResult(request.requestId(), DemoWorkStatus.DUPLICATE_REQUEST, "duplicate-request");
            return CompletableFuture.completedFuture(DemoWorkCodec.encodeResult(result));
        }, firstFrame);
    }

    /**
     * Opens one bounded demo-work stream from the control channel.
     *
     * @param controlContext active control-stream context
     * @param request        demo work request
     * @param active         active-stream counter enforcing the stream limit
     * @return completion for the demo result
     */
    static CompletionStage<DemoWorkResult> open(ChannelHandlerContext controlContext, DemoWorkRequest request, AtomicInteger active) {
        return StreamExchange.open(controlContext, active, LABEL, DemoWorkCodec.MAX_FRAME_BYTES, () -> DemoWorkCodec.encodeRequest(request), frame -> {
            var value = DemoWorkCodec.decodeResult(frame);
            if (!request.requestId().equals(value.requestId())) {
                throw new IllegalArgumentException("demo result correlation mismatch");
            }

            return value;
        });
    }

    // endregion
}
