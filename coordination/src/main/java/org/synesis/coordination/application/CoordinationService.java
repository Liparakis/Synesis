package org.synesis.coordination.application;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import org.synesis.coordination.domain.capability.CapabilityRequestHandle;
import org.synesis.coordination.domain.capability.CapabilityRequestProjection;
import org.synesis.coordination.domain.collaboration.CollaborationProjection;
import org.synesis.coordination.domain.collaboration.WorkGroupProjection;
import org.synesis.coordination.domain.command.CoordinationCommand;
import org.synesis.coordination.domain.conversation.ConversationProjection;
import org.synesis.coordination.domain.identity.CommandId;
import org.synesis.coordination.domain.identity.EventSequence;
import org.synesis.coordination.domain.identity.NodeId;
import org.synesis.coordination.domain.identity.SupervisorId;
import org.synesis.coordination.domain.identity.WorkerId;
import org.synesis.coordination.domain.integration.ValidationContextRecord;
import org.synesis.coordination.domain.membership.MembershipProjection;
import org.synesis.coordination.domain.operator.OperatorRequestProjection;
import org.synesis.coordination.domain.ownership.OwnershipClaim;
import org.synesis.coordination.domain.prediction.PredictionContract;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.domain.prediction.PredictionProjection;
import org.synesis.coordination.domain.task.CoordinationProjection;
import org.synesis.coordination.domain.task.CoordinationTask;
import org.synesis.coordination.domain.task.CoordinationTaskView;
import org.synesis.coordination.domain.task.TaskClaim;
import org.synesis.coordination.domain.task.TaskCompletionProjection;
import org.synesis.coordination.domain.trash.TrashProjection;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.exception.CoordinationMissingElementException;
import org.synesis.coordination.exception.CoordinationNullException;
import org.synesis.coordination.exception.CoordinationSecurityException;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.link.identity.NodeIdentity;

/**
 * Coordinates signed commands, durable events, replay, and live subscribers.
 *
 * <p>A command is applied at most once, by its identity, and only after the authority its event type names has
 * approved its actor. Every decision and every read is made on the log as it is on disk, not on the store this
 * service was built with, because other writers append to the same log.</p>
 */
public final class CoordinationService {

    // region Constants

    /**
     * Most events a subscription holds before it is marked overflowed.
     */
    private static final int SUBSCRIBER_CAPACITY = 1024;

    // region Fields

    /**
     * The store that names the project log.
     */
    private final PredictionEventStore store;

    /**
     * Appends under the project append lock, and replays the log for reads.
     */
    private final ProjectAppends appends;

    /**
     * The identity that signs the events this service appends; null for a read-only service.
     */
    private final NodeIdentity coordinatorIdentity;

    /**
     * The live subscriptions each appended event is offered to.
     */
    private final CopyOnWriteArrayList<Subscription> subscribers = new CopyOnWriteArrayList<>();

    // region Constructors

    /**
     * Creates a service over an opened event store.
     *
     * <p>The store names the project log. Other writers append to that log through their own stores, so the service
     * decides and reads on a store replayed from disk for each call and never on the one it was built with.</p>
     *
     * @param store               event store
     * @param coordinatorIdentity identity used to sign durable coordinator events
     */
    public CoordinationService(PredictionEventStore store, NodeIdentity coordinatorIdentity) {
        this.store = CoordinationNullException.requireNonNull(store, "store");
        this.coordinatorIdentity = CoordinationNullException.requireNonNull(coordinatorIdentity,
                "coordinator identity");
        this.appends = new ProjectAppends(store);
    }

    /**
     * Creates a read-only service; see {@link #readOnly}.
     *
     * @param store event store naming the project root and project identity
     */
    private CoordinationService(PredictionEventStore store) {
        this.store = CoordinationNullException.requireNonNull(store, "store");
        this.coordinatorIdentity = null;
        this.appends = new ProjectAppends(store, true);
    }

    // region Factories

    /**
     * A service that only reads: every view is replayed from the files as they are, without creating, moving or
     * removing anything, so it may look at a project whose runtime is stopped. It has no identity and
     * {@link #submit} refuses.
     *
     * @param store event store naming the project root and project identity
     * @return the read-only service
     */
    public static CoordinationService readOnly(PredictionEventStore store) {
        return new CoordinationService(store);
    }

    // region Public methods

    /**
     * Authenticates and applies a command exactly once.
     *
     * <p>Duplicate detection, authorization, and the append all run on a store replayed under the project append lock,
     * so a command another writer already applied is recognized and authority is judged on the current log. The
     * service monitor stays so that live fan-out cannot interleave with a subscription's replay and registration.</p>
     *
     * @param command signed command
     * @return resulting event, including the prior result for a duplicate command
     * @throws IOException              when persistence fails
     * @throws GeneralSecurityException when authentication fails
     */
    public synchronized PredictionEvent submit(CoordinationCommand command)
            throws IOException, GeneralSecurityException {
        if (!command.verify() || !command.projectIdentity().equals(store.projectIdentity())) {
            throw new CoordinationSecurityException("invalid coordination command");
        }

        return appends.call(current -> {
            var prior = appliedEvent(current, command.identity());
            if (prior.isPresent()) {
                requireSameCommand(prior.get(), command);
                return prior.get();
            }

            authorize(current, command);
            var event = current.append(command.predictionId(),
                    command.type(),
                    coordinatorIdentity.nodeId(),
                    command.encoded(),
                    coordinatorIdentity);
            subscribers.forEach(subscription -> subscription.offer(event));
            return event;
        });
    }

    /**
     * Returns all events after an exclusive sequence cursor.
     *
     * @param sequence cursor
     * @return replay events
     */
    public synchronized List<PredictionEvent> replayAfter(long sequence) {
        return replayAfter(new EventSequence(sequence));
    }

    /**
     * Returns events after the supplied typed exclusive log cursor.
     *
     * @param sequence exclusive event cursor
     * @return replay events after the cursor
     */
    public synchronized List<PredictionEvent> replayAfter(EventSequence sequence) {
        var cursor = CoordinationNullException.requireNonNull(sequence, "event sequence").value();
        // A cursor is a local revision: a position in this computer's applied order (ADR-0098 step 4)
        return fresh().eventsAfter(cursor);
    }

    /**
     * Opens a live subscription preloaded with durable replay after a cursor.
     *
     * @param sequence exclusive cursor
     * @return subscription
     */
    public synchronized Subscription subscribe(long sequence) {
        return subscribe(new EventSequence(sequence));
    }

    /**
     * Opens a bounded live subscription from a typed exclusive log cursor.
     *
     * @param sequence exclusive event cursor
     * @return bounded live subscription with durable replay preloaded
     */
    public synchronized Subscription subscribe(EventSequence sequence) {
        var replay = replayAfter(sequence);
        var queue = new LinkedBlockingQueue<PredictionEvent>(SUBSCRIBER_CAPACITY);
        var subscription = new Subscription(queue, subscribers);
        replay.stream().limit(SUBSCRIBER_CAPACITY).forEach(queue::offer);
        if (replay.size() > SUBSCRIBER_CAPACITY) {
            subscription.markOverflowed();
        }

        subscribers.add(subscription);
        return subscription;
    }

    /**
     * Opens a live-only bounded subscription without durable replay.
     *
     * @return live subscription
     */
    public synchronized Subscription subscribeLive() {
        var subscription = new Subscription(new LinkedBlockingQueue<>(SUBSCRIBER_CAPACITY), subscribers);
        subscribers.add(subscription);
        return subscription;
    }

    /**
     * Returns the current durable sequence.
     *
     * @return sequence
     */
    public long headSequence() {
        return fresh().headSequence();
    }

    /**
     * Returns the current deterministic prediction projection.
     *
     * @return projection
     */
    public PredictionProjection projection() {
        return fresh().projection();
    }

    /**
     * Returns the durable task and ownership projection.
     *
     * @return coordination projection
     */
    public CoordinationProjection coordinationProjection() {
        return fresh().coordinationProjection();
    }

    /**
     * Returns the durable collaboration projection.
     *
     * @return collaboration projection
     */
    public CollaborationProjection collaborationProjection() {
        return fresh().collaborationProjection();
    }

    /**
     * Returns the durable work-group projection.
     *
     * @return work-group projection
     */
    public WorkGroupProjection workGroupProjection() {
        return fresh().workGroupProjection();
    }

    /**
     * Returns the current durable operator request projection.
     *
     * @return operator request projection
     */
    public OperatorRequestProjection operatorRequestProjection() {
        return fresh().operatorRequestProjection();
    }

    /**
     * Returns the current durable projection of what lanes said to each other.
     *
     * @return conversation projection
     */
    public ConversationProjection conversationProjection() {
        return fresh().conversationProjection();
    }

    /**
     * Returns the trash as the log says (ADR-0098 step 7).
     *
     * @return trash projection
     */
    public TrashProjection trashProjection() {
        return fresh().trashProjection();
    }

    /**
     * Returns who belongs to the project, as the membership entries say (ADR-0098 step 6).
     *
     * @return membership projection
     */
    public MembershipProjection membershipProjection() {
        return fresh().membershipProjection();
    }

    /**
     * Returns the current durable projection of task snapshots and their reviews.
     *
     * @return task completion projection
     */
    public TaskCompletionProjection taskCompletionProjection() {
        return fresh().taskCompletionProjection();
    }

    /**
     * Returns the current durable capability request projection.
     *
     * @return capability request projection
     */
    public CapabilityRequestProjection capabilityRequestProjection() {
        return fresh().capabilityRequestProjection();
    }

    // region Package methods

    /**
     * Returns the active validation context for a request handle, if one is open.
     *
     * @param handleValue public request handle string
     * @return active validation context when found
     */
    Optional<ValidationContextRecord> validationContext(String handleValue) {
        if (handleValue == null || handleValue.isBlank()) {
            return Optional.empty();
        }

        try {
            return validationContext(CapabilityRequestHandle.parse(handleValue));
        } catch (IllegalArgumentException invalidHandle) {
            return Optional.empty();
        }
    }

    /**
     * Returns the active validation context for a typed capability-request handle, if one is open.
     *
     * @param handle validated capability-request identity
     * @return active validation context when found
     */
    Optional<ValidationContextRecord> validationContext(CapabilityRequestHandle handle) {
        return fresh().capabilityRequestProjection()
                .findValidationContext(CoordinationNullException.requireNonNull(handle, "handle"));
    }

    // region Private helpers

    /**
     * Finds the event a command already produced; older or non-command events are replayable but not idempotency keys.
     *
     * @param current  the log as it is now
     * @param identity the command's identity
     * @return the event it produced, or empty when it has not been applied
     */
    private static Optional<PredictionEvent> appliedEvent(PredictionEventStore current, CommandId identity) {
        for (var event : current.events()) {
            try {
                if (CoordinationCommand.decode(event.payload()).identity().equals(identity)) {
                    return Optional.of(event);
                }
            } catch (IOException notACommand) {
                // An event written by the store itself carries no command, so it names no command identity
            }
        }
        return Optional.empty();
    }

    /**
     * Refuses a command that reuses the identity of an applied command for something else. The identity is chosen by
     * the sender, so it only says a retry is the same command when the actor, type, aggregate and payload agree;
     * otherwise a second sender would be told that another actor's event was its own result.
     *
     * @param prior   the event the identity already produced
     * @param command the command being submitted
     * @throws IOException                   when the prior event is not a command event
     * @throws CoordinationSecurityException {@code COMMAND_ID_REUSED} when the two commands differ
     */
    private static void requireSameCommand(PredictionEvent prior, CoordinationCommand command) throws IOException, CoordinationSecurityException {
        var applied = CoordinationCommand.decode(prior.payload());
        var same = applied.actorNode().equals(command.actorNode())
                && applied.type() == command.type()
                && applied.predictionIdentity().equals(command.predictionIdentity())
                && Arrays.equals(applied.payload(), command.payload());
        if (!same) {
            throw new CoordinationSecurityException("COMMAND_ID_REUSED");
        }
    }

    /**
     * Checks the command's optional supervisor and worker identity binding.
     *
     * @param command    authenticated command to evaluate
     * @param supervisor the supervisor the payload binds
     * @param worker     the worker the payload binds, or null when it binds none
     * @return true when the command names no supervisor, or names the bound supervisor and worker
     */
    private static boolean logicalMatches(CoordinationCommand command, SupervisorId supervisor, WorkerId worker) {
        var actorSupervisor = command.actorSupervisor();
        if (actorSupervisor.isEmpty()) {
            return true;
        }

        if (!actorSupervisor.get().equals(supervisor)) {
            return false;
        }

        return worker == null || command.actorWorker().filter(worker::equals).isPresent();
    }

    /**
     * Validates the creator identity before accepting a task declaration.
     *
     * @param command the {@code TASK_CREATED} command
     * @throws IOException              when the payload is malformed
     * @throws GeneralSecurityException {@code ACTOR_NOT_AUTHORIZED} when the actor is not the task's creator
     */
    private static void authorizeTaskCreation(CoordinationCommand command)
            throws IOException, GeneralSecurityException {
        var task = CoordinationTask.decode(command.payload());
        if (!task.taskIdentity().equals(command.taskIdentity()) || !task.projectIdentity()
                .equals(command.projectIdentity()) || !task.creatorNode().equals(command.actorNode())
                || !logicalMatches(command, task.creatorSupervisor(), task.creatorWorker())) {
            throw new CoordinationSecurityException("ACTOR_NOT_AUTHORIZED");
        }
    }

    /**
     * Validates the owner identity bound to a task claim.
     *
     * @param command the {@code TASK_CLAIMED} command
     * @throws IOException              when the payload is malformed
     * @throws GeneralSecurityException {@code ACTOR_NOT_AUTHORIZED} when the actor is not the claim's owner
     */
    private static void authorizeTaskClaim(CoordinationCommand command) throws IOException, GeneralSecurityException {
        var claim = TaskClaim.decode(command.payload());
        if (!claim.taskIdentity().equals(command.taskIdentity()) || !claim.ownerNode().equals(command.actorNode())
                || !logicalMatches(command, claim.ownerSupervisor(), claim.ownerWorker())) {
            throw new CoordinationSecurityException("ACTOR_NOT_AUTHORIZED");
        }
    }

    /**
     * Validates the owner identity bound to an ownership claim.
     *
     * @param command the {@code OWNERSHIP_CLAIMED} command
     * @throws IOException              when the payload is malformed
     * @throws GeneralSecurityException {@code ACTOR_NOT_AUTHORIZED} when the actor is not the claim's owner
     */
    private static void authorizeOwnershipClaim(CoordinationCommand command)
            throws IOException, GeneralSecurityException {
        var claim = OwnershipClaim.decode(command.payload());
        if (!claim.taskIdentity().equals(command.taskIdentity()) || !claim.ownerNode().equals(command.actorNode())
                || !logicalMatches(command, claim.ownerSupervisor(), null)) {
            throw new CoordinationSecurityException("ACTOR_NOT_AUTHORIZED");
        }
    }

    /**
     * Lists events whose application service already checked payload-level authority.
     *
     * @param type the event type
     * @return true when the coordinator only appends it
     */
    private static boolean isCoordinatorManagedEvent(PredictionEventType type) {
        return switch (type) {
            case CAPABILITY_REQUEST_CREATED, CAPABILITY_REQUEST_CONTRACT_REVISED, CAPABILITY_REQUEST_ACCEPTED,
                 CAPABILITY_REQUEST_REJECTED, CAPABILITY_REQUEST_CANCELLED, CAPABILITY_REQUEST_SUPERSEDED,
                 CAPABILITY_IMPLEMENTATION_PUBLISHED, CAPABILITY_VALIDATION_STARTED,
                 CAPABILITY_IMPLEMENTATION_VALIDATED, CAPABILITY_IMPLEMENTATION_REVISION_REQUIRED,
                 TASK_COMPLETION_REQUESTED, TASK_SNAPSHOT_CREATED, TASK_WAITING_FOR_DEPENDENCIES,
                 INTEGRATION_ATTEMPT_STARTED, INTEGRATION_ATTEMPT_FAILED, INTEGRATION_CONFLICTED,
                 INTEGRATION_COMMIT_CREATED, CONTROL_BRANCH_ADVANCED, TASK_INTEGRATED, SESSION_FINALIZED,
                 SESSION_ABANDONED, TASK_CANCELLATION_REQUESTED, TASK_CANCELLED, WORK_INTENT_ANNOUNCED,
                 WORK_INTENT_RELEASED, COORDINATION_REQUESTED, COORDINATION_RESPONDED, PARTICIPANT_HEARTBEAT,
                 CLAIM_HANDOFF_ACCEPTED, PARTICIPANT_ABANDONED, CONTRACT_PUBLISHED, CONTRACT_DEPENDENCY_BOUND,
                 CONTRACT_SUPERSEDED, DEPENDENCY_INVALIDATED, WORK_GROUP_CREATED, LANE_GRANT_ISSUED,
                 LANE_GRANT_CONSUMED, LANE_REVOKED, PARTICIPANT_SUSPENDED, RECOVERY_SNAPSHOT_HELD, PARTICIPANT_REVOKED,
                 INBOX_ITEM_ACKNOWLEDGED, PARTICIPANT_CANCELLED, LANE_CONTINUATION_ACCEPTED, PARTICIPANT_DETACHED,
                 COMPLETION_PREPARED, INTEGRATION_BLOCKED, REPAIR_REQUIRED, REPAIR_LANE_CREATED, COMPLETION_UNWOUND,
                 REVIEW_VALIDATION_RECORDED, PROVIDER_SESSION_TERMINALIZED, WORK_GROUP_STATUS_CHANGED,
                 OPERATOR_REQUEST_RAISED, OPERATOR_REQUEST_CLOSED, CONTRACT_CHANGE_REQUESTED, CONTRACT_CHANGE_ANSWERED,
                 CONTRACT_LANE_ENDED, CONVERSATION_MESSAGE_SENT, CONVERSATION_MESSAGES_DELIVERED,
                 INTEGRATION_VALIDATION_REFUSED, REMERGE_SNAPSHOT_CREATED, COMBINE_REQUIRED -> true;
            default -> false;
        };
    }

    /**
     * Replays the durable log for a read; the lock is not needed because events become visible by atomic move.
     *
     * @return the log as it is now
     * @throws UncheckedIOException when the log cannot be read or verified
     */
    private PredictionEventStore fresh() {
        // shortcut: every read replays and re-verifies the whole log, as the other services do; keep one replayed
        // store per durable head here if the control plane becomes slow on long logs
        try {
            return appends.fresh();
        } catch (IOException | GeneralSecurityException failure) {
            throw new UncheckedIOException(new IOException("coordination log unreadable", failure));
        }
    }

    /**
     * Authenticates a command according to the authority owner of its event type.
     *
     * @param current the log as it is now
     * @param command the command
     * @throws IOException              when a payload is malformed
     * @throws GeneralSecurityException when the actor is not authorized
     */
    private void authorize(PredictionEventStore current, CoordinationCommand command)
            throws IOException, GeneralSecurityException {
        switch (command.type()) {
            case TASK_CREATED -> authorizeTaskCreation(command);
            case TASK_CLAIMED -> authorizeTaskClaim(command);
            case OWNERSHIP_CLAIMED -> authorizeOwnershipClaim(command);
            case TASK_RELEASED -> authorizeTaskRelease(current, command);
            case OWNERSHIP_RELEASED -> authorizeOwnershipRelease(current, command);
            default -> {
                if (!isCoordinatorManagedEvent(command.type())) {
                    authorizePredictionCommand(current, command);
                }
            }
        }
    }

    /**
     * Validates the current owner before releasing a task claim.
     *
     * @param current the log as it is now
     * @param command the {@code TASK_RELEASED} command
     * @throws IOException              when the payload is malformed
     * @throws GeneralSecurityException when the task is unknown or the actor does not own it
     */
    private void authorizeTaskRelease(PredictionEventStore current, CoordinationCommand command)
            throws IOException, GeneralSecurityException {
        var claim = TaskClaim.decode(command.payload());
        var task = current.coordinationProjection().task(command.taskIdentity())
                .orElseThrow(() -> new CoordinationSecurityException("TASK_NOT_FOUND"));
        if (!claim.taskIdentity().equals(command.taskIdentity()) || task.ownerNode().filter(command.actorNode()::equals)
                .isEmpty()) {
            throw new CoordinationSecurityException("ACTOR_NOT_AUTHORIZED");
        }
    }

    /**
     * Validates the current owner before releasing an ownership claim.
     *
     * @param current the log as it is now
     * @param command the {@code OWNERSHIP_RELEASED} command
     * @throws IOException              when the payload is malformed
     * @throws GeneralSecurityException when the capability has no owner or the actor is not it
     */
    private void authorizeOwnershipRelease(PredictionEventStore current, CoordinationCommand command)
            throws IOException, GeneralSecurityException {
        var claim = OwnershipClaim.decode(command.payload());
        var held = current.coordinationProjection().ownership(claim.capabilityIdentity())
                .orElseThrow(() -> new CoordinationSecurityException("OWNERSHIP_NOT_FOUND"));
        if (!claim.taskIdentity().equals(command.taskIdentity()) || !command.actorNode().equals(held.ownerNode())) {
            throw new CoordinationSecurityException("ACTOR_NOT_AUTHORIZED");
        }
    }

    /**
     * Applies requester/owner authority for the prediction-specific lifecycle.
     *
     * @param current the log as it is now
     * @param command the command
     * @throws IOException              when the contract cannot be found or read
     * @throws GeneralSecurityException {@code ACTOR_NOT_AUTHORIZED} when the actor may not take the step
     */
    private void authorizePredictionCommand(PredictionEventStore current, CoordinationCommand command)
            throws IOException, GeneralSecurityException {
        var contract = contractFor(current, command);
        var actor = command.actorNode();
        var requester = actor.equals(contract.requesterNode()) && logicalMatches(command,
                contract.requesterSupervisor(),
                contract.requesterWorker());
        var owner = actor.equals(contract.ownerNode()) && logicalMatches(command, contract.ownerSupervisor(), null);
        var allowed = switch (command.type()) {
            case PREDICTION_CREATED, PREDICTION_ROUTED, VALIDATION_STARTED, SPECULATION_RETIRED,
                 PREDICTION_INVALIDATED -> requester;
            case REQUEST_RECEIVED, ACCEPTED_EXACT, ACCEPTED_EQUIVALENT, CONTRACT_REVISED, IMPLEMENTATION_STARTED,
                 PATCH_READY, CAPABILITY_AVAILABLE -> owner;
            case REQUEST_REJECTED -> requester || owner;
            default -> false;
        };
        if (!allowed) {
            throw new CoordinationSecurityException("ACTOR_NOT_AUTHORIZED");
        }
    }

    /**
     * Loads the authoritative prediction contract from the event log.
     *
     * @param current the log as it is now
     * @param command authenticated command to evaluate
     * @return the contract the command's prediction was created with, or the one it creates
     * @throws IOException when payload validation or durable I/O fails
     */
    private PredictionContract contractFor(PredictionEventStore current, CoordinationCommand command)
            throws IOException {
        if (command.type() == PredictionEventType.PREDICTION_CREATED) {
            var contract = PredictionContract.decode(command.payload());
            if (!contract.predictionIdentity().equals(command.predictionIdentity()) || !contract.projectIdentity()
                    .equals(command.projectIdentity())) {
                throw new CoordinationException("INVALID_PREDICTION_CONTRACT");
            }
            return contract;
        }

        for (var event : current.events()) {
            if (event.predictionId().equals(command.predictionIdentity().value())
                    && event.type() == PredictionEventType.PREDICTION_CREATED) {
                return PredictionContract.decode(CoordinationCommand.decode(event.payload()).payload());
            }
        }
        throw new CoordinationException("PREDICTION_NOT_FOUND");
    }

    // region Nested types

    /**
     * A closeable at-least-once event subscription.
     */
    public static final class Subscription implements AutoCloseable {

        // region Fields

        /**
         * The events not taken yet, bounded by {@link #SUBSCRIBER_CAPACITY}.
         */
        private final BlockingQueue<PredictionEvent> queue;

        /**
         * The service's live subscriptions, which this one leaves when closed.
         */
        private final CopyOnWriteArrayList<Subscription> owners;

        /**
         * Whether an event was dropped because the queue was full.
         */
        private volatile boolean overflowed;

        // region Constructors

        /**
         * Creates a subscription; the service registers it.
         *
         * @param queue  the bounded queue
         * @param owners the service's live subscriptions
         */
        private Subscription(BlockingQueue<PredictionEvent> queue, CopyOnWriteArrayList<Subscription> owners) {
            this.queue = queue;
            this.owners = owners;
        }

        // region Public methods

        /**
         * Takes the next event, waiting as needed.
         *
         * @return next event
         * @throws InterruptedException interrupted
         */
        public PredictionEvent take() throws InterruptedException {
            return queue.take();
        }

        /**
         * Polls one already-queued event without waiting.
         *
         * @return queued event, or null when empty
         */
        public PredictionEvent poll() {
            return queue.poll();
        }

        /**
         * Returns whether this subscriber missed events because its bounded queue overflowed.
         *
         * @return true when the subscriber must refresh from a durable cursor
         */
        public boolean overflowed() {
            return overflowed;
        }

        /**
         * Removes this subscription from the live fan-out.
         */
        @Override
        public void close() {
            owners.remove(this);
        }

        // region Private helpers

        /**
         * Queues an event, or marks the subscription overflowed when the queue is full.
         *
         * @param event the appended event
         */
        private void offer(PredictionEvent event) {
            if (!queue.offer(event)) {
                overflowed = true;
            }
        }

        /**
         * Marks the subscription overflowed, for a replay larger than its queue.
         */
        private void markOverflowed() {
            overflowed = true;
        }
    }
}
