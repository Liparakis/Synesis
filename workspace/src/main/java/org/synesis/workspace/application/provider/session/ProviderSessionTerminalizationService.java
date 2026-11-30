package org.synesis.workspace.application.provider.session;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.synesis.coordination.domain.capability.CapabilityRequestRecord;
import org.synesis.coordination.domain.collaboration.CoordinationRequest;
import org.synesis.coordination.domain.collaboration.LaneGrant;
import org.synesis.coordination.domain.collaboration.Participant;
import org.synesis.coordination.domain.collaboration.ProviderSessionTerminalPayload;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.domain.identity.ProviderSessionId;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.domain.task.TaskCompletionState;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.coordination.persistence.ProjectAppendLock;

import org.synesis.link.identity.NodeIdentity;

import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.lifecycle.AdministrativeStateLocator;
import org.synesis.workspace.lifecycle.command.PhysicalWorktreeIdentity;
import org.synesis.workspace.lifecycle.command.ProjectCommandStore;
import org.synesis.workspace.lifecycle.lease.SessionLeaseService;

/**
 * Commits an exact provider-session terminal fence after a fail-closed proof.
 *
 * <p>Terminalization is stronger than lane completion: it requires the exact
 * provider session to have no remaining mutable, resumable, review, grant, or command authority.
 * The event-log fence is authoritative; binding and lease markers are denormalized state that must
 * never reopen that session.</p>
 */
public final class ProviderSessionTerminalizationService {

    // region Constants

    /**
     * The longest terminal reason a seal records.
     */
    private static final int MAX_REASON_LENGTH = 256;

    /**
     * The reason recorded when the caller gives none.
     */
    private static final String DEFAULT_REASON = "explicit_terminal";

    // endregion

    // region Fields

    /**
     * Resolves and updates the exact durable provider binding.
     */
    private final ProviderSessionBindingService bindingService;

    /**
     * Maintains the process/liveness view associated with the binding.
     */
    private final SessionLeaseService leaseService;

    // endregion

    // region Constructors

    /**
     * Creates a terminalization service with default lifecycle stores.
     */
    public ProviderSessionTerminalizationService() {
        this(new ProviderSessionBindingService(), new SessionLeaseService());
    }

    /**
     * Creates a terminalization service with explicit lifecycle collaborators.
     *
     * @param bindingService provider binding service
     * @param leaseService   session lease service
     */
    public ProviderSessionTerminalizationService(ProviderSessionBindingService bindingService, SessionLeaseService leaseService) {
        this.bindingService = Objects.requireNonNull(bindingService, "bindingService");
        this.leaseService = Objects.requireNonNull(leaseService, "leaseService");
    }

    // endregion

    // region Public methods

    /**
     * Returns whether the event log contains a terminal fence for one session.
     *
     * @param location  initialized project location
     * @param sessionId exact provider session identity
     * @return true when fenced
     * @throws Exception when the event log is unreadable
     */
    public static boolean isSessionTerminal(ProjectLocation location, String sessionId) throws Exception {
        Objects.requireNonNull(location, "location");
        Objects.requireNonNull(sessionId, "sessionId");
        var events = location.coordinationDirectory().resolve("events");
        if (!Files.isDirectory(events)) {
            return false;
        }

        var store = new PredictionEventStore(events.getParent(), location.projectId());
        return store.collaborationProjection().isSessionTerminal(sessionId);
    }

    /**
     * Returns what one exact session still holds open: the same blockers that stop its terminal seal.
     * A completed session holding none of them leaves nothing that a fresh session started on its
     * connection could strand (ADR-0099, amendment, decision 4).
     *
     * @param location initialized project
     * @param binding  exact binding of the session
     * @return blocker codes in report order; empty when the session holds nothing open
     * @throws IOException              when the coordination log cannot be read
     * @throws GeneralSecurityException when the coordination log cannot be authenticated
     */
    public static Set<String> openAuthority(ProjectLocation location, ProviderSessionBindingService.Binding binding) throws IOException, GeneralSecurityException {
        return terminalBlockers(location.openCoordinationStore(), binding, WorkspaceCollaborationService.participantHandle(binding.sessionId()));
    }

    /**
     * Returns whether one participant still holds a coordination request that is pending or a review
     * grant it has not finished: the request and grant checks behind {@link #openAuthority}'s
     * {@code PENDING_DEPENDENCY} and {@code PENDING_REVIEW}, read from a log already open. A run
     * controller keeps such a session rather than end it, because a closed session is never reopened
     * and only this one may use the answer or the grant (ADR-0099, 2026-10-18 fix 10).
     *
     * @param store       current project projection
     * @param participant exact participant handle of the session
     * @return {@code true} while it holds such a request or grant
     */
    public static boolean holdsRequestOrGrant(PredictionEventStore store, String participant) {
        var intentIds = store.collaborationProjection().activeIntents().stream().filter(intent -> intent.participant().equals(participant)).map(WorkIntent::intentId)
                .collect(Collectors.toSet());
        return hasPendingRequest(store, participant, intentIds) || hasOpenGrant(store, participant, intentIds);
    }

    /**
     * Returns whether one participant holds a review grant it has not finished for a snapshot that another computer's
     * agent published: the review that only that computer's code can complete, and the one a reader of the snapshot is
     * refused with {@code CODE_REMOTE_UNAVAILABLE} while the Link is down. The grant is judged by the projection's one
     * rule for what a grant still obliges ({@code grantUnresolved}), as {@link #holdsRequestOrGrant} judges it.
     *
     * @param store       current project projection
     * @param participant exact participant handle of the session
     * @param thisNode    this computer's node ID
     * @return {@code true} while it holds such a grant
     */
    public static boolean holdsReviewOfAnotherComputer(PredictionEventStore store, String participant, String thisNode) {
        for (var grant : store.workGroupProjection().grants()) {
            if (grant.targetParticipant().equals(participant) && store.workGroupProjection().grantUnresolved(grant.identity())
                    && grant.snapshot().flatMap(store.taskCompletionProjection()::findSnapshotById).map(snapshot -> !snapshot.nodeId().equals(thisNode)).orElse(false)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Attempts to terminalize one exact provider session under the project append lock.
     *
     * @param location             initialized project location
     * @param binding              exact durable binding selected by the caller
     * @param connectionInstanceId exact provider connection identity
     * @param signer               authenticated event signer
     * @param reason               bounded terminal request reason
     * @return durable success or bounded refusal
     * @throws Exception when durable state cannot be read or appended
     */
    public SealResult seal(ProjectLocation location, ProviderSessionBindingService.Binding binding, String connectionInstanceId, NodeIdentity signer, String reason) throws Exception {
        Objects.requireNonNull(location, "location");
        Objects.requireNonNull(binding, "binding");
        Objects.requireNonNull(connectionInstanceId, "connectionInstanceId");
        Objects.requireNonNull(signer, "signer");
        var terminalReason = reason == null || reason.isBlank() ? DEFAULT_REASON : reason.trim();
        if (terminalReason.length() > MAX_REASON_LENGTH) {
            throw new IllegalArgumentException("terminal reason exceeds " + MAX_REASON_LENGTH + " characters");
        }

        var coordinationRoot = location.coordinationDirectory();
        try (var lock = ProjectAppendLock.acquire(coordinationRoot)) {
            if (!lock.isHeld()) {
                throw new IOException("event append lock unavailable");
            }

            var store = location.openCoordinationStore();
            var requestedSessionId = binding.sessionId();
            var durableBinding = bindingService.list(location, binding.provider()).stream().filter(candidate -> candidate.sessionId().equals(requestedSessionId)).findFirst()
                    .orElseThrow(() -> new IOException("SESSION_BINDING_NOT_FOUND"));
            if (!location.projectId().toString().equals(durableBinding.projectId()) || !binding.provider().equals(durableBinding.provider()) || !binding.providerInstanceFingerprint()
                    .equals(durableBinding.providerInstanceFingerprint()) || !durableBinding.state().acceptsTerminalSeal()) {
                throw new IOException("SESSION_BINDING_IDENTITY_MISMATCH");
            }
            binding = durableBinding;
            var participant = WorkspaceCollaborationService.participantHandle(binding.sessionId());
            var existing = terminalEvent(store, binding.sessionId(), binding.provider(), participant);
            if (existing != null) {
                synchronizeTerminalMarkers(location, binding, connectionInstanceId);
                return new SealResult(Outcome.SESSION_TERMINATED, List.of(), existing.sequence());
            }

            var blockers = terminalBlockers(store, binding, participant);
            if (!blockers.isEmpty()) {
                return new SealResult(Outcome.SESSION_TERMINATION_BLOCKED, new ArrayList<>(blockers), -1L);
            }

            var payload = new ProviderSessionTerminalPayload(binding.sessionId(), binding.provider(), participant, terminalReason, store.headSequence());
            var terminal = store.append(UUID.randomUUID(), PredictionEventType.PROVIDER_SESSION_TERMINALIZED, signer.nodeId(), payload.encode(), signer);
            synchronizeTerminalMarkers(location, binding, connectionInstanceId);
            return new SealResult(Outcome.SESSION_TERMINATED, List.of(), terminal.sequence());
        }
    }

    // endregion

    // region Helpers

    /**
     * Finds the terminal fence already recorded for one exact session, provider and participant.
     *
     * @param store       the log
     * @param sessionId   the session
     * @param provider    the provider
     * @param participant the participant handle
     * @return the fence, or {@code null} when none is recorded
     */
    private static PredictionEvent terminalEvent(PredictionEventStore store, String sessionId, String provider, String participant) {
        return store.events().stream().filter(event -> event.type() == PredictionEventType.PROVIDER_SESSION_TERMINALIZED).filter(event -> {
            try {
                var payload = ProviderSessionTerminalPayload.decode(event.payload());
                return payload.sessionId().equals(sessionId) && payload.provider().equals(provider) && payload.participant().equals(participant);
            } catch (IOException malformed) {
                return false;
            }
        }).findFirst().orElse(null);
    }

    /**
     * Collects every authority the session still holds, in report order.
     *
     * @param store       the log
     * @param binding     the session's binding
     * @param participant its participant handle
     * @return the blocker codes, empty when the session can be sealed
     */
    private static Set<String> terminalBlockers(PredictionEventStore store, ProviderSessionBindingService.Binding binding, String participant) {
        var blockers = new LinkedHashSet<String>();
        var intents = store.collaborationProjection().activeIntents().stream().filter(intent -> intent.participant().equals(participant)).toList();
        var intentIds = intents.stream().map(WorkIntent::intentId).collect(Collectors.toSet());
        if (!intents.isEmpty()) {
            blockers.add("ACTIVE_INTENT");
            if (hasClaim(intents)) {
                blockers.add("ACTIVE_CLAIM");
            }
        }
        if (hasPendingRequest(store, participant, intentIds)) {
            blockers.add("PENDING_DEPENDENCY");
        }
        if (hasOpenGrant(store, participant, intentIds)) {
            blockers.add("PENDING_REVIEW");
        }
        addSnapshotBlockers(blockers, store, binding, participant);
        if (hasPreparedMutation(store, intentIds)) {
            blockers.add("ACTIVE_MUTATION_AUTHORITY");
        }
        if (hasPendingCapabilityRequest(store, binding)) {
            blockers.add("PENDING_DEPENDENCY");
        }
        if (hasBlockingCommand(binding)) {
            blockers.add("PENDING_COMMAND");
        }
        if (hasRecoverableParticipantAuthority(store, participant)) {
            blockers.add("RECOVERABLE_PARTICIPANT_AUTHORITY");
        }
        return blockers;
    }

    /**
     * Whether any of the intents claims a path.
     *
     * @param intents the session's active intents
     * @return whether a claim is held
     */
    private static boolean hasClaim(List<WorkIntent> intents) {
        return intents.stream().anyMatch(intent -> !intent.selectors().isEmpty());
    }

    /**
     * Whether a pending coordination request involves the participant or one of its intents.
     *
     * @param store       the log
     * @param participant the participant handle
     * @param intentIds   its active intents
     * @return whether such a request is pending
     */
    private static boolean hasPendingRequest(PredictionEventStore store, String participant, Set<UUID> intentIds) {
        return store.collaborationProjection().requests().stream()
                .anyMatch(request -> request.status() == CoordinationRequest.Status.PENDING && (request.requester().equals(participant) || request.target().equals(participant) || intentIds.contains(request.conflictingIntentId())));
    }

    /**
     * Whether a lane grant to the participant or one of its intents still obliges it.
     *
     * @param store       the log
     * @param participant the participant handle
     * @param intentIds   its active intents
     * @return whether such a grant is unresolved
     */
    private static boolean hasOpenGrant(PredictionEventStore store, String participant, Set<UUID> intentIds) {
        for (var grant : store.workGroupProjection().grants()) {
            var exact = grant.targetParticipant().equals(participant) || intentIds.contains(grant.targetIntentId());
            // The projection's one rule for what a grant still obliges. A revoked grant is finished (its review was
            // released to another reviewer), and a continuation grant is no review at all: it restores a lane, takes
            // no verdict, and counted here it held a successor's session open for ever.
            if (exact && store.workGroupProjection().grantUnresolved(grant.identity())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Adds one code per unresolved snapshot of this session in snapshot order. It adds rather than
     * answers because the set's insertion order is the order blockers are reported in.
     *
     * @param blockers    the blockers so far
     * @param store       the log
     * @param binding     the session's binding
     * @param participant its participant handle
     */
    private static void addSnapshotBlockers(Set<String> blockers, PredictionEventStore store, ProviderSessionBindingService.Binding binding, String participant) {
        for (var snapshot : store.taskCompletionProjection().allSnapshots()) {
            var exact =
                    snapshot.providerSessionId().equals(binding.sessionId()) || snapshot.provenance().bindingSessionIdentity().equals(new ProviderSessionId(binding.sessionId())) || snapshot.provenance().participant()
                            .equals(participant);
            if (!exact) {
                continue;
            }

            var state = store.taskCompletionProjection().snapshotState(snapshot.snapshotId()).orElse(TaskCompletionState.ACTIVE);
            if (state == TaskCompletionState.REVIEW_PENDING) {
                blockers.add("PENDING_REVIEW");
            } else if (state.refused()) {
                blockers.add("REJECTED_SNAPSHOT_CONTINUATION");
            } else if (state != TaskCompletionState.INTEGRATED) {
                blockers.add("UNRESOLVED_SNAPSHOT");
            }
        }
    }

    /**
     * Whether a prepared mutation of one of the intents is still open.
     *
     * @param store     the log
     * @param intentIds the session's active intents
     * @return whether one is open
     */
    private static boolean hasPreparedMutation(PredictionEventStore store, Set<UUID> intentIds) {
        return store.taskCompletionProjection().allPrepared().stream().anyMatch(prepared -> intentIds.contains(prepared.laneId()));
    }

    /**
     * Whether the session is requester or owner of a capability request that still has an obligation.
     *
     * @param store   the log
     * @param binding the session's binding
     * @return whether one is open
     */
    private static boolean hasPendingCapabilityRequest(PredictionEventStore store, ProviderSessionBindingService.Binding binding) {
        return store.capabilityRequestProjection().records().values().stream()
                .anyMatch(request -> (request.matchesRequester(binding.nodeId(), binding.supervisorId(), binding.workerId()) || request.matchesOwner(binding.nodeId(), binding.supervisorId(), binding.workerId()))
                        && request.state().hasOpenObligation());
    }

    /**
     * Whether a command still runs, or may still run, in the session's worktree. Unreadable command state counts as one.
     *
     * @param binding the session's binding
     * @return whether a command blocks the seal
     */
    private static boolean hasBlockingCommand(ProviderSessionBindingService.Binding binding) {
        var assignedWorktree = binding.worktreePath() == null ? null : Path.of(binding.worktreePath());
        if (assignedWorktree == null || !Files.isDirectory(assignedWorktree)) {
            return false;
        }

        try {
            var worktree = PhysicalWorktreeIdentity.capture(assignedWorktree);
            var commands = new ProjectCommandStore(AdministrativeStateLocator.applicationStateRoot().resolve("commands"));
            return commands.hasBlockingRecords(worktree);
        } catch (IOException commandStateUnavailable) {
            return true;
        }
    }

    /**
     * Whether the participant is in a state a recovery could resume.
     *
     * @param store       the log
     * @param participant the participant handle
     * @return whether it is not completed, cancelled, revoked or detached
     */
    private static boolean hasRecoverableParticipantAuthority(PredictionEventStore store, String participant) {
        var participantState = store.collaborationProjection().participantState(participant).orElse(null);
        return participantState != null && participantState != Participant.State.COMPLETED && participantState != Participant.State.CANCELLED && participantState != Participant.State.REVOKED
                && participantState != Participant.State.DETACHED;
    }

    /**
     * Brings the binding and lease markers in line with the recorded fence. The event is the authoritative fence; these
     * local markers are denormalized accelerators and may be repaired by an idempotent retry after a partial write.
     *
     * @param location             the project
     * @param binding              the sealed binding
     * @param connectionInstanceId the connection whose lease is marked
     */
    private void synchronizeTerminalMarkers(ProjectLocation location, ProviderSessionBindingService.Binding binding, String connectionInstanceId) {
        try {
            bindingService.terminalizeBySessionId(location, binding.provider(), binding.sessionId());
        } catch (Exception ignored) {
            // Resolver and ensure_session still consult the event fence
        }
        leaseService.markTerminalAuthorityConfirmed(location.root(), connectionInstanceId);
    }

    // endregion

    // region Types

    /**
     * Public result states returned to the provider-facing completion flow.
     */
    public enum Outcome {
        /**
         * The exact session fence is durable and irreversible.
         */
        SESSION_TERMINATED,
        /**
         * At least one exact-session authority obligation remains.
         */
        SESSION_TERMINATION_BLOCKED
    }

    /**
     * Bounded result of a terminal-session request.
     *
     * @param outcome       terminal request outcome
     * @param blockers      stable blocker categories, empty on success
     * @param eventSequence terminal event sequence, or {@code -1} when blocked
     */
    public record SealResult(Outcome outcome, List<String> blockers, long eventSequence) {

        /**
         * Validates and freezes the result payload.
         */
        public SealResult {
            Objects.requireNonNull(outcome, "outcome");
            blockers = List.copyOf(Objects.requireNonNull(blockers, "blockers"));
        }
    }

    // endregion
}
