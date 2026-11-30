package org.synesis.workspace.lifecycle.reconciliation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.synesis.coordination.application.WorkIntentService;
import org.synesis.coordination.domain.collaboration.Participant;
import org.synesis.coordination.domain.command.CoordinationCommand;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.lifecycle.lease.SessionLeasePolicy;
import org.synesis.workspace.lifecycle.lease.SessionLeaseRecord;
import org.synesis.workspace.lifecycle.lease.SessionLeaseService;
import org.synesis.workspace.lifecycle.lease.SessionLeaseStore;
import org.synesis.workspace.lifecycle.recovery.RecoverySnapshotService;

/**
 * Core application service for discovering, planning, and executing crash reconciliation and fenced lane recovery.
 *
 * <p>Recovery fences a lane and reserves its evidence; it never releases claims on its own judgement, selects another
 * participant, or bypasses continuation grants. A lease becomes a recovery candidate only when its process is
 * verified absent past the grace period, or its connection closed cleanly, and its participant is neither terminal nor
 * already held. Every action re-reads the participant's durable state before it runs, so a stale plan does nothing.</p>
 *
 * @since 1.0
 */
public final class ReconciliationService {

    // region Constants

    /**
     * Schema version of the plan entries this service writes.
     */
    private static final int ENTRY_SCHEMA_VERSION = 1;

    // region Fields

    /**
     * Locates the project.
     */
    private final ProjectApplicationService projectService;

    /**
     * Judges each lease's liveness.
     */
    private final SessionLeaseService leaseService;

    /**
     * Lists the project's leases.
     */
    private final SessionLeaseStore leaseStore;

    /**
     * Persists and verifies plans.
     */
    private final ReconciliationPlanStore planStore;

    // region Constructors

    /**
     * Creates a reconciliation service with default dependencies.
     */
    public ReconciliationService() {
        this(new ProjectApplicationService(), new SessionLeaseService(), new SessionLeaseStore(), new ReconciliationPlanStore());
    }

    /**
     * Creates a reconciliation service with explicit dependencies.
     *
     * @param projectService project application service
     * @param leaseService   session lease service
     * @param leaseStore     session lease store
     * @param planStore      reconciliation plan store
     */
    public ReconciliationService(ProjectApplicationService projectService, SessionLeaseService leaseService, SessionLeaseStore leaseStore, ReconciliationPlanStore planStore) {
        this.projectService = Objects.requireNonNull(projectService, "projectService");
        this.leaseService = Objects.requireNonNull(leaseService, "leaseService");
        this.leaseStore = Objects.requireNonNull(leaseStore, "leaseStore");
        this.planStore = Objects.requireNonNull(planStore, "planStore");
    }

    // region Public methods

    /**
     * Discovers session leases and interrupted integrations, returning a discovery summary.
     *
     * @param controlRoot control project root path
     * @return discovery summary
     * @throws ProjectApplicationService.ProjectApplicationException if project discovery fails
     * @throws IOException                                           if lease or collaboration state cannot be read
     */
    public ReconciliationDiscoverySummary discover(Path controlRoot) throws ProjectApplicationService.ProjectApplicationException, IOException {
        Objects.requireNonNull(controlRoot, "controlRoot");
        var root = controlRoot.toAbsolutePath().normalize();
        var location = projectService.locate(root);
        var policy = new SessionLeasePolicy();
        var leases = leaseStore.listAll(root);
        var participantStates = participantStates(location);
        var activeCount = 0;
        var staleCount = 0;
        var recoveryEligibleCount = 0;
        var ambiguousCount = 0;
        var entries = new ArrayList<ReconciliationPlanEntry>();
        for (var lease : leases) {
            switch (leaseService.evaluateLiveness(lease, policy)) {
                case ACTIVE -> activeCount++;
                case SUSPECTED_STALE -> staleCount++;
                case AMBIGUOUS -> ambiguousCount++;
                case RECOVERY_ELIGIBLE -> {
                    recoveryEligibleCount++;
                    planSuspendAndHold(entries, lease, participantStates, "session_recovery_eligible", "Fence old authority without releasing claims");
                }
                case CLOSED_CLEANLY -> {
                    // EOF proves this exact connection has ended, so unfinished claims can be snapshotted at once without
                    // the abrupt-loss grace period; clean transport closure never completes a lane
                    recoveryEligibleCount++;
                    planSuspendAndHold(entries, lease, participantStates, "transport_closed_cleanly", "Fence closed connection authority without releasing claims");
                }
                default -> {
                    // A terminal-authority lease is finalized through its own path, not by recovery
                }
            }
        }

        var executableCount = (int) entries.stream().filter(ReconciliationPlanEntry::executable).count();
        return new ReconciliationDiscoverySummary(location.projectId().toString(),
                System.currentTimeMillis(),
                leases.size(),
                activeCount,
                staleCount,
                recoveryEligibleCount,
                ambiguousCount,
                0,
                executableCount,
                Collections.unmodifiableList(entries));
    }

    /**
     * Generates and persists an immutable reconciliation plan.
     *
     * @param controlRoot control project root path
     * @return persisted reconciliation plan
     * @throws ProjectApplicationService.ProjectApplicationException if project discovery fails
     * @throws IOException                                           if plan creation fails
     */
    public ReconciliationPlan preparePlan(Path controlRoot) throws ProjectApplicationService.ProjectApplicationException, IOException {
        var discovery = discover(controlRoot);
        return planStore.createAndSave(controlRoot, discovery.projectId(), discovery.totalSessionsInspected(), discovery.entries());
    }

    /**
     * Re-evaluates leases and executes only transitions that are currently recovery-eligible. Callers may invoke this
     * from admission and inbox polling: process evidence and the durable participant projection are re-read each time,
     * while completed actions remain idempotent.
     *
     * @param controlRoot project root
     * @return durable execution result when recovery work was found
     * @throws ProjectApplicationService.ProjectApplicationException when project discovery fails
     * @throws IOException                                           when planning or execution fails
     */
    public Optional<ReconciliationExecutionSummary> reconcileEligible(Path controlRoot) throws ProjectApplicationService.ProjectApplicationException, IOException {
        var discovery = discover(controlRoot);
        if (discovery.entries().isEmpty()) {
            return Optional.empty();
        }

        var plan = planStore.createAndSave(controlRoot, discovery.projectId(), discovery.totalSessionsInspected(), discovery.entries());
        return Optional.of(executePlan(controlRoot, plan.planId()));
    }

    /**
     * Executes a prepared reconciliation plan safely.
     *
     * @param controlRoot control project root path
     * @param planId      persisted plan ID
     * @return execution summary
     * @throws ProjectApplicationService.ProjectApplicationException if project discovery fails
     * @throws IOException                                           if execution fails
     */
    @SuppressWarnings("try")
    public ReconciliationExecutionSummary executePlan(Path controlRoot, String planId) throws ProjectApplicationService.ProjectApplicationException, IOException {
        Objects.requireNonNull(controlRoot, "controlRoot");
        Objects.requireNonNull(planId, "planId");
        var root = controlRoot.toAbsolutePath().normalize();
        var location = projectService.locate(root);
        try (var _ = ReconciliationExecutionLock.acquire(root, planId)) {
            var plan = planStore.load(root, planId);
            var executionId = "recexec-" + UUID.randomUUID().toString().replace("-", "");
            var journal = new ReconciliationExecutionJournal(root, executionId);
            var previouslyCompleted = ReconciliationExecutionJournal.loadCompletedActionIds(root, planId);
            var execution = new Execution(location, openStore(location), loadIdentity(location));
            var run = new Run(executionId, planId, journal);
            for (var entry : plan.entries()) {
                var now = System.currentTimeMillis();
                if (previouslyCompleted.contains(entry.actionId())) {
                    run.record(entry, now, Outcome.completed("already_completed", "Action previously completed"));
                    continue;
                }

                run.record(entry, now, execution.apply(entry));
            }

            return new ReconciliationExecutionSummary(planId,
                    executionId,
                    plan.entries().size(),
                    run.completed,
                    run.skippedStale,
                    run.skippedAmbiguous,
                    run.failed,
                    false,
                    0,
                    run.failed > 0 ? "FAILED_REQUIRES_REVIEW" : "SUCCESS",
                    Collections.unmodifiableList(run.records));
        }
    }

    // region Package methods

    /**
     * Reconciles verified dead lanes when a new exact MCP session is admitted.
     *
     * <p>This is deliberately a narrow ingress hook into the existing durable plan lifecycle. It only executes entries
     * already classified as recovery-eligible after process and grace-period evidence; it never releases claims,
     * selects another participant, or bypasses continuation grants. An empty result means there was no executable
     * recovery transition to apply.</p>
     *
     * @param controlRoot control project root path
     * @return the durable execution result when recovery work was found
     * @throws ProjectApplicationService.ProjectApplicationException if project discovery fails
     * @throws IOException                                           if planning or execution fails
     */
    Optional<ReconciliationExecutionSummary> reconcileOnAdmission(Path controlRoot) throws ProjectApplicationService.ProjectApplicationException, IOException {
        return reconcileEligible(controlRoot);
    }

    // region Planning helpers

    /**
     * Reads every participant's state; an unreadable projection reads as none, which plans nothing.
     *
     * @param location project location
     * @return state by participant handle
     */
    private static Map<String, Participant.State> participantStates(ProjectLocation location) {
        try {
            return location.openCoordinationStore().collaborationProjection().participants().stream().collect(Collectors.toMap(Participant::id, Participant::state, (first, ignored) -> first));
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    /**
     * Plans the fence and the evidence hold of one lease's participant, unless it is unknown, terminal or already held.
     *
     * @param entries           plan entries to add to
     * @param lease             recovery candidate
     * @param participantStates state by participant handle
     * @param suspendReason     reason code of the suspension
     * @param suspendSummary    summary of the suspension
     */
    private static void planSuspendAndHold(List<ReconciliationPlanEntry> entries, SessionLeaseRecord lease, Map<String, Participant.State> participantStates, String suspendReason, String suspendSummary) {
        var actionId = "rec-" + lease.connectionInstanceId();
        var participantState = participantStates.get(WorkspaceCollaborationService.participantHandle(lease.sessionId()));
        if (participantState == null || isTerminalParticipantState(participantState) || participantState == Participant.State.RECOVERY_HELD) {
            return;
        }

        if (participantState != Participant.State.SUSPENDED) {
            entries.add(new ReconciliationPlanEntry(ENTRY_SCHEMA_VERSION, actionId, ReconciliationAction.MARK_SESSION_SUSPENDED, lease.sessionId(), true, List.of(suspendReason), suspendSummary));
        }

        entries.add(new ReconciliationPlanEntry(ENTRY_SCHEMA_VERSION,
                actionId + "-recovery",
                ReconciliationAction.HOLD_SUSPENDED_RECOVERY,
                lease.sessionId(),
                true,
                List.of("session_suspended"),
                "Materialize and reserve immutable recovery evidence"));
    }

    /**
     * Tells whether a participant has ended its lane for good.
     *
     * @param state participant state
     * @return whether it is revoked, completed, cancelled or detached
     */
    private static boolean isTerminalParticipantState(Participant.State state) {
        return state == Participant.State.REVOKED || state == Participant.State.COMPLETED || state == Participant.State.CANCELLED || state == Participant.State.DETACHED;
    }

    // region Execution helpers

    /**
     * Opens the coordination store.
     *
     * @param location project location
     * @return the store
     * @throws IOException if it cannot be opened
     */
    private static PredictionEventStore openStore(ProjectLocation location) throws IOException {
        try {
            return location.openCoordinationStore();
        } catch (GeneralSecurityException gse) {
            throw new IOException("Security error initializing event store for reconciliation", gse);
        }
    }

    /**
     * Loads this node's identity, which signs the recovery events.
     *
     * @param location project location
     * @return node identity
     * @throws IOException if it cannot be loaded
     */
    private static NodeIdentity loadIdentity(ProjectLocation location) throws IOException {
        try {
            return location.loadOrCreateIdentity();
        } catch (Exception ex) {
            throw new IOException("Failed to load node identity for reconciliation", ex);
        }
    }

    // region Nested types

    /**
     * What happened to one action, as it is journaled.
     *
     * @param state   journaled state
     * @param reason  reason code
     * @param details explanation
     */
    private record Outcome(String state, String reason, String details) {

        /**
         * Builds a completed action.
         *
         * @param reason  reason code
         * @param details explanation
         * @return the outcome
         */
        static Outcome completed(String reason, String details) {
            return new Outcome(ReconciliationExecutionRecord.COMPLETED, reason, details);
        }
    }

    /**
     * The coordination state one execution applies actions to. The store is reopened after a lifecycle transition, so
     * later actions see its effect.
     */
    private static final class Execution {

        /**
         * Project location.
         */
        private final ProjectLocation location;

        /**
         * Node identity that signs the events.
         */
        private final NodeIdentity identity;

        /**
         * Coordination store, reopened after each lifecycle transition.
         */
        private PredictionEventStore store;

        /**
         * Creates an execution context.
         *
         * @param location project location
         * @param store    coordination store
         * @param identity node identity
         */
        private Execution(ProjectLocation location, PredictionEventStore store, NodeIdentity identity) {
            this.location = location;
            this.store = store;
            this.identity = identity;
        }

        /**
         * Re-verifies and runs one action.
         *
         * @param entry plan entry
         * @return the outcome
         * @throws IOException if the participant's state cannot be read
         */
        private Outcome apply(ReconciliationPlanEntry entry) throws IOException {
            if (!entry.executable()) {
                return new Outcome(ReconciliationExecutionRecord.SKIPPED_AMBIGUOUS, "action_not_executable", "Action not classified as executable");
            }

            var stale = participantCheck(entry);
            if (stale != null) {
                return stale;
            }

            try {
                return run(entry);
            } catch (Exception failure) {
                return new Outcome(ReconciliationExecutionRecord.FAILED_REQUIRES_REVIEW, "reconciliation_failed", "Failure: " + failure.getMessage());
            }
        }

        /**
         * Re-reads the participant of a fence or hold and decides whether the action still applies.
         *
         * @param entry plan entry
         * @return a stale or already-done outcome, or {@code null} when the action should run
         * @throws IOException if the participant's state cannot be read
         */
        private Outcome participantCheck(ReconciliationPlanEntry entry) throws IOException {
            if (entry.action() != ReconciliationAction.MARK_SESSION_SUSPENDED && entry.action() != ReconciliationAction.HOLD_SUSPENDED_RECOVERY) {
                return null;
            }

            var participantState = store.collaborationProjection().participantState(WorkspaceCollaborationService.participantHandle(entry.targetResourceId())).orElse(null);
            if (participantState == null || isTerminalParticipantState(participantState)) {
                return new Outcome(ReconciliationExecutionRecord.SKIPPED_STALE, "participant_terminal_or_missing", "Recovery plan no longer matches the participant lifecycle state");
            }

            if (entry.action() == ReconciliationAction.MARK_SESSION_SUSPENDED && (participantState == Participant.State.SUSPENDED || participantState == Participant.State.RECOVERY_HELD)) {
                return Outcome.completed("already_suspended", "Participant was already fenced by an earlier recovery execution");
            }

            if (entry.action() == ReconciliationAction.HOLD_SUSPENDED_RECOVERY && participantState == Participant.State.RECOVERY_HELD) {
                return Outcome.completed("already_recovery_held", "Recovery snapshot was already held for this participant");
            }

            return null;
        }

        /**
         * Runs one verified action.
         *
         * @param entry plan entry
         * @return the outcome
         * @throws Exception if the action fails
         */
        private Outcome run(ReconciliationPlanEntry entry) throws Exception {
            return switch (entry.action()) {
                case MARK_SESSION_SUSPENDED -> {
                    // Suspension is a lifecycle authority transition, so it goes through the project append lock like
                    // heartbeats and collaboration mutations; a direct append could race a live heartbeat to the same
                    // sequence and leave this journal claiming a suspension the log does not hold
                    new WorkIntentService(store, identity).suspend(WorkspaceCollaborationService.participantHandle(entry.targetResourceId()));
                    store = location.openCoordinationStore();
                    yield Outcome.completed("session_suspended", "Old authority fenced; claims retained");
                }
                case RELEASE_SUSPENDED_OWNERSHIP -> {
                    releaseOwnership(entry.targetResourceId());
                    yield Outcome.completed("ownership_released", "Semantic ownership released");
                }
                case HOLD_SUSPENDED_RECOVERY -> {
                    var snapshot = new RecoverySnapshotService().materialize(location, entry.targetResourceId());
                    new WorkIntentService(store, identity).holdRecovery(WorkspaceCollaborationService.participantHandle(entry.targetResourceId()), snapshot.root().toString() + "#" + snapshot.contentHash());
                    store = location.openCoordinationStore();
                    yield Outcome.completed("recovery_held", "Recovery evidence reserved for authorized continuation");
                }
                case INVALIDATE_SUSPENDED_DEPENDENCIES -> {
                    store.append(UUID.randomUUID(), PredictionEventType.DEPENDENCY_INVALIDATED, identity.nodeId(), ("dependency_invalidated:" + entry.targetResourceId()).getBytes(StandardCharsets.UTF_8), identity);
                    yield Outcome.completed("dependency_invalidated", "Dependencies invalidated");
                }
                case FINALIZE_SUSPENDED_SESSION -> {
                    store.append(UUID.randomUUID(), PredictionEventType.SESSION_FINALIZED, identity.nodeId(), ("session_finalized:" + entry.targetResourceId()).getBytes(StandardCharsets.UTF_8), identity);
                    yield Outcome.completed("session_finalized", "Suspended session finalized");
                }
                case RESUME_VERIFIED_INTEGRATION_ADVANCEMENT, FINALIZE_ALREADY_ADVANCED_INTEGRATION, CLOSE_SUSPENDED_VALIDATION_CONTEXT -> Outcome.completed("action_completed", "Interrupted lifecycle context reconciled");
            };
        }

        /**
         * Releases every ownership claim on a task.
         *
         * @param taskId task identifier
         * @throws Exception if an event cannot be appended
         */
        private void releaseOwnership(String taskId) throws Exception {
            for (var claim : store.coordinationProjection().ownerships().values()) {
                if (taskId.equals(claim.taskId().toString())) {
                    var release = CoordinationCommand.create(UUID.randomUUID(), store.projectId(), claim.taskId(), PredictionEventType.OWNERSHIP_RELEASED, identity.nodeId(), claim.encoded(), identity);
                    store.append(claim.taskId(), PredictionEventType.OWNERSHIP_RELEASED, identity.nodeId(), release.encoded(), identity);
                }
            }
        }
    }

    /**
     * One execution run: its journal, the records it wrote, and its counters.
     */
    private static final class Run {

        /**
         * Execution run identifier.
         */
        private final String executionId;

        /**
         * Plan being executed.
         */
        private final String planId;

        /**
         * The run's journal.
         */
        private final ReconciliationExecutionJournal journal;

        /**
         * Records written, in plan order.
         */
        private final List<ReconciliationExecutionRecord> records = new ArrayList<>();

        /**
         * Actions completed, by this run or an earlier one.
         */
        private int completed;

        /**
         * Actions skipped as stale.
         */
        private int skippedStale;

        /**
         * Actions skipped as ambiguous.
         */
        private int skippedAmbiguous;

        /**
         * Actions that failed.
         */
        private int failed;

        /**
         * Creates a run.
         *
         * @param executionId execution run identifier
         * @param planId      plan identifier
         * @param journal     the run's journal
         */
        private Run(String executionId, String planId, ReconciliationExecutionJournal journal) {
            this.executionId = executionId;
            this.planId = planId;
            this.journal = journal;
        }

        /**
         * Journals an action's outcome and counts it.
         *
         * @param entry   plan entry
         * @param now     time
         * @param outcome outcome
         * @throws IOException if the journal cannot be written
         */
        private void record(ReconciliationPlanEntry entry, long now, Outcome outcome) throws IOException {
            switch (outcome.state()) {
                case ReconciliationExecutionRecord.COMPLETED -> completed++;
                case ReconciliationExecutionRecord.SKIPPED_STALE -> skippedStale++;
                case ReconciliationExecutionRecord.SKIPPED_AMBIGUOUS -> skippedAmbiguous++;
                default -> failed++;
            }

            var record = new ReconciliationExecutionRecord(executionId, planId, entry.actionId(), entry.action(), entry.targetResourceId(), outcome.state(), outcome.reason(), now, outcome.details());
            journal.append(record);
            records.add(record);
        }
    }

    /**
     * Diagnostic discovery inspection summary.
     *
     * @param projectId               project ID
     * @param timestamp               discovery timestamp
     * @param totalSessionsInspected  total inspected session leases
     * @param activeCount             active sessions count
     * @param suspectedStaleCount     suspected stale count
     * @param recoveryEligibleCount   recovery eligible count
     * @param ambiguousCount          ambiguous count
     * @param recoverableIntegrations recoverable interrupted integrations count
     * @param executableActionsCount  executable actions count
     * @param entries                 list of plan entries
     */
    public record ReconciliationDiscoverySummary(String projectId, long timestamp, int totalSessionsInspected, int activeCount, int suspectedStaleCount, int recoveryEligibleCount, int ambiguousCount,
                                                 int recoverableIntegrations, int executableActionsCount, List<ReconciliationPlanEntry> entries) {

        /**
         * Requires a non-null project ID and entries list.
         */
        public ReconciliationDiscoverySummary {
            Objects.requireNonNull(projectId, "projectId");
            Objects.requireNonNull(entries, "entries");
        }
    }

    /**
     * Execution summary output.
     *
     * @param planId                  plan identifier
     * @param executionId             execution run identifier
     * @param actionsRequested        total actions requested
     * @param completedCount          completed actions count
     * @param skippedStaleCount       skipped stale count
     * @param skippedAmbiguousCount   skipped ambiguous count
     * @param failedCount             failed count
     * @param controlCheckoutModified {@code true} if control checkout was modified for verified recovery
     * @param processTerminations     process terminations count (always 0)
     * @param resultStatus            overall status code
     * @param records                 list of execution records
     */
    public record ReconciliationExecutionSummary(String planId, String executionId, int actionsRequested, int completedCount, int skippedStaleCount, int skippedAmbiguousCount, int failedCount,
                                                 boolean controlCheckoutModified, int processTerminations, String resultStatus, List<ReconciliationExecutionRecord> records) {

        /**
         * Requires non-null plan ID, execution ID, result status, and records.
         */
        public ReconciliationExecutionSummary {
            Objects.requireNonNull(planId, "planId");
            Objects.requireNonNull(executionId, "executionId");
            Objects.requireNonNull(resultStatus, "resultStatus");
            Objects.requireNonNull(records, "records");
        }
    }
}
