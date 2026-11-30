package org.synesis.workspace.lifecycle.lease;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.synesis.coordination.persistence.ProjectAppendLock;
import org.synesis.workspace.infrastructure.process.ProcessEvidenceState;
import org.synesis.workspace.infrastructure.process.ProcessInspector;

/**
 * Service orchestrating provider-session lease registration, heartbeat renewals, clean shutdown,
 * and liveness evaluation.
 *
 * <p>Transport finalization is serialized with the project append lock so the
 * process identity, persisted lease state, and terminal-history decision are observed from one
 * durable revision. A missing or reused process ID is evidence about liveness only; it never
 * transfers session authority.</p>
 *
 * @since 1.0
 */
@SuppressWarnings("DuplicatedCode")
public final class SessionLeaseService {

    // region Constants

    /**
     * Schema version of the lease records this service writes.
     */
    private static final int LEASE_SCHEMA_VERSION = 1;

    /**
     * Synesis version recorded in the lease records this service writes.
     */
    private static final String LEASE_SYNESIS_VERSION = "0.1.0-SNAPSHOT";

    // region Fields

    /**
     * Durable lease reader/writer for the external project administration area.
     */
    private final SessionLeaseStore store;

    /**
     * Process evidence source used to distinguish absence from PID reuse.
     */
    private final ProcessInspector processInspector;

    // region Constructors

    /**
     * Creates a lease service with default store and system process inspector.
     */
    public SessionLeaseService() {
        this(new SessionLeaseStore(), ProcessInspector.system());
    }

    /**
     * Creates a lease service with explicit dependencies.
     *
     * @param store            lease persistence store
     * @param processInspector process inspector instance
     */
    public SessionLeaseService(SessionLeaseStore store, ProcessInspector processInspector) {
        this.store = Objects.requireNonNull(store, "store");
        this.processInspector = Objects.requireNonNull(processInspector, "processInspector");
    }

    // region Lease helpers

    /**
     * Locates the coordination folder whose append lock serializes transport finalization.
     *
     * @param controlRoot control project root
     * @return coordination root
     */
    private static Path coordinationRoot(Path controlRoot) {
        return controlRoot.toAbsolutePath().normalize().resolve(".synesis").resolve("coordination");
    }

    /**
     * Copies a lease into another state.
     *
     * @param previous         lease
     * @param state            new state
     * @param refreshHeartbeat whether to stamp the heartbeat with the current time
     * @return the copy
     */
    private static SessionLeaseRecord copyWithState(SessionLeaseRecord previous, SessionLeaseState state, boolean refreshHeartbeat) {
        return new SessionLeaseRecord(previous.schemaVersion(),
                previous.projectId(),
                previous.provider(),
                previous.connectionInstanceId(),
                previous.workerNodeId(),
                previous.sessionId(),
                previous.processIdentity(),
                previous.synesisVersion(),
                previous.createdAtEpochMillis(),
                refreshHeartbeat ? System.currentTimeMillis() : previous.lastHeartbeatEpochMillis(),
                state);
    }

    /**
     * Tells whether the transport result of a lease is already recorded.
     *
     * @param state lease state
     * @return whether it is a clean close or an abnormal disconnect
     */
    private static boolean isTerminalTransportFinalized(SessionLeaseState state) {
        return state == SessionLeaseState.TERMINAL_DISCONNECTED || state == SessionLeaseState.CLOSED_CLEANLY;
    }

    // region Public methods

    /**
     * Registers a new session lease or renews an existing lease with fresh heartbeat timestamp.
     *
     * @param controlRoot          control project root path
     * @param projectId            project identity
     * @param provider             provider name
     * @param connectionInstanceId connection instance ID
     * @param workerNodeId         worker node ID
     * @param sessionId            session ID
     * @param policy               lease policy configuration
     * @return updated session lease record
     * @throws IOException if persisting lease fails
     */
    public SessionLeaseRecord createOrRenewLease(Path controlRoot, String projectId, String provider, String connectionInstanceId, String workerNodeId, String sessionId, SessionLeasePolicy policy) throws IOException {
        Objects.requireNonNull(controlRoot, "controlRoot");
        Objects.requireNonNull(projectId, "projectId");
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(connectionInstanceId, "connectionInstanceId");
        Objects.requireNonNull(workerNodeId, "workerNodeId");
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(policy, "policy");

        long now = policy.nowMillis();

        Optional<SessionLeaseRecord> existing = store.load(controlRoot, connectionInstanceId);

        if (existing.isPresent() && (existing.get().leaseState() == SessionLeaseState.TERMINAL_AUTHORITY_CONFIRMED || existing.get().leaseState() == SessionLeaseState.TERMINAL_DISCONNECTED)) {
            return existing.get();
        }

        SessionProcessIdentity processIdentity;
        long createdAt;

        if (existing.isPresent()) {
            SessionLeaseRecord prev = existing.get();
            processIdentity = prev.processIdentity();
            createdAt = prev.createdAtEpochMillis();
        } else {
            processIdentity = reservedKeeper(controlRoot, connectionInstanceId, now).orElseGet(() -> identityOf(ProcessHandle.current(), now, UUID.randomUUID().toString()));
            createdAt = now;
        }

        return saveLease(controlRoot, projectId, provider, connectionInstanceId, workerNodeId, sessionId, processIdentity, createdAt, now);
    }

    /**
     * Writes an active lease.
     *
     * @param controlRoot          control project root
     * @param projectId            project identity
     * @param provider             provider name
     * @param connectionInstanceId connection identity
     * @param workerNodeId         worker node identity
     * @param sessionId            session identity
     * @param processIdentity      process the lease names
     * @param createdAt            creation time
     * @param now                  heartbeat time
     * @return the written lease
     * @throws IOException if the lease cannot be written
     */
    private SessionLeaseRecord saveLease(Path controlRoot,
            String projectId,
            String provider,
            String connectionInstanceId,
            String workerNodeId,
            String sessionId,
            SessionProcessIdentity processIdentity,
            long createdAt,
            long now) throws IOException {

        SessionLeaseRecord updated = new SessionLeaseRecord(LEASE_SCHEMA_VERSION, projectId, provider, connectionInstanceId, workerNodeId, sessionId, processIdentity, LEASE_SYNESIS_VERSION, createdAt, now, SessionLeaseState.ACTIVE);

        store.save(controlRoot, updated);
        return updated;
    }

    /**
     * Marks an existing lease as cleanly closed upon stdio EOF or graceful shutdown.
     *
     * <p>The no-PID overload is retained for callers that only observe the
     * connection. It will not overwrite an already terminal transport result; supervised callers
     * should use the PID-checked overload.</p>
     *
     * @param controlRoot          control project root path
     * @param connectionInstanceId connection instance ID
     * @return {@code false} when the project lock or the lease store was unavailable and the closure
     *         is therefore not recorded; {@code true} when it is recorded or there was nothing to
     *         record
     */
    public boolean markClosedCleanly(Path controlRoot, String connectionInstanceId) {
        Objects.requireNonNull(controlRoot, "controlRoot");
        Objects.requireNonNull(connectionInstanceId, "connectionInstanceId");

        try (ProjectAppendLock appendLock = ProjectAppendLock.acquire(coordinationRoot(controlRoot))) {
            if (!appendLock.isHeld()) {
                return false;
            }
            Optional<SessionLeaseRecord> existing = store.load(controlRoot, connectionInstanceId);
            if (existing.isEmpty()) {
                return true;
            }
            SessionLeaseRecord previous = existing.get();
            if (previous.leaseState() == SessionLeaseState.CLOSED_CLEANLY || previous.leaseState() == SessionLeaseState.TERMINAL_DISCONNECTED) {
                return true;
            }

            SessionLeaseState targetState = SessionLeaseState.CLOSED_CLEANLY;
            store.save(controlRoot, copyWithState(previous, targetState, true));
            return true;
        } catch (IOException ignored) {
            // A failed finalization remains available for durable reconciliation.
            return false;
        }
    }

    /**
     * Persists the first verified abnormal transport result for an exact terminal-authority lease.
     * Nonterminal leases are deliberately left in their existing stale/recovery lifecycle, and a
     * clean terminal result cannot be rewritten as abnormal.
     *
     * <p>The expected PID is checked while the append lock is held, preventing
     * a late callback from a replaced process from classifying the replacement connection.</p>
     *
     * @param controlRoot          control project root path
     * @param connectionInstanceId exact connection instance ID
     * @param expectedPid          process ID whose abnormal exit was observed
     * @return {@code true} when the abnormal result is durable or was already durable for the exact
     *         process
     */
    public boolean markTerminalDisconnected(Path controlRoot, String connectionInstanceId, long expectedPid) {
        Objects.requireNonNull(controlRoot, "controlRoot");
        Objects.requireNonNull(connectionInstanceId, "connectionInstanceId");

        try (ProjectAppendLock appendLock = ProjectAppendLock.acquire(coordinationRoot(controlRoot))) {
            if (!appendLock.isHeld()) {
                return false;
            }
            Optional<SessionLeaseRecord> existing = store.load(controlRoot, connectionInstanceId);
            if (existing.isEmpty() || existing.get().processIdentity().pid() != expectedPid) {
                return false;
            }
            SessionLeaseRecord previous = existing.get();
            if (previous.leaseState() == SessionLeaseState.TERMINAL_DISCONNECTED) {
                return true;
            }
            if (previous.leaseState() != SessionLeaseState.TERMINAL_AUTHORITY_CONFIRMED) {
                return false;
            }
            store.save(controlRoot, copyWithState(previous, SessionLeaseState.TERMINAL_DISCONNECTED, false));
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }

    /**
     * Marks a lease cleanly closed only when it still refers to the expected supervised process. A
     * late callback from an older process therefore cannot close a replacement lease on the same
     * connection.
     *
     * <p>The process check and state transition are one locked operation. If a
     * terminal-authority lease refers to a no-longer-observed process, the method records terminal
     * disconnection and still returns {@code false} because the caller did not close the expected
     * process.</p>
     *
     * @param controlRoot          control project root path
     * @param connectionInstanceId connection instance ID
     * @param expectedPid          process ID observed at close time
     * @return {@code true} when the exact process lease was closed
     */
    public boolean markClosedCleanly(Path controlRoot, String connectionInstanceId, long expectedPid) {
        Objects.requireNonNull(controlRoot, "controlRoot");
        Objects.requireNonNull(connectionInstanceId, "connectionInstanceId");
        try (ProjectAppendLock appendLock = ProjectAppendLock.acquire(coordinationRoot(controlRoot))) {
            if (!appendLock.isHeld()) {
                return false;
            }
            Optional<SessionLeaseRecord> existing = store.load(controlRoot, connectionInstanceId);
            if (existing.isEmpty()) {
                return false;
            }
            SessionLeaseRecord previous = existing.get();
            if (previous.processIdentity().pid() != expectedPid) {
                if (previous.leaseState() == SessionLeaseState.TERMINAL_AUTHORITY_CONFIRMED && terminalProcessIsNotLive(previous)) {
                    store.save(controlRoot, copyWithState(previous, SessionLeaseState.TERMINAL_DISCONNECTED, false));
                }
                return false;
            }
            if (isTerminalTransportFinalized(previous.leaseState())) {
                return false;
            }
            store.save(controlRoot, copyWithState(previous, SessionLeaseState.CLOSED_CLEANLY, true));
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }

    /**
     * Makes the calling process the keeper of a connection's lease and refreshes its heartbeat, so the
     * session stays live while the process it started is stopped and will be started again on the same
     * connection (ADR-0099, amendment: a waiting agent keeps its session).
     *
     * <p>Only a lease that names the caller itself, or a live process descended from it, is taken: a
     * process can keep only the sessions of processes it started. A closed or terminal lease is never
     * reopened. The liveness rule is unchanged: a live keeper with a fresh heartbeat is
     * {@link SessionLeaseState#ACTIVE}, and a keeper that is gone is an absence like any other. A
     * keeper's heartbeat younger than the policy's heartbeat interval is left as it is.</p>
     *
     * @param controlRoot          control project root
     * @param connectionInstanceId exact connection identity
     * @param policy               lease policy, for the clock and the heartbeat interval
     * @return {@code true} when the caller keeps the lease; {@code false} when it cannot: there is no
     *         lease, it is closed or terminal, or it names a process the caller did not start
     * @throws IOException when the project lock or the lease store was unavailable, so nothing was
     *                     decided and the caller may ask again
     */
    public boolean keep(Path controlRoot, String connectionInstanceId, SessionLeasePolicy policy) throws IOException {
        Objects.requireNonNull(controlRoot, "controlRoot");
        Objects.requireNonNull(connectionInstanceId, "connectionInstanceId");
        Objects.requireNonNull(policy, "policy");
        ProcessHandle keeper = ProcessHandle.current();
        Optional<SessionLeaseRecord> current = store.load(controlRoot, connectionInstanceId);
        if (current.isPresent() && current.get().leaseState() == SessionLeaseState.ACTIVE && current.get().processIdentity().pid() == keeper.pid()
                && policy.nowMillis() - current.get().lastHeartbeatEpochMillis() < policy.heartbeatInterval().toMillis()) {
            return true;
        }
        try (ProjectAppendLock appendLock = ProjectAppendLock.acquire(coordinationRoot(controlRoot))) {
            if (!appendLock.isHeld()) {
                throw new IOException("event append lock unavailable");
            }
            Optional<SessionLeaseRecord> existing = store.load(controlRoot, connectionInstanceId);
            if (existing.isEmpty() || existing.get().leaseState() != SessionLeaseState.ACTIVE) {
                return false;
            }
            SessionLeaseRecord previous = existing.get();
            SessionProcessIdentity named = previous.processIdentity();
            if (named.pid() != keeper.pid() && !startedBy(keeper, named)) {
                return false;
            }
            store.save(controlRoot, new SessionLeaseRecord(previous.schemaVersion(), previous.projectId(), previous.provider(), previous.connectionInstanceId(), previous.workerNodeId(),
                    previous.sessionId(), identityOf(keeper, policy.nowMillis(), named.connectionNonce()), previous.synesisVersion(), previous.createdAtEpochMillis(), policy.nowMillis(),
                    SessionLeaseState.ACTIVE));
            return true;
        }
    }

    /**
     * Names the calling process as the keeper of a connection that no process has opened yet, so the
     * lease is created naming it (ADR-0099, amendment). A process that opened its lease and reached
     * end of input before its keeper's first look had closed the lease, and its agent lost the
     * session it was meant to keep. Only the process that opens the lease decides: it names the
     * reserved keeper when that keeper is alive and the opening process descends from it, the same
     * rule {@link #keep} applies afterwards, and otherwise names itself as before.
     *
     * @param controlRoot          control project root
     * @param connectionInstanceId exact connection identity, not yet given to any process
     * @throws IOException when the reservation cannot be written; the lease is then kept only once the
     *                     keeper looks, as before
     */
    public void reserveKeeper(Path controlRoot, String connectionInstanceId) throws IOException {
        Objects.requireNonNull(controlRoot, "controlRoot");
        Objects.requireNonNull(connectionInstanceId, "connectionInstanceId");
        ProcessHandle keeper = ProcessHandle.current();
        // Without its start time a reused pid could not be told from the keeper, so nothing is reserved
        long start = keeper.info().startInstant().map(Instant::toEpochMilli).orElseThrow(() -> new IOException("keeper start time unknown"));
        store.saveKeeper(controlRoot, connectionInstanceId, keeper.pid(), start);
    }

    /**
     * Forgets the keeper reserved for a connection that has ended.
     *
     * @param controlRoot          control project root
     * @param connectionInstanceId exact connection identity
     * @throws IOException when the reservation cannot be removed
     */
    public void releaseKeeper(Path controlRoot, String connectionInstanceId) throws IOException {
        store.deleteKeeper(Objects.requireNonNull(controlRoot, "controlRoot"), Objects.requireNonNull(connectionInstanceId, "connectionInstanceId"));
    }

    // region Keeper helpers

    /**
     * Finds the reserved keeper of a connection, when it is alive, its start time is the reserved one, and the calling
     * process descends from it. Any doubt names the caller itself, as before.
     *
     * @param controlRoot          control project root
     * @param connectionInstanceId connection identity
     * @param now                  current time, for an identity without a start time
     * @return the keeper's identity, or empty
     */
    private Optional<SessionProcessIdentity> reservedKeeper(Path controlRoot, String connectionInstanceId, long now) {
        ProcessHandle self = ProcessHandle.current();
        return store.loadKeeper(controlRoot, connectionInstanceId)
                .flatMap(reserved -> ProcessHandle.of(reserved.pid())
                        .filter(keeper -> keeper.isAlive() && keeper.info().startInstant().map(Instant::toEpochMilli).map(start -> start == reserved.processStartTime()).orElse(false)))
                .filter(keeper -> keeper.pid() == self.pid() || keeper.descendants().anyMatch(descendant -> descendant.pid() == self.pid()))
                .map(keeper -> identityOf(keeper, now, UUID.randomUUID().toString()));
    }

    /**
     * Tells whether the named process is alive and descended from the keeper, its start time fencing a reused pid.
     *
     * @param keeper calling process
     * @param named  process the lease names
     * @return whether the keeper started it
     */
    private static boolean startedBy(ProcessHandle keeper, SessionProcessIdentity named) {
        // An unknown start time used to count as a match, which let a reused pid in the keeper's tree pass the fence
        return keeper.descendants().anyMatch(descendant -> descendant.pid() == named.pid() && descendant.isAlive()
                && descendant.info().startInstant().map(Instant::toEpochMilli).map(start -> start == named.processStartTime()).orElse(false));
    }

    /**
     * Captures a process's identity for a lease.
     *
     * @param process process
     * @param now     time recorded when its start time is unknown
     * @param nonce   connection nonce
     * @return the identity
     */
    private static SessionProcessIdentity identityOf(ProcessHandle process, long now, String nonce) {
        var executable = process.info().command().orElse("java");
        long start = process.info().startInstant().map(Instant::toEpochMilli).orElse(now);
        return new SessionProcessIdentity(process.pid(), executable, process.info().commandLine().orElse(executable), start, nonce);
    }

    // region Evidence

    /**
     * Asks the inspector about the process a lease names.
     *
     * @param record lease
     * @return process evidence
     */
    private ProcessEvidenceState evidence(SessionLeaseRecord record) {
        return processInspector.evaluateEvidence(record.processIdentity().pid(),
                record.processIdentity().executableIdentity(),
                record.processIdentity().commandLine(),
                record.processIdentity().processStartTime());
    }

    /**
     * Tells whether the process a lease names is gone, reused or cannot be inspected.
     *
     * @param record lease
     * @return whether it is not known to be live
     */
    private boolean terminalProcessIsNotLive(SessionLeaseRecord record) {
        ProcessEvidenceState evidence = evidence(record);
        return evidence == ProcessEvidenceState.NOT_OBSERVED || evidence == ProcessEvidenceState.PID_REUSED_OR_MISMATCHED || evidence == ProcessEvidenceState.PROCESS_EVIDENCE_UNAVAILABLE;
    }

    /**
     * Persists the server-confirmed terminal-authority marker for one exact connection.  The marker
     * is monotonic and is never changed back to {@link SessionLeaseState#ACTIVE} by a later lease
     * renewal.
     *
     * <p>This marker is a durable authority fence, not a transport-close
     * result. The subsequent clean or abnormal transport classification is recorded separately and
     * must preserve the marker's terminal history.</p>
     *
     * @param controlRoot          control project root
     * @param connectionInstanceId exact connection identity
     * @return true when the exact lease was marked or was already marked
     */
    public boolean markTerminalAuthorityConfirmed(Path controlRoot, String connectionInstanceId) {
        Objects.requireNonNull(controlRoot, "controlRoot");
        Objects.requireNonNull(connectionInstanceId, "connectionInstanceId");
        Optional<SessionLeaseRecord> existing = store.load(controlRoot, connectionInstanceId);
        if (existing.isEmpty()) {
            return false;
        }
        SessionLeaseRecord previous = existing.get();
        if (previous.leaseState() == SessionLeaseState.TERMINAL_AUTHORITY_CONFIRMED) {
            return true;
        }
        if (previous.leaseState() == SessionLeaseState.CLOSED_CLEANLY) {
            return false;
        }
        try {
            store.save(controlRoot, copyWithState(previous, SessionLeaseState.TERMINAL_AUTHORITY_CONFIRMED, true));
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }

    /**
     * Evaluates derived liveness state for a session lease record.
     *
     * @param record lease record to evaluate
     * @param policy lease policy configuration
     * @return derived session lease state
     */
    public SessionLeaseState evaluateLiveness(SessionLeaseRecord record, SessionLeasePolicy policy) {
        Objects.requireNonNull(record, "record");
        Objects.requireNonNull(policy, "policy");

        if (record.leaseState() == SessionLeaseState.CLOSED_CLEANLY) {
            return SessionLeaseState.CLOSED_CLEANLY;
        }

        boolean terminalAuthority = record.leaseState() == SessionLeaseState.TERMINAL_AUTHORITY_CONFIRMED || record.leaseState() == SessionLeaseState.TERMINAL_DISCONNECTED;

        long now = policy.nowMillis();
        Duration elapsedSinceHeartbeat = Duration.ofMillis(Math.max(0, now - record.lastHeartbeatEpochMillis()));

        ProcessEvidenceState processEvidence = evidence(record);

        if (processEvidence == ProcessEvidenceState.LIVE_VERIFIED) {
            if (terminalAuthority) {
                return SessionLeaseState.TERMINAL_AUTHORITY_CONFIRMED;
            }
            if (elapsedSinceHeartbeat.compareTo(policy.suspectedStaleThreshold()) <= 0) {
                return SessionLeaseState.ACTIVE;
            } else {
                return SessionLeaseState.SUSPECTED_STALE;
            }
        }

        if (processEvidence == ProcessEvidenceState.PID_REUSED_OR_MISMATCHED || processEvidence == ProcessEvidenceState.PROCESS_EVIDENCE_UNAVAILABLE) {
            if (terminalAuthority) {
                return SessionLeaseState.TERMINAL_DISCONNECTED;
            }
            return SessionLeaseState.AMBIGUOUS;
        }

        if (processEvidence == ProcessEvidenceState.NOT_OBSERVED) {
            if (terminalAuthority) {
                return SessionLeaseState.TERMINAL_DISCONNECTED;
            }
            if (elapsedSinceHeartbeat.compareTo(policy.abandonmentGracePeriod()) >= 0) {
                return SessionLeaseState.RECOVERY_ELIGIBLE;
            } else {
                return SessionLeaseState.SUSPECTED_STALE;
            }
        }

        return SessionLeaseState.AMBIGUOUS;
    }

    /**
     * Returns the exact grace-period deadline when process absence is verified and recovery is
     * waiting only for that deadline. Ambiguous or live process evidence has no projected deadline.
     *
     * @param record lease being evaluated
     * @param policy liveness thresholds and clock
     * @return a future recovery deadline, or empty when no safe deadline can be projected
     */
    public OptionalLong recoveryDeadlineEpochMillis(SessionLeaseRecord record, SessionLeasePolicy policy) {
        Objects.requireNonNull(record, "record");
        Objects.requireNonNull(policy, "policy");
        if (record.leaseState() == SessionLeaseState.CLOSED_CLEANLY
                || record.leaseState() == SessionLeaseState.TERMINAL_AUTHORITY_CONFIRMED
                || record.leaseState() == SessionLeaseState.TERMINAL_DISCONNECTED) {
            return OptionalLong.empty();
        }
        if (evidence(record) != ProcessEvidenceState.NOT_OBSERVED) {
            return OptionalLong.empty();
        }
        long deadline;
        try {
            deadline = Math.addExact(record.lastHeartbeatEpochMillis(), policy.abandonmentGracePeriod().toMillis());
        } catch (ArithmeticException overflow) {
            deadline = Long.MAX_VALUE;
        }
        return deadline > policy.nowMillis() ? OptionalLong.of(deadline) : OptionalLong.empty();
    }
}
