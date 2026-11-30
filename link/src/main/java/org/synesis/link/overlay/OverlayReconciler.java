package org.synesis.link.overlay;

import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.synesis.link.candidate.CandidateDescriptor;
import org.synesis.link.session.Cancellable;
import org.synesis.link.session.LivenessState;
import org.synesis.link.session.LivenessTransition;
import org.synesis.link.session.PeerSession;
import org.synesis.link.session.SessionCloseReason;

/**
 * Compares the signed-membership-derived desired topology with live authenticated {@link PeerSession} adjacencies and
 * converges the local physical graph.
 *
 * <p>The reconciler owns only local physical bindings and retry state. It does not edit signed membership, accept an
 * unsigned peer, route application plaintext, or create a second authentication path. The supplied connector is
 * required to perform the normal Link candidate, identity, replay, and control-readiness handshake. Only the
 * lexicographically smaller member ID initiates a desired edge, which gives both endpoints a deterministic
 * concurrent-attempt owner.
 *
 * <p>The default scheduler uses one daemon executor. A custom scheduler is available to deterministic tests and
 * controlled runtimes. This type is thread-safe; connector completions and liveness callbacks may arrive on any
 * thread.
 *
 * @since 1.0
 */
public final class OverlayReconciler implements AutoCloseable {

    // region Constants

    /**
     * The listener used when none is given.
     */
    private static final OverlayReconciliationListener NOOP_LISTENER = event -> {
    };

    /**
     * The topology publisher used when none is given.
     */
    private static final Consumer<Set<String>> NOOP_PUBLISHER = ignored -> {
    };

    // endregion

    // region Fields

    /**
     * This node's ID.
     */
    private final String localNodeId;

    /**
     * The current verified membership.
     */
    private final OverlayMembershipView membership;

    /**
     * Derives the desired neighbors.
     */
    private final OverlayTopologyPolicy topologyPolicy;

    /**
     * Live authenticated sessions by peer.
     */
    private final OverlayPeerRegistry<PeerSession> peers;

    /**
     * Signed candidate descriptors by peer.
     */
    private final Map<String, CandidateDescriptor> descriptors;

    /**
     * Makes a normal authenticated connection.
     */
    private final PeerConnector connector;

    /**
     * Retry and concurrency limits.
     */
    private final OverlayReconciliationPolicy policy;

    /**
     * Wall clock for signed record validity.
     */
    private final Clock clock;

    /**
     * Schedules retries and reconciliations.
     */
    private final ReconciliationScheduler scheduler;

    /**
     * Whether {@link #close()} closes {@link #scheduler}.
     */
    private final boolean ownsScheduler;

    /**
     * Receives each new live adjacency set.
     */
    private final Consumer<Set<String>> topologyPublisher;

    /**
     * Receives diagnostics.
     */
    private final OverlayReconciliationListener listener;

    /**
     * Consecutive failures by peer.
     */
    private final Map<String, Integer> failures = new HashMap<>();

    /**
     * Scheduled retries by peer.
     */
    private final Map<String, Cancellable> retries = new HashMap<>();

    /**
     * Peers with an attempt in progress.
     */
    private final Set<String> connecting = new HashSet<>();

    /**
     * Sessions whose lifecycle is already observed, by identity.
     */
    private final Set<PeerSession> observedSessions = Collections.newSetFromMap(new IdentityHashMap<>());

    /**
     * The desired neighbors of the last reconciliation.
     */
    private Set<String> lastDesiredNeighbors = Set.of();

    /**
     * Whether the last reconciliation found the graph converged.
     */
    private boolean previouslyConverged;

    /**
     * Whether {@link #close()} has run.
     */
    private boolean closed;

    // endregion

    // region Constructors

    /**
     * Creates a reconciler with the default retry scheduler and system clock.
     *
     * @param localNodeId    local member node ID
     * @param membership     current verified signed membership view
     * @param topologyPolicy deterministic desired-topology policy
     * @param peers          mutable authenticated physical peer registry
     * @param descriptors    signed candidate descriptors retained from lawful onboarding
     * @param connector      normal authenticated Link connector
     */
    public OverlayReconciler(String localNodeId, OverlayMembershipView membership, OverlayTopologyPolicy topologyPolicy, OverlayPeerRegistry<PeerSession> peers,
            Map<String, CandidateDescriptor> descriptors, PeerConnector connector) {
        this(localNodeId, membership, topologyPolicy, peers, descriptors, connector, OverlayReconciliationPolicy.DEFAULT, Clock.systemUTC(), null, null, null);
    }

    /**
     * Creates a fully configured reconciler.
     *
     * @param localNodeId       local member node ID
     * @param membership        current verified signed membership view
     * @param topologyPolicy    deterministic desired-topology policy
     * @param peers             mutable authenticated physical peer registry
     * @param descriptors       signed candidate descriptors retained from onboarding
     * @param connector         normal authenticated Link connector
     * @param policy            retry and concurrency limits
     * @param clock             wall clock used only for signed record validity checks
     * @param customScheduler   deterministic scheduler, or {@code null} for the default
     * @param topologyPublisher callback for publishing a newly observed local adjacency set
     * @param listener          safe diagnostic listener, or {@code null}
     * @throws IllegalArgumentException when the local node is not an active member
     */
    public OverlayReconciler(String localNodeId, OverlayMembershipView membership, OverlayTopologyPolicy topologyPolicy, OverlayPeerRegistry<PeerSession> peers,
            Map<String, CandidateDescriptor> descriptors, PeerConnector connector, OverlayReconciliationPolicy policy, Clock clock, ReconciliationScheduler customScheduler,
            Consumer<Set<String>> topologyPublisher, OverlayReconciliationListener listener) {
        OverlayCodecSupport.requireNodeId(localNodeId);
        this.localNodeId = localNodeId;
        this.membership = Objects.requireNonNull(membership, "membership");
        this.topologyPolicy = Objects.requireNonNull(topologyPolicy, "topology policy");
        this.peers = Objects.requireNonNull(peers, "peer registry");
        this.descriptors = new HashMap<>(Objects.requireNonNull(descriptors, "descriptors"));
        this.connector = Objects.requireNonNull(connector, "connector");
        this.policy = Objects.requireNonNull(policy, "reconciliation policy");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.topologyPublisher = topologyPublisher == null ? NOOP_PUBLISHER : topologyPublisher;
        this.listener = listener == null ? NOOP_LISTENER : listener;
        this.ownsScheduler = customScheduler == null;
        this.scheduler = ownsScheduler ? new ExecutorScheduler() : customScheduler;
        if (!membership.current().allows(localNodeId)) {
            throw new IllegalArgumentException("local node is not an active member");
        }
    }

    // endregion

    // region Public methods

    /**
     * Adds or replaces a signed descriptor used for future healing attempts.
     *
     * <p>The descriptor is checked again against the current membership and validity interval when an attempt starts.
     * Replacing it does not mutate membership or an existing session.
     *
     * @param descriptor signed descriptor for an active member
     */
    public synchronized void updateDescriptor(CandidateDescriptor descriptor) {
        Objects.requireNonNull(descriptor, "descriptor");
        descriptors.put(descriptor.nodeId(), descriptor);
    }

    /**
     * Starts reconciliation and returns immediately.
     */
    public void start() {
        reconcile();
    }

    /**
     * Reconciles live physical adjacency toward the current signed membership policy.
     *
     * <p>The call is non-blocking. At most the configured number of connector attempts are launched; failed attempts
     * are retried with bounded backoff.
     */
    public synchronized void reconcile() {
        if (closed) {
            return;
        }

        var current = membership.current();
        var now = clock.instant();
        var desired = desiredNeighbors(current);
        if (!desired.equals(lastDesiredNeighbors)) {
            lastDesiredNeighbors = desired;
            previouslyConverged = false;
        }
        observeExistingBindings();
        retireInvalidBindings(current, desired);
        cancelIrrelevantRetries(current, desired);
        if (!current.isUsableAt(now)) {
            return;
        }

        var available = Math.max(0, policy.maxConcurrentConnects() - connecting.size());
        for (var peerNodeId : desired) {
            if (available == 0) {
                break;
            }

            if (isUsable(peers.binding(peerNodeId)) || !ownsEdge(peerNodeId) || connecting.contains(peerNodeId) || retries.containsKey(peerNodeId)) {
                continue;
            }

            var rejection = validateDescriptor(peerNodeId, current, now);
            if (rejection != null) {
                emit(rejection);
                continue;
            }

            emit(new OverlayReconciliationEvent(OverlayReconciliationEvent.Type.DESIRED_EDGE_MISSING, peerNodeId, "desired edge is not physically bound"));
            startConnection(peerNodeId);
            available--;
        }
        var converged = isConvergedLocked(desired);
        if (converged && !previouslyConverged) {
            emit(new OverlayReconciliationEvent(OverlayReconciliationEvent.Type.TOPOLOGY_CONVERGED, null, "desired local adjacencies are live"));
            publishAdjacency();
        }
        previouslyConverged = converged;
    }

    /**
     * Returns currently usable authenticated physical neighbors.
     *
     * @return immutable live neighbor IDs
     */
    public synchronized Set<String> liveNeighbors() {
        var result = new TreeSet<String>();
        for (var entry : peers.snapshot().entrySet()) {
            if (isUsable(entry.getValue())) {
                result.add(entry.getKey());
            }
        }
        return Set.copyOf(result);
    }

    /**
     * Returns whether every locally owned desired edge is currently live.
     *
     * @return true when the local physical graph satisfies the desired policy
     */
    public synchronized boolean isConverged() {
        return isConvergedLocked(desiredNeighbors(membership.current()));
    }

    /**
     * Stops retries and closes the reconciler scheduler. Existing sessions are left to their owning runtime and are not
     * silently converted into membership changes.
     */
    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }

        closed = true;
        retries.values().forEach(Cancellable::cancel);
        retries.clear();
        connecting.clear();
        if (ownsScheduler) {
            scheduler.close();
        }
    }

    // endregion

    // region Reconciliation

    /**
     * Returns the desired neighbors of this node.
     *
     * @param snapshot the membership
     * @return the neighbor IDs
     */
    private Set<String> desiredNeighbors(OverlayMembershipSnapshot snapshot) {
        return Set.copyOf(topologyPolicy.desiredNeighbors(localNodeId, snapshot.members()));
    }

    /**
     * Unbinds and closes every session that is not a usable session to an active, desired peer.
     *
     * @param current the membership
     * @param desired the desired neighbors
     */
    private void retireInvalidBindings(OverlayMembershipSnapshot current, Set<String> desired) {
        for (var entry : peers.snapshot().entrySet()) {
            var peerNodeId = entry.getKey();
            var session = entry.getValue();
            if (current.allows(peerNodeId) && desired.contains(peerNodeId) && isUsable(session)) {
                continue;
            }

            if (peers.unbindIfSame(peerNodeId, session)) {
                var detail = current.allows(peerNodeId) ? "edge is outside desired topology" : "peer is no longer an active member";
                emit(new OverlayReconciliationEvent(OverlayReconciliationEvent.Type.EXTRA_EDGE_RETIRED, peerNodeId, detail));
                closeQuietly(session);
                publishAdjacency();
            }
        }
    }

    /**
     * Cancels retries toward peers that are no longer active or desired.
     *
     * @param current the membership
     * @param desired the desired neighbors
     */
    private void cancelIrrelevantRetries(OverlayMembershipSnapshot current, Set<String> desired) {
        for (var peerNodeId : Set.copyOf(retries.keySet())) {
            if (!current.allows(peerNodeId) || !desired.contains(peerNodeId)) {
                cancelRetry(peerNodeId);
                failures.remove(peerNodeId);
            }
        }
    }

    /**
     * Observes the lifecycle of every usable bound session.
     */
    private void observeExistingBindings() {
        for (var session : peers.snapshot().values()) {
            if (isUsable(session)) {
                attachLifecycle(session.remoteNodeId(), session);
            }
        }
    }

    /**
     * Checks the retained descriptor of a peer is current, authentic and bound to its member key.
     *
     * @param peerNodeId the peer
     * @param current    the membership
     * @param now        current time
     * @return the rejection to emit, or {@code null} when the descriptor may be used
     */
    private OverlayReconciliationEvent validateDescriptor(String peerNodeId, OverlayMembershipSnapshot current, Instant now) {
        var descriptor = descriptors.get(peerNodeId);
        if (descriptor == null) {
            return rejected(peerNodeId, "no retained signed candidate descriptor");
        }

        var member = current.member(peerNodeId).orElse(null);
        try {
            if (!descriptor.isValidAt(now, CandidateDescriptor.DEFAULT_CLOCK_SKEW) || member == null || !Arrays.equals(descriptor.publicKeyEncoded(), member.publicKeyEncoded())) {
                return rejected(peerNodeId, "candidate descriptor is not current for membership");
            }
        } catch (GeneralSecurityException failure) {
            return rejected(peerNodeId, "candidate descriptor signature is invalid");
        }
        return null;
    }

    /**
     * Returns a rejection diagnostic.
     *
     * @param peerNodeId the peer
     * @param detail     the reason
     * @return the event
     */
    private OverlayReconciliationEvent rejected(String peerNodeId, String detail) {
        return new OverlayReconciliationEvent(OverlayReconciliationEvent.Type.RECONNECT_REJECTED, peerNodeId, detail);
    }

    /**
     * Starts one connector attempt.
     *
     * @param peerNodeId the peer
     */
    private void startConnection(String peerNodeId) {
        var descriptor = descriptors.get(peerNodeId);
        connecting.add(peerNodeId);
        emit(new OverlayReconciliationEvent(OverlayReconciliationEvent.Type.RECONNECT_ATTEMPT, peerNodeId, "authenticated Link connection attempt started"));
        CompletionStage<PeerSession> result;
        try {
            result = connector.connect(descriptor);
            if (result == null) {
                throw new IllegalStateException("connector returned no completion");
            }
        } catch (RuntimeException failure) {
            connectionFailed(peerNodeId);
            return;
        }
        result.whenComplete((session, failure) -> {
            if (failure != null) {
                connectionFailed(peerNodeId);
            } else {
                connectionSucceeded(peerNodeId, session);
            }
        });
    }

    /**
     * Binds a returned session that is authentic and wins admission, or closes it and retries.
     *
     * @param peerNodeId the peer
     * @param session    the returned session
     */
    private synchronized void connectionSucceeded(String peerNodeId, PeerSession session) {
        if (closed) {
            closeQuietly(session);
            return;
        }

        connecting.remove(peerNodeId);
        if (!validReturnedSession(peerNodeId, session)) {
            emit(rejected(peerNodeId, "connector returned an unauthenticated or mismatched session"));
            closeQuietly(session);
            scheduleRetry(peerNodeId);
            return;
        }

        if (!peers.bindIfAbsent(peerNodeId, session)) {
            emit(rejected(peerNodeId, "duplicate authenticated session lost deterministic admission"));
            closeQuietly(session);
            scheduleRetry(peerNodeId);
            return;
        }

        failures.remove(peerNodeId);
        cancelRetry(peerNodeId);
        attachLifecycle(peerNodeId, session);
        emit(new OverlayReconciliationEvent(OverlayReconciliationEvent.Type.RECONNECT_AUTHENTICATED, peerNodeId, "fresh authenticated Link session installed"));
        publishAdjacency();
        reconcile();
    }

    /**
     * Counts a failed attempt and schedules a retry while the peer is still desired.
     *
     * @param peerNodeId the peer
     */
    private synchronized void connectionFailed(String peerNodeId) {
        if (closed) {
            return;
        }

        connecting.remove(peerNodeId);
        var current = membership.current();
        if (!current.allows(peerNodeId) || !desiredNeighbors(current).contains(peerNodeId)) {
            failures.remove(peerNodeId);
            return;
        }

        var count = failures.merge(peerNodeId, 1, Integer::sum);
        emit(new OverlayReconciliationEvent(OverlayReconciliationEvent.Type.RECONNECT_FAILED, peerNodeId, "authenticated Link attempt failed; retry " + count));
        scheduleRetry(peerNodeId);
    }

    /**
     * Returns whether a returned session is usable, local, to the expected peer, and authenticated with its member key.
     *
     * @param peerNodeId the expected peer
     * @param session    the session
     * @return whether it may be bound
     */
    private boolean validReturnedSession(String peerNodeId, PeerSession session) {
        if (!isUsable(session) || !localNodeId.equals(session.localNodeId()) || !peerNodeId.equals(session.remoteNodeId())) {
            return false;
        }

        var current = membership.current();
        var member = current.member(peerNodeId).orElse(null);
        return member != null && current.allows(peerNodeId) && session.hasRemotePublicKey(member.publicKeyEncoded());
    }

    // endregion

    // region Session lifecycle

    /**
     * Observes a session once, retiring it when it ends.
     *
     * @param peerNodeId the peer
     * @param session    the session
     */
    private void attachLifecycle(String peerNodeId, PeerSession session) {
        if (!observedSessions.add(session)) {
            return;
        }

        try {
            session.addLivenessListener(transition -> onTransition(peerNodeId, session, transition));
        } catch (RuntimeException failure) {
            observedSessions.remove(session);
            retireSession(peerNodeId, session, "liveness listener unavailable");
            return;
        }
        session.terminalCompletion().whenComplete((ignored, failure) -> retireSession(peerNodeId, session, "session terminal completion"));
    }

    /**
     * Retires a session whose liveness became terminal.
     *
     * @param peerNodeId the peer
     * @param session    the session
     * @param transition the transition
     */
    private void onTransition(String peerNodeId, PeerSession session, LivenessTransition transition) {
        if (isTerminal(transition.to())) {
            retireSession(peerNodeId, session, "liveness became " + transition.to());
        }
    }

    /**
     * Unbinds a session that is still the peer's binding, withdraws the route and reconciles again.
     *
     * @param peerNodeId the peer
     * @param session    the session
     * @param detail     the reason
     */
    private synchronized void retireSession(String peerNodeId, PeerSession session, String detail) {
        if (closed || !peers.unbindIfSame(peerNodeId, session)) {
            return;
        }

        emit(new OverlayReconciliationEvent(OverlayReconciliationEvent.Type.ADJACENCY_LOST, peerNodeId, detail));
        emit(new OverlayReconciliationEvent(OverlayReconciliationEvent.Type.ROUTE_WITHDRAWN, peerNodeId, "physical adjacency removed from route inputs"));
        publishAdjacency();
        scheduler.schedule(this::reconcile, Duration.ZERO);
    }

    // endregion

    // region Retries

    /**
     * Schedules one retry with backoff, unless one is already scheduled.
     *
     * @param peerNodeId the peer
     */
    private void scheduleRetry(String peerNodeId) {
        if (retries.containsKey(peerNodeId) || closed) {
            return;
        }

        var delay = policy.delayFor(failures.getOrDefault(peerNodeId, 1));
        var handle = scheduler.schedule(() -> {
            synchronized (OverlayReconciler.this) {
                retries.remove(peerNodeId);
                reconcile();
            }
        }, delay);
        retries.put(peerNodeId, handle);
        emit(new OverlayReconciliationEvent(OverlayReconciliationEvent.Type.RECONNECT_SCHEDULED, peerNodeId, "retry scheduled after " + delay));
    }

    /**
     * Cancels a scheduled retry.
     *
     * @param peerNodeId the peer
     */
    private void cancelRetry(String peerNodeId) {
        var handle = retries.remove(peerNodeId);
        if (handle != null) {
            handle.cancel();
        }
    }

    // endregion

    // region Private helpers

    /**
     * Returns whether this node initiates the edge to a peer: the smaller node ID does.
     *
     * @param peerNodeId the peer
     * @return whether this node owns the edge
     */
    private boolean ownsEdge(String peerNodeId) {
        return localNodeId.compareTo(peerNodeId) < 0;
    }

    /**
     * Returns whether every desired neighbor has a usable binding.
     *
     * @param desired the desired neighbors
     * @return whether the graph converged
     */
    private boolean isConvergedLocked(Set<String> desired) {
        return desired.stream().allMatch(peerNodeId -> isUsable(peers.binding(peerNodeId)));
    }

    /**
     * Returns whether a session is control-ready and live or suspect.
     *
     * @param session the session, or {@code null}
     * @return whether it can carry traffic
     */
    private static boolean isUsable(PeerSession session) {
        if (session == null || !session.isUsable()) {
            return false;
        }

        var state = session.livenessState();
        return state == LivenessState.LIVE || state == LivenessState.SUSPECT;
    }

    /**
     * Returns whether a liveness state ends the session.
     *
     * @param state the state
     * @return true for expiry, every closure and failure
     */
    private static boolean isTerminal(LivenessState state) {
        return switch (state) {
            case EXPIRED, CLOSED_GRACEFULLY, CLOSED_BY_PEER, CLOSED_BY_PROTOCOL, FAILED -> true;
            case CONNECTING, LIVE, SUSPECT -> false;
        };
    }

    /**
     * Publishes the live neighbors, isolating publisher failures.
     */
    private void publishAdjacency() {
        try {
            topologyPublisher.accept(liveNeighbors());
        } catch (RuntimeException ignored) {
            // Diagnostics must never corrupt reconciliation state
        }
    }

    /**
     * Emits a diagnostic, isolating listener failures.
     *
     * @param event the event
     */
    private void emit(OverlayReconciliationEvent event) {
        try {
            listener.onEvent(event);
        } catch (RuntimeException ignored) {
            // Diagnostics must never corrupt reconciliation state
        }
    }

    /**
     * Closes a session, ignoring a failure.
     *
     * @param session the session, or {@code null}
     */
    private static void closeQuietly(PeerSession session) {
        if (session == null) {
            return;
        }

        try {
            session.closeGracefully(SessionCloseReason.LOCAL_REQUEST);
        } catch (RuntimeException ignored) {
            // The session may already be terminal
        }
    }

    // endregion

    // region Nested types

    /**
     * Supplies a fresh normal Link connection for one retained signed descriptor.
     *
     * <p>Implementations must use candidate validation, expected-peer identity checks, replay protection, and control
     * readiness before completing. A descriptor is routing information, never authentication.
     *
     * @since 1.0
     */
    @FunctionalInterface
    public interface PeerConnector {

        /**
         * Starts one bounded fresh authenticated connection.
         *
         * @param descriptor signed candidate descriptor for the expected peer
         * @return completion of a usable authenticated session
         */
        CompletionStage<PeerSession> connect(CandidateDescriptor descriptor);
    }

    /**
     * Minimal injectable scheduling seam for deterministic reconciliation tests.
     */
    @FunctionalInterface
    public interface ReconciliationScheduler extends AutoCloseable {

        /**
         * Schedules one bounded callback.
         *
         * @param action callback
         * @param delay  non-negative delay
         * @return cancellation handle
         */
        Cancellable schedule(Runnable action, Duration delay);

        /**
         * Releases scheduler resources when owned by the reconciler.
         */
        @Override
        default void close() {
        }
    }

    /**
     * The default scheduler: one daemon thread.
     */
    private static final class ExecutorScheduler implements ReconciliationScheduler {

        /**
         * The executor; a daemon, so an unclosed reconciler never keeps the JVM alive.
         */
        private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            var thread = new Thread(runnable, "synesis-link-overlay-reconcile");
            thread.setDaemon(true);
            return thread;
        });

        /**
         * Schedules a callback.
         *
         * @param action callback
         * @param delay  non-negative delay
         * @return cancellation handle
         */
        @Override
        public Cancellable schedule(Runnable action, Duration delay) {
            Objects.requireNonNull(action, "action");
            Objects.requireNonNull(delay, "delay");
            if (delay.isNegative()) {
                throw new IllegalArgumentException("schedule delay must not be negative");
            }

            var future = executor.schedule(action, delay.toNanos(), TimeUnit.NANOSECONDS);
            return () -> future.cancel(false);
        }

        /**
         * Stops the executor.
         */
        @Override
        public void close() {
            executor.shutdownNow();
        }
    }

    // endregion
}
