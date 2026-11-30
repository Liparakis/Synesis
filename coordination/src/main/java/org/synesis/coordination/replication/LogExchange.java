package org.synesis.coordination.replication;

import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import org.synesis.coordination.domain.collaboration.CollaborationCodec;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.domain.identity.ParticipantId;
import org.synesis.coordination.domain.identity.WorkIntentId;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.exception.CoordinationNullException;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.coordination.persistence.ProposalOutcome;
import org.synesis.coordination.persistence.ReplicationCodec;
import org.synesis.coordination.persistence.ReplicationMessage;
import org.synesis.link.session.PeerSession;

/**
 * How this computer exchanges logs with the computers it has a Link session to (ADR-0098 step 4, "Exchange").
 *
 * <p>Each side tells the other when one of the logs it holds grew ({@code NOTICE}), asks which logs the other holds
 * and how far ({@code HEADS}), and pulls, a page at a time, every log the other holds further than this computer's
 * copy ({@code PULL}). It also pulls every {@value #PULL_INTERVAL_SECONDS} seconds whatever it was told, which is
 * also the keepalive of a path through a home router. Any computer serves every log it holds, its own and its
 * copies, because each entry is signed by its writer: a friend's entries reach this computer through a third one
 * with no relay protocol, and a copy is always checked against the writer's chain and signature, never trusted for
 * coming from a peer ({@link PredictionEventStore#placeCopies}).</p>
 *
 * <p>The sender of a request is the authenticated session's remote node, handed in by Link, and only a node the
 * owner admits is served. A copy that differs from what a peer serves is reported loudly and that log is no longer
 * pulled from anyone: a copy is never repaired by guessing.</p>
 */
public final class LogExchange implements AutoCloseable {

    // region Constants

    /**
     * Seconds between pulls when no notice arrives (ADR-0098, "Timing").
     */
    public static final int PULL_INTERVAL_SECONDS = 15;

    /**
     * Refusal of a request this protocol does not answer, or no longer answers since step 4.
     */
    static final String UNSUPPORTED = "REPLICATION_REQUEST_UNSUPPORTED";

    /**
     * How often the logs held here are counted, to tell the peers when one grew.
     */
    private static final long NOTICE_CHECK_MILLIS = 200;

    /**
     * Most entries asked for in one pull.
     */
    private static final int PAGE_ENTRIES = 256;

    /**
     * Soft bound on the encoded entries of one pull, asked for and served, well under one Link payload.
     */
    private static final int PAGE_BYTES = 256 * 1024;

    /**
     * How long a pull waits for the peer's answer. Link gives up on an exchange after five seconds; waiting a little
     * longer only reports it.
     */
    private static final long ANSWER_WAIT_SECONDS = 8;

    /**
     * How long a claim waits for a connected computer's answer; one that does not answer in time counts as not
     * connected (ADR-0098 step 4, designer item 4).
     */
    private static final long CLAIM_WAIT_MILLIS = 5_000;

    /**
     * How long a claim told of by {@link ReplicationMessage.ClaimIntent} stays registered without its check
     * starting: the time from the announcement to the question, with room. A process that died between the two leaves
     * nothing behind for longer. The clock is this computer's own, about its own registry.
     */
    private static final long REGISTERED_CLAIM_MILLIS = 15_000;

    /**
     * The answer that tells a claim it must give way.
     */
    private static final String OVERLAPPING_CLAIM = "OVERLAPPING_CLAIM";

    /**
     * The answer that tells a claim nothing objects.
     */
    private static final String NO_OBJECTION = "";

    /**
     * Refusal of a loopback request whose claim cannot be decoded.
     */
    private static final String MESSAGE_INVALID = "REPLICATION_MESSAGE_INVALID";

    /**
     * Refusal of a request of a node this computer does not admit.
     */
    private static final String NOT_A_MEMBER = "PROPOSER_NOT_A_MEMBER";

    /**
     * Refusal of a request about another project.
     */
    private static final String PROJECT_MISMATCH = "PROPOSAL_PROJECT_MISMATCH";

    /**
     * The code of a copy that differs from the log a peer serves.
     */
    private static final String LOG_COPY_DIVERGED = "LOG_COPY_DIVERGED";

    /**
     * How long closing waits for a pull that is still running.
     */
    private static final long CLOSE_WAIT_SECONDS = 1;

    /**
     * Where failed rounds and diverged copies are reported.
     */
    private static final System.Logger LOGGER = System.getLogger(LogExchange.class.getName());

    /**
     * How the last exchange with a peer went.
     */
    public enum State {
        /**
         * No usable session to the peer.
         */
        DISCONNECTED,
        /**
         * The last pull from the peer succeeded.
         */
        CONNECTED,
        /**
         * A log the peer serves differs from this computer's copy. That log is not pulled again until a person
         * looks at it.
         */
        DIVERGED
    }

    // region Fields

    /**
     * This computer's coordination folder.
     */
    private final Path root;

    /**
     * The project whose logs are exchanged; a request about another is refused.
     */
    private final UUID projectId;

    /**
     * Whether a node may pull from and be pulled by this computer, read for every request.
     */
    private final Predicate<String> admitted;

    /**
     * Whether this computer keeps a copy of a node's log.
     */
    private final Predicate<String> copied;

    /**
     * Run after a pull that placed entries of another computer.
     */
    private final Runnable afterArrivals;

    /**
     * Run after every pull that got the peer's heads.
     */
    private final Runnable afterPull;

    /**
     * The attached session of each peer.
     */
    private final Map<String, PeerSession> sessions = new ConcurrentHashMap<>();

    /**
     * How the last exchange with each peer went.
     */
    private final Map<String, State> states = new ConcurrentHashMap<>();

    /**
     * The entry count each peer was last told of, so a notice is sent only when it changed.
     */
    private final Map<String, Long> noticed = new ConcurrentHashMap<>();

    /**
     * Logs whose copy differs from what a peer served; they are not pulled again from anyone.
     */
    private final Set<String> divergedLogs = ConcurrentHashMap.newKeySet();

    /**
     * Peers with a pull queued on the worker, so that a burst of notices queues one pull.
     */
    private final Set<String> pullQueued = ConcurrentHashMap.newKeySet();

    /**
     * This computer's own claims whose connected computers are being asked now.
     */
    private final Map<WorkIntentId, Checking> checking = new ConcurrentHashMap<>();

    /**
     * This computer's own claims that gave way. Each stays in the log until its release is appended, after the
     * agent's process has its answer; meanwhile it must not count against the claim it gave way to.
     */
    private final Set<WorkIntentId> yielded = ConcurrentHashMap.newKeySet();

    /**
     * The threads that answer peers, off the Link event loop.
     */
    private final ExecutorService requests = Executors.newCachedThreadPool(daemon("synesis-log-exchange-serve"));

    /**
     * The one thread that pulls, sends notices and applies arrivals, so pulls never race each other.
     */
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(daemon("synesis-log-exchange"));

    /**
     * This computer's node, learned from the first attached session; its own log goes by it on the wire.
     */
    private volatile String ownNode;

    /**
     * Told whenever the state of a peer is set.
     */
    private volatile BiConsumer<String, State> listener = (node, state) -> {
    };

    /**
     * The long-lived store of this computer's logs, opened on first use.
     */
    private PredictionEventStore store;

    // region Constructors

    /**
     * Starts exchanging one project's logs.
     *
     * @param root          this computer's coordination folder
     * @param projectId     the project
     * @param admitted      whether a node may pull from and be pulled by this computer, read for every request
     * @param copied        whether this computer keeps a copy of a node's log: on the owner's computer only its
     *                      members' (a signature proves who wrote an entry, not that the writer belongs to the
     *                      project); on a member every log the owner's computer serves, until membership is in the
     *                      owner's log (ADR-0098 step 6)
     * @param afterArrivals called on the exchange thread after a pull that brought entries of another computer, so
     *                      this computer can act on what the logs name without an agent of its own (the merge
     *                      driver, a member following {@code main}); it must not block
     */
    public LogExchange(Path root, UUID projectId, Predicate<String> admitted, Predicate<String> copied, Runnable afterArrivals) {
        this(root, projectId, admitted, copied, afterArrivals, () -> {
        });
    }

    /**
     * Opens the exchange with a second hook that runs after every pull that reached its peer, whether or not it
     * brought entries. A thing that depends on the logs <em>and</em> on something that arrives by another path (the
     * commit a log entry names) is level-triggered by it: the pull that brought the entries is not always the last
     * piece to arrive, and a hook that ran only then would never run again.
     *
     * @param root          this computer's coordination folder
     * @param projectId     the project
     * @param admitted      see the other constructor
     * @param copied        see the other constructor
     * @param afterArrivals see the other constructor
     * @param afterPull     called on the exchange thread after each pull that got the peer's heads, at least every
     *                      {@value #PULL_INTERVAL_SECONDS} seconds while connected; it must not block, and must be
     *                      safe to repeat
     */
    public LogExchange(Path root, UUID projectId, Predicate<String> admitted, Predicate<String> copied, Runnable afterArrivals, Runnable afterPull) {
        this.afterPull = CoordinationNullException.requireNonNull(afterPull, "afterPull");
        this.root = CoordinationNullException.requireNonNull(root, "root");
        this.projectId = CoordinationNullException.requireNonNull(projectId, "project ID");
        this.admitted = CoordinationNullException.requireNonNull(admitted, "admitted");
        this.copied = CoordinationNullException.requireNonNull(copied, "copied");
        this.afterArrivals = CoordinationNullException.requireNonNull(afterArrivals, "afterArrivals");
        worker.scheduleWithFixedDelay(surviving(this::pullAll), PULL_INTERVAL_SECONDS, PULL_INTERVAL_SECONDS, TimeUnit.SECONDS);
        worker.scheduleWithFixedDelay(surviving(this::noticeAll), NOTICE_CHECK_MILLIS, NOTICE_CHECK_MILLIS, TimeUnit.MILLISECONDS);
        worker.execute(this::takeWaiting);
    }

    // region Public methods

    /**
     * Tells whether this exchange answers a message: a notice, a request for heads, a pull, or a question about a
     * claim.
     *
     * @param message a decoded replication message
     * @return true for the kinds served here
     */
    public static boolean serves(ReplicationMessage message) {
        return message instanceof ReplicationMessage.Notice
                || message instanceof ReplicationMessage.Heads
                || message instanceof ReplicationMessage.Pull
                || message instanceof ReplicationMessage.ClaimSeen;
    }

    /**
     * Exchanges logs over an authenticated session from now on, starting with a pull.
     *
     * @param session an authenticated, control-ready session whose remote node is admitted
     */
    public void attach(PeerSession session) {
        var node = session.remoteNodeId();
        ownNode = session.localNodeId();
        sessions.put(node, session);
        noticed.remove(node);
        // What the last session's exchanges said says nothing about this one: its first pull is always reported, even
        // when it fails as the last one did. A log that diverged stays diverged until a person looks at it
        states.computeIfPresent(node, (peer, last) -> last == State.DIVERGED ? last : null);
        session.terminalCompletion().whenComplete((ignored, failure) -> {
            if (sessions.remove(node, session)) {
                setState(node, State.DISCONNECTED);
            }
        });
        requestPull(node);
    }

    /**
     * Registers a claim an agent's process of this computer is about to append (loopback only).
     *
     * @param intent the claim, as the process sends it
     * @return the encoded answer, always empty
     */
    public byte[] registerClaim(ReplicationMessage.ClaimIntent intent) {
        try {
            var lane = CollaborationCodec.decodeIntent(intent.intent());
            if (intent.project().equals(projectId)) {
                expireRegistrations();
                checking.computeIfAbsent(lane.identity(), id -> new Checking(lane.selectors()));
            }
        } catch (IOException malformed) {
            return refusal(MESSAGE_INVALID);
        }
        return claimAnswer(NO_OBJECTION);
    }

    /**
     * Asks every connected computer whether a claim this computer just appended may stand, before its agent is
     * answered (ADR-0098 step 4, "Claims are locks wherever they can be checked"). Called for an agent's process,
     * which reaches this server over loopback.
     *
     * <p>The claim gives way when a connected computer holds an overlapping active claim whose own check has
     * finished, or when both are being checked at once and the other computer's node ID is lower; a computer that
     * asks this one about an overlapping claim while this one checks, with a lower node ID, makes this one give way
     * too, so of two claims made at the same moment exactly the lower node's stands. A computer that does not answer
     * in five seconds counts as not connected.</p>
     *
     * @param seen the claim, as the agent's process sends it
     * @return the encoded answer: empty code when the claim stands, {@code OVERLAPPING_CLAIM} when it gives way
     */
    public byte[] checkClaim(ReplicationMessage.ClaimSeen seen) {
        WorkIntent claim;
        try {
            claim = claimOf(seen);
        } catch (IOException malformed) {
            return refusal(MESSAGE_INVALID);
        }

        if (claim == null || !seen.project().equals(projectId)) {
            return claimAnswer(NO_OBJECTION);
        }

        // A question about this claim may have arrived between its append and now, and marked it already
        var mine = checking.computeIfAbsent(claim.identity(), id -> new Checking(claim.selectors()));
        mine.running = true;
        try {
            var verdict = askConnected(ReplicationCodec.encode(seen));
            if (mine.lost) {
                verdict = OVERLAPPING_CLAIM;
            }

            if (!verdict.isEmpty()) {
                yielded.add(claim.identity());
            }
            return claimAnswer(verdict);
        } finally {
            checking.remove(claim.identity());
        }
    }

    /**
     * Answers a message of a peer, off the Link event loop.
     *
     * @param sender  the authenticated remote node
     * @param message a message {@link #serves} accepts
     * @return the encoded answer
     */
    public CompletableFuture<byte[]> serve(String sender, ReplicationMessage message) {
        return CompletableFuture.supplyAsync(() -> answer(sender, message), requests);
    }

    /**
     * How the last exchange with a peer went.
     *
     * @param node the peer
     * @return its state; disconnected when it never had a session
     */
    public State state(String node) {
        return states.getOrDefault(node, State.DISCONNECTED);
    }

    /**
     * The sessions of admitted peers that are live now, for other protocols that ride on them (Code over Link).
     *
     * @return each peer's node and its session
     */
    public Map<String, PeerSession> liveSessions() {
        Map<String, PeerSession> live = new LinkedHashMap<>();
        sessions.forEach((node, session) -> {
            if (admitted.test(node) && Sessions.live(session)) {
                live.put(node, session);
            }
        });
        return Map.copyOf(live);
    }

    /**
     * Tells a listener whenever the state of a peer is set, on the exchange thread; it must not block.
     *
     * @param watcher receives the peer and its state
     */
    public void watch(BiConsumer<String, State> watcher) {
        listener = CoordinationNullException.requireNonNull(watcher, "watcher");
    }

    /**
     * Asks every attached peer for what it holds now, without waiting for the interval.
     */
    public void pullNow() {
        sessions.keySet().forEach(this::requestPull);
    }

    /**
     * Stops exchanging. Sessions belong to their owner and are not closed.
     */
    @Override
    public void close() {
        worker.shutdownNow();
        requests.shutdownNow();
        try {
            // A pull still running must not touch the coordination folder after its owner stopped it
            worker.awaitTermination(CLOSE_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    // region Package methods shared by the leader and member sides

    /**
     * Answers one Link application payload of a peer: a request this exchange serves is answered off the Link event
     * loop, anything else is refused at once.
     *
     * @param sender  the authenticated remote node
     * @param payload the payload as it arrived
     * @return the encoded answer
     */
    CompletableFuture<byte[]> handle(String sender, byte[] payload) {
        if (!ReplicationCodec.looksLike(payload)) {
            return CompletableFuture.completedFuture(refusal(UNSUPPORTED));
        }

        try {
            var message = ReplicationCodec.decode(payload);
            if (serves(message)) {
                return serve(sender, message);
            }
        } catch (CoordinationException malformed) {
            return CompletableFuture.completedFuture(refusal(malformed.code()));
        }
        // A proposal of a step-2 member: since step 4 every computer appends to its own log
        return CompletableFuture.completedFuture(refusal(UNSUPPORTED));
    }

    /**
     * Answers one request an agent's process of this computer sent over loopback: the registration or the check of
     * a claim. Since step 4 a process appends to this computer's own log and never proposes or pulls.
     *
     * @param request an encoded request
     * @return the encoded answer; never throws
     */
    byte[] relay(byte[] request) {
        try {
            var message = ReplicationCodec.decode(request);
            if (message instanceof ReplicationMessage.ClaimIntent intent) {
                return registerClaim(intent);
            }

            if (message instanceof ReplicationMessage.ClaimSeen seen) {
                return checkClaim(seen);
            }
        } catch (CoordinationException malformed) {
            return refusal(malformed.code());
        }
        return refusal(UNSUPPORTED);
    }

    /**
     * Encodes a refusal.
     *
     * @param code the refusal code
     * @return the encoded outcome
     */
    static byte[] refusal(String code) {
        return ReplicationCodec.encode(new ReplicationMessage.Outcome(new ProposalOutcome.Refused(code)));
    }

    /**
     * Makes daemon threads with one name, so a stopped server never keeps the process alive.
     *
     * @param name the name of every thread
     * @return the factory
     */
    static ThreadFactory daemon(String name) {
        return runnable -> {
            var thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    // region Serving peers

    /**
     * Answers one request of a peer on a serving thread.
     *
     * @param sender  the authenticated remote node
     * @param message a message {@link #serves} accepts
     * @return the encoded answer
     * @throws CompletionException when the logs cannot be read; the peer then pulls again at its next notice or
     *                             interval
     */
    private byte[] answer(String sender, ReplicationMessage message) {
        if (!admitted.test(sender)) {
            return refusal(NOT_A_MEMBER);
        }

        try {
            return switch (message) {
                case ReplicationMessage.Notice notice -> {
                    if (notice.project().equals(projectId)) {
                        requestPull(sender);
                    }
                    yield ReplicationCodec.encode(new ReplicationMessage.Noticed());
                }
                case ReplicationMessage.Heads heads -> heads.project().equals(projectId) ? ReplicationCodec.encode(new ReplicationMessage.HeadList(heads()))
                        : refusal(PROJECT_MISMATCH);
                case ReplicationMessage.Pull pull -> pull.project().equals(projectId) ? ReplicationCodec.encode(new ReplicationMessage.Entries(page(pull)))
                        : refusal(PROJECT_MISMATCH);
                case ReplicationMessage.ClaimSeen seen -> seen.project().equals(projectId) ? claimAnswer(judgeClaim(sender, seen)) : refusal(PROJECT_MISMATCH);
                default -> refusal(UNSUPPORTED);
            };
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            throw new CompletionException(failure);
        }
    }

    /**
     * Returns the heads of every log this computer holds, its own under its node ID.
     *
     * @return each log's last sequence by node; this computer's own is left out until its node is known
     * @throws IOException              when a log cannot be read
     * @throws GeneralSecurityException when a signature cannot be checked
     */
    private Map<String, Long> heads() throws IOException, GeneralSecurityException {
        Map<String, Long> heads = new LinkedHashMap<>();
        var self = ownNode;
        for (var head : store().logHeads().entrySet()) {
            if (!head.getKey().equals(PredictionEventStore.OWN_LOG)) {
                heads.put(head.getKey(), head.getValue());
            } else if (self != null) {
                heads.put(self, head.getValue());
            }
        }
        return heads;
    }

    /**
     * Returns one page of a log for a peer's pull, never larger than {@link #PAGE_BYTES} whatever the peer asked.
     *
     * @param pull the peer's pull
     * @return encoded entries in sequence order
     * @throws IOException              when the log cannot be read
     * @throws GeneralSecurityException when a signature cannot be checked
     */
    private List<byte[]> page(ReplicationMessage.Pull pull) throws IOException, GeneralSecurityException {
        var log = pull.log().equals(ownNode) ? PredictionEventStore.OWN_LOG : pull.log();
        return store().entriesAfter(log, pull.after(), pull.maxEntries(), Math.min(pull.maxBytes(), PAGE_BYTES));
    }

    // region Claims

    /**
     * Answers another computer's question about its claim: whether this computer holds an overlapping active claim
     * that the other's must give way to.
     *
     * @param sender the authenticated computer that asks
     * @param seen   its claim
     * @return {@code OVERLAPPING_CLAIM} when the sender's claim must give way, otherwise empty
     * @throws IOException              when the claim or the logs cannot be read
     * @throws GeneralSecurityException when a signature cannot be checked
     */
    private String judgeClaim(String sender, ReplicationMessage.ClaimSeen seen) throws IOException, GeneralSecurityException {
        var claim = claimOf(seen);
        if (claim == null || !PredictionEvent.decode(seen.entry()).actorNodeId().equals(sender)) {
            // Only a computer's own claim is asked about
            return NO_OBJECTION;
        }

        var self = ownNode == null ? "" : ownNode;
        expireRegistrations();
        for (var mine : checking.values()) {
            if (!overlaps(mine.selectors, claim.selectors())) {
                continue;
            }

            if (sender.compareTo(self) >= 0) {
                return OVERLAPPING_CLAIM;
            }

            mine.lost = true;
        }

        // The lanes as every process of this computer has written them
        var current = store();
        current.catchUp();
        var lanes = current.collaborationProjection();
        for (var conflict : lanes.conflicts(claim.selectors(), claim.identity())) {
            var lane = new WorkIntentId(UUID.fromString(conflict.intentId()));
            if (checking.containsKey(lane) || yielded.contains(lane)) {
                continue;
            }

            if (lanes.introducingNode(new ParticipantId(conflict.participant())).filter(sender::equals).isEmpty()) {
                return OVERLAPPING_CLAIM;
            }
        }
        return NO_OBJECTION;
    }

    /**
     * Asks every live, admitted peer one question about a claim and waits for the answers until one shared deadline.
     *
     * @param question the encoded {@link ReplicationMessage.ClaimSeen}
     * @return the last objection a peer gave, or empty when none objected in time
     */
    private String askConnected(byte[] question) {
        Map<String, CompletableFuture<byte[]>> asked = new LinkedHashMap<>();
        sessions.forEach((node, session) -> {
            if (admitted.test(node) && Sessions.live(session)) {
                try {
                    asked.put(node, session.requestApplication(question).toCompletableFuture());
                } catch (IllegalStateException unusable) {
                    // Not connected
                }
            }
        });
        var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CLAIM_WAIT_MILLIS);
        var verdict = NO_OBJECTION;
        for (var answer : asked.values()) {
            try {
                var left = Math.max(0L, deadline - System.nanoTime());
                if (ReplicationCodec.decode(answer.get(left, TimeUnit.NANOSECONDS)) instanceof ReplicationMessage.ClaimAnswer given && !given.code().isEmpty()) {
                    verdict = given.code();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            } catch (ExecutionException | TimeoutException | CoordinationException notConnected) {
                // A computer that does not answer in time counts as not connected
            }
        }
        return verdict;
    }

    /**
     * Returns the lane a claim announces.
     *
     * @param seen the claim message
     * @return the lane, or null when the entry is not a verified announcement of this project
     * @throws IOException when the entry or its lane cannot be decoded
     */
    private WorkIntent claimOf(ReplicationMessage.ClaimSeen seen) throws IOException {
        var event = PredictionEvent.decode(seen.entry());
        try {
            if (event.type() != PredictionEventType.WORK_INTENT_ANNOUNCED || !event.projectId().equals(projectId) || !event.verify()) {
                return null;
            }
        } catch (GeneralSecurityException unverifiable) {
            return null;
        }
        return CollaborationCodec.decodeIntent(event.payload());
    }

    /**
     * Drops registrations whose check never started.
     */
    private void expireRegistrations() {
        var now = System.nanoTime();
        checking.values().removeIf(registered -> !registered.running && now - registered.since > TimeUnit.MILLISECONDS.toNanos(REGISTERED_CLAIM_MILLIS));
    }

    /**
     * Tells whether any selector of one claim overlaps any selector of another.
     *
     * @param left  the selectors of one claim
     * @param right the selectors of the other
     * @return true when the claims overlap
     */
    private static boolean overlaps(List<ResourceSelector> left, List<ResourceSelector> right) {
        return left.stream().anyMatch(one -> right.stream().anyMatch(one::overlaps));
    }

    /**
     * Encodes the answer to a claim.
     *
     * @param code empty when the claim stands, otherwise why it gives way
     * @return the encoded answer
     */
    private static byte[] claimAnswer(String code) {
        return ReplicationCodec.encode(new ReplicationMessage.ClaimAnswer(code));
    }

    // region Pulling

    /**
     * Queues one pull of a peer on the worker, unless one is queued already.
     *
     * @param node the peer
     */
    private void requestPull(String node) {
        if (!pullQueued.add(node)) {
            return;
        }

        try {
            worker.execute(() -> pull(node));
        } catch (RejectedExecutionException closed) {
            pullQueued.remove(node);
        }
    }

    /**
     * Pulls every attached peer, on the interval.
     */
    private void pullAll() {
        sessions.keySet().forEach(this::pull);
    }

    /**
     * Pulls every log the peer holds further than this computer's copy, then applies what can be applied and runs
     * the hooks.
     *
     * @param node the peer
     */
    private void pull(String node) {
        pullQueued.remove(node);
        var session = sessions.get(node);
        if (!admitted.test(node)) {
            // Not asked, so nothing is known: a node accepted later is reported by its first pull, not as lost before it
            states.remove(node);
            return;
        }

        if (!Sessions.live(session)) {
            setState(node, State.DISCONNECTED);
            return;
        }

        var placed = 0;
        var reached = false;
        try {
            if (!(ask(session, new ReplicationMessage.Heads(projectId)) instanceof ReplicationMessage.HeadList list)) {
                setState(node, State.DISCONNECTED);
                return;
            }

            reached = true;
            var mine = store().logHeads();
            for (var head : list.heads().entrySet()) {
                var log = head.getKey();
                if (log.equals(session.localNodeId()) || divergedLogs.contains(log) || !copied.test(log)) {
                    continue;
                }

                placed += pullLog(node, session, log, mine.getOrDefault(log, 0L), head.getValue());
            }
            if (state(node) != State.DIVERGED) {
                setState(node, State.CONNECTED);
            }
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            LOGGER.log(System.Logger.Level.WARNING, "Pulling the logs " + node + " holds failed; it will be tried again.", failure);
            setState(node, State.DISCONNECTED);
        }

        if (placed > 0) {
            runHook(afterArrivals);
        }

        if (reached) {
            runHook(afterPull);
        }
    }

    /**
     * Pulls one log from a peer, page by page, until this computer's copy reaches the head the peer named, the peer
     * has no more, or the copy diverges.
     *
     * @param node     the peer
     * @param session  its session
     * @param log      the node whose log is pulled
     * @param held     this computer's head of that log
     * @param peerHead the head the peer named
     * @return how many entries were new to the copy
     * @throws IOException              when the peer does not answer or the copy cannot be written
     * @throws GeneralSecurityException when a signature cannot be checked
     */
    private int pullLog(String node, PeerSession session, String log, long held, long peerHead) throws IOException, GeneralSecurityException {
        var placed = 0;
        while (held < peerHead) {
            if (!(ask(session, new ReplicationMessage.Pull(projectId, log, held, PAGE_ENTRIES, PAGE_BYTES)) instanceof ReplicationMessage.Entries entries)
                    || entries.entries().isEmpty()) {
                return placed;
            }

            try {
                placed += store().placeCopies(log, entries.entries());
            } catch (CoordinationException diverged) {
                if (!diverged.code().equals(LOG_COPY_DIVERGED)) {
                    throw diverged;
                }

                LOGGER.log(System.Logger.Level.ERROR,
                        "This computer's copy of the log of " + log + " differs from the one " + node + " serves. It is not pulled again until it is repaired.",
                        diverged);
                divergedLogs.add(log);
                setState(node, State.DIVERGED);
                return placed;
            }

            var after = store().logHeads().getOrDefault(log, 0L);
            // A page that moved nothing would be asked for again forever, holding the worker every other pull needs
            if (after <= held) {
                return placed;
            }

            held = after;
        }
        return placed;
    }

    /**
     * Applies entries placed before a restart that could not be taken then.
     */
    private void takeWaiting() {
        try {
            store().takeArrivals();
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            LOGGER.log(System.Logger.Level.WARNING, "Applying the copies of other computers' logs failed.", failure);
        }
    }

    /**
     * Tells every live, admitted peer how many entries this computer holds, when that changed since it was last told.
     */
    private void noticeAll() {
        if (sessions.isEmpty()) {
            return;
        }

        var held = PredictionEventStore.recordedEvents(root);
        sessions.forEach((node, session) -> {
            if (!admitted.test(node) || !Sessions.live(session) || noticed.getOrDefault(node, -1L) == held) {
                return;
            }

            noticed.put(node, held);
            try {
                session.requestApplication(ReplicationCodec.encode(new ReplicationMessage.Notice(projectId, held)));
            } catch (IllegalStateException unusable) {
                noticed.remove(node);
            }
        });
    }

    /**
     * Sends one request to a peer and waits for its answer.
     *
     * @param session the peer's session
     * @param request the request
     * @return the decoded answer
     * @throws IOException when the peer does not answer in time, the session is unusable, or the answer is malformed
     */
    private static ReplicationMessage ask(PeerSession session, ReplicationMessage request) throws IOException {
        byte[] reply;
        try {
            reply = session.requestApplication(ReplicationCodec.encode(request)).toCompletableFuture().get(ANSWER_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted waiting for a peer", interrupted);
        } catch (ExecutionException | TimeoutException | IllegalStateException lost) {
            throw new IOException("the peer did not answer", lost);
        }
        return ReplicationCodec.decode(reply);
    }

    // region State and plumbing

    /**
     * Records the state of a peer and tells the listener when it changed.
     *
     * @param node  the peer
     * @param state its new state
     */
    private void setState(String node, State state) {
        var previous = states.put(node, state);
        if (previous != state) {
            listener.accept(node, state);
        }
    }

    /**
     * Returns the store of this computer's logs, opened on first use.
     *
     * @return the store
     * @throws IOException              when the logs cannot be read
     * @throws GeneralSecurityException when a signature cannot be checked
     */
    private synchronized PredictionEventStore store() throws IOException, GeneralSecurityException {
        if (store == null) {
            store = new PredictionEventStore(root, projectId);
        }
        return store;
    }

    /**
     * Runs a hook of the owner, whose failure must not end the pull that ran it; the next pull runs it again.
     *
     * @param hook the hook
     */
    private static void runHook(Runnable hook) {
        try {
            hook.run();
        } catch (RuntimeException hookFailed) {
            // The hook's owner tries again on its own, or the next pull runs it
        }
    }

    /**
     * Wraps a periodic round so that it survives a failure. A periodic task that throws is never run again by the
     * executor, which would end the exchange for good and leave every peer's record as it last was; one failed round
     * is logged and the next one runs.
     *
     * @param round the round
     * @return the surviving round
     */
    private static Runnable surviving(Runnable round) {
        return () -> {
            try {
                round.run();
            } catch (RuntimeException failed) {
                LOGGER.log(System.Logger.Level.WARNING, "A round of the log exchange failed; the next one runs.", failed);
            }
        };
    }

    /**
     * One own claim being checked, and whether a lower node's claim arrived meanwhile.
     */
    private static final class Checking {

        /**
         * What the claim covers.
         */
        private final List<ResourceSelector> selectors;

        /**
         * When the claim was registered, on this computer's monotonic clock.
         */
        private final long since = System.nanoTime();

        /**
         * Whether a lower node asked about an overlapping claim while this one was registered.
         */
        private volatile boolean lost;

        /**
         * Whether the check of this claim has started; a registration whose check started never expires.
         */
        private volatile boolean running;

        /**
         * Registers one claim.
         *
         * @param selectors what the claim covers
         */
        private Checking(List<ResourceSelector> selectors) {
            this.selectors = selectors;
        }
    }
}
