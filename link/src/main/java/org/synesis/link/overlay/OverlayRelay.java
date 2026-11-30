package org.synesis.link.overlay;

import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.synesis.link.identity.NodeIdentity;

/**
 * One live, in-memory organization relay core.
 *
 * <p>The core forwards only decoded `SLF1` metadata and opaque inner bytes. It has no durable mailbox and no API that
 * accepts arbitrary IP traffic. A Netty or other event-loop server can bind its connection callbacks to this class
 * without changing the authorization and bound checks. A frame is relayed only between two nodes the policy allows on
 * its project, within the source's rate, the destination's queue bound and the hop budget, and at most once.
 */
public final class OverlayRelay {

    // region Constants

    /**
     * Frames the relay remembers to refuse duplicates.
     */
    private static final int DUPLICATE_GUARD_ENTRIES = 4_096;

    // endregion

    // region Fields

    /**
     * The operator allowlist and bounds.
     */
    private final OverlayRelayPolicy policy;

    /**
     * Live registrations by node ID.
     */
    private final Map<String, Registration> connections = new ConcurrentHashMap<>();

    /**
     * Rate windows by source node; bounded by the policy's allowlist, since only allowed nodes reach the rate check.
     */
    private final Map<String, RateWindow> rateWindows = new ConcurrentHashMap<>();

    /**
     * In-flight deliveries by destination node.
     */
    private final Map<String, AtomicInteger> queuedByDestination = new ConcurrentHashMap<>();

    /**
     * Refuses a frame relayed before.
     */
    private final OverlayDuplicateGuard duplicateGuard = new OverlayDuplicateGuard(DUPLICATE_GUARD_ENTRIES);

    // endregion

    // region Constructors

    /**
     * Creates a live relay core.
     *
     * @param policy operator allowlist and bounds
     */
    public OverlayRelay(OverlayRelayPolicy policy) {
        this.policy = Objects.requireNonNull(policy, "relay policy");
    }

    // endregion

    // region Public methods

    /**
     * Registers a node after an external transport has verified its durable identity proof.
     *
     * @param authenticatedNodeId node ID established by the transport
     * @param connection          live delivery callback
     * @return registration that closes the live connection
     * @throws GeneralSecurityException if the node is not authorized, the connection bound is reached, or the node is
     *                                  already connected
     */
    public synchronized Registration registerAuthenticated(String authenticatedNodeId, Connection connection) throws GeneralSecurityException {
        OverlayCodecSupport.requireNodeId(authenticatedNodeId);
        Objects.requireNonNull(connection, "connection");
        if (!policy.allowsOnAnyProject(authenticatedNodeId)) {
            throw new OverlayRelayException(OverlayRelayException.Failure.UNAUTHORIZED_NODE, "node is not authorized by relay policy");
        }

        if (connections.size() >= policy.maxConnections()) {
            throw new OverlayRelayException(OverlayRelayException.Failure.CONNECTION_LIMIT, "relay connection limit reached");
        }

        var registration = new Registration(this, authenticatedNodeId, connection);
        if (connections.putIfAbsent(authenticatedNodeId, registration) != null) {
            throw new OverlayRelayException(OverlayRelayException.Failure.UNAUTHORIZED_NODE, "node already has a live relay connection");
        }

        return registration;
    }

    // endregion

    // region Package-private

    /**
     * Authenticates and registers one node connection.
     *
     * @param identity   durable node identity used for relay authentication
     * @param connection live delivery callback
     * @return registration that closes the live connection
     * @throws GeneralSecurityException if the node is not authorized
     */
    Registration register(NodeIdentity identity, Connection connection) throws GeneralSecurityException {
        Objects.requireNonNull(identity, "identity");
        return registerAuthenticated(identity.nodeId(), connection);
    }

    /**
     * Returns the current live connection count.
     *
     * @return connection count
     */
    int connectionCount() {
        return connections.size();
    }

    // endregion

    // region Private helpers

    /**
     * Relays one frame from a registered source.
     *
     * @param sourceNodeId the source
     * @param frame        the frame
     * @param now          current time
     * @return completion of the delivery, or the refusal
     */
    private CompletionStage<Void> forward(String sourceNodeId, OverlayForwardingFrame frame, Instant now) {
        try {
            Objects.requireNonNull(frame, "frame");
            Objects.requireNonNull(now, "now");
            if (!policy.allows(frame.projectId(), sourceNodeId) || !policy.allows(frame.projectId(), frame.destinationNodeId())) {
                throw new OverlayRelayException(OverlayRelayException.Failure.UNAUTHORIZED_PROJECT, "relay project route is unauthorized");
            }

            if (!withinRate(sourceNodeId, now)) {
                throw new OverlayRelayException(OverlayRelayException.Failure.RATE_LIMITED, "relay source rate limit exceeded");
            }

            if (frame.remainingHops() == 0) {
                throw new OverlayRelayException(OverlayRelayException.Failure.HOP_LIMIT_EXCEEDED, "relay hop budget exhausted");
            }

            var destination = connections.get(frame.destinationNodeId());
            if (destination == null || destination.closed) {
                throw new OverlayRelayException(OverlayRelayException.Failure.NO_ROUTE, "relay destination is not connected");
            }

            var queued = queuedByDestination.computeIfAbsent(frame.destinationNodeId(), ignored -> new AtomicInteger());
            if (queued.incrementAndGet() > policy.maxQueuedFrames()) {
                queued.decrementAndGet();
                throw new OverlayRelayException(OverlayRelayException.Failure.QUEUE_FULL, "relay destination queue is full");
            }

            return deliver(destination, frame, now, queued);
        } catch (GeneralSecurityException | RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    /**
     * Delivers a frame that holds a queue slot, releasing the slot when delivery settles or does not start.
     *
     * @param destination the destination registration
     * @param frame       the frame
     * @param now         current time
     * @param queued      the destination's in-flight counter, already incremented
     * @return completion of the delivery
     * @throws OverlayRelayException {@code DUPLICATE} or {@code NO_ROUTE}
     */
    private CompletionStage<Void> deliver(Registration destination, OverlayForwardingFrame frame, Instant now, AtomicInteger queued) throws OverlayRelayException {
        CompletionStage<Void> delivery;
        try {
            if (!duplicateGuard.firstSeen(frame, now)) {
                throw new OverlayRelayException(OverlayRelayException.Failure.DUPLICATE, "duplicate relay frame");
            }

            delivery = destination.connection.deliver(frame.forwardOneHop());
            if (delivery == null) {
                throw new OverlayRelayException(OverlayRelayException.Failure.NO_ROUTE, "relay destination returned no completion");
            }
        } catch (OverlayRelayException | RuntimeException failure) {
            queued.decrementAndGet();
            throw failure;
        }
        return delivery.whenComplete((ignored, failure) -> queued.decrementAndGet());
    }

    /**
     * Counts a frame against the source's one-second window.
     *
     * @param nodeId the source
     * @param now    current time
     * @return whether the source is within its rate
     */
    private boolean withinRate(String nodeId, Instant now) {
        var window = rateWindows.computeIfAbsent(nodeId, ignored -> new RateWindow());
        synchronized (window) {
            var second = now.getEpochSecond();
            if (window.second != second) {
                window.second = second;
                window.count = 0;
            }
            return ++window.count <= policy.maxFramesPerSecond();
        }
    }

    // endregion

    // region Nested types

    /**
     * Live relay client callback.
     */
    @FunctionalInterface
    public interface Connection {

        /**
         * Delivers one already hop-consumed frame to the connected node.
         *
         * @param frame opaque frame
         * @return completion of bounded delivery
         */
        CompletionStage<Void> deliver(OverlayForwardingFrame frame);
    }

    /**
     * One source's frame count in the current second, guarded by its own monitor.
     */
    private static final class RateWindow {

        /**
         * The epoch second counted.
         */
        private long second = Long.MIN_VALUE;

        /**
         * Frames in that second.
         */
        private int count;
    }

    /**
     * One authenticated live node registration.
     */
    public static final class Registration implements AutoCloseable {

        /**
         * The relay.
         */
        private final OverlayRelay relay;

        /**
         * The authenticated node.
         */
        private final String nodeId;

        /**
         * The node's delivery callback.
         */
        private final Connection connection;

        /**
         * Whether {@link #close()} has run.
         */
        private volatile boolean closed;

        /**
         * Creates a registration.
         *
         * @param relay      the relay
         * @param nodeId     the node
         * @param connection its delivery callback
         */
        private Registration(OverlayRelay relay, String nodeId, Connection connection) {
            this.relay = relay;
            this.nodeId = nodeId;
            this.connection = connection;
        }

        /**
         * Sends one bounded frame through this source registration.
         *
         * @param frame bounded opaque frame
         * @param now   current time
         * @return completion of live forwarding
         */
        public CompletionStage<Void> send(OverlayForwardingFrame frame, Instant now) {
            if (closed) {
                return CompletableFuture.failedFuture(new OverlayRelayException(OverlayRelayException.Failure.UNAUTHORIZED_NODE, "relay registration is closed"));
            }

            return relay.forward(nodeId, frame, now);
        }

        /**
         * Returns the authenticated node ID.
         *
         * @return node ID
         */
        public String nodeId() {
            return nodeId;
        }

        /**
         * Closes this live relay registration.
         */
        @Override
        public void close() {
            if (!closed) {
                closed = true;
                relay.connections.remove(nodeId, this);
            }
        }
    }

    // endregion
}
