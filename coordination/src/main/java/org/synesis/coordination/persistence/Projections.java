package org.synesis.coordination.persistence;

import java.io.IOException;
import java.util.List;
import org.synesis.coordination.domain.capability.CapabilityRequestProjection;
import org.synesis.coordination.domain.collaboration.AppendAdmission;
import org.synesis.coordination.domain.collaboration.CollaborationProjection;
import org.synesis.coordination.domain.collaboration.ProjectionView;
import org.synesis.coordination.domain.collaboration.WorkGroupProjection;
import org.synesis.coordination.domain.contract.ContractProjection;
import org.synesis.coordination.domain.conversation.ConversationProjection;
import org.synesis.coordination.domain.identity.ProjectId;
import org.synesis.coordination.domain.operator.OperatorRequestProjection;
import org.synesis.coordination.domain.prediction.ApplyMode;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionProjection;
import org.synesis.coordination.domain.task.CoordinationProjection;
import org.synesis.coordination.domain.task.TaskCompletionProjection;
import org.synesis.coordination.domain.membership.MembershipProjection;
import org.synesis.coordination.domain.policy.PolicyProjection;
import org.synesis.coordination.domain.trash.TrashProjection;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.exception.CoordinationNullException;
import org.synesis.coordination.exception.CoordinationStateException;
import org.synesis.coordination.exception.MissingReferenceException;

/**
 * Every projection of one computer's copy of a project, and the three ways an entry reaches them (ADR-0098 step 4,
 * {@link ApplyMode}): this computer's own entry is checked by every rule before it is written; an entry of another
 * computer's log is judged only by the rules that make it count for nothing, applied on copies first, and held back
 * when it names something not seen yet; an entry already taken is applied.
 */
final class Projections implements ProjectionView {

    // region Constants

    /**
     * Where an arriving entry that could not be applied is reported.
     */
    private static final System.Logger LOGGER = System.getLogger(Projections.class.getName());

    // region Fields

    /**
     * The project these projections belong to.
     */
    private final ProjectId project;

    /**
     * The prediction lifecycles.
     */
    private final PredictionProjection prediction = new PredictionProjection();

    /**
     * The tasks and their ownership claims.
     */
    private final CoordinationProjection coordination = new CoordinationProjection();

    /**
     * The capability requests between lanes.
     */
    private final CapabilityRequestProjection capabilityRequests = new CapabilityRequestProjection();

    /**
     * The snapshots, reviews and integration of tasks.
     */
    private final TaskCompletionProjection taskCompletion = new TaskCompletionProjection();

    /**
     * The participants and their lanes.
     */
    private final CollaborationProjection collaboration = new CollaborationProjection();

    /**
     * The work groups and their grants.
     */
    private final WorkGroupProjection workGroups = new WorkGroupProjection();

    /**
     * The public contracts over claimed files.
     */
    private final ContractProjection contracts = new ContractProjection();

    /**
     * The requests to the operator.
     */
    private final OperatorRequestProjection operatorRequests = new OperatorRequestProjection();

    /**
     * The conversations between lanes.
     */
    private final ConversationProjection conversations = new ConversationProjection();

    /**
     * Who belongs to the shared project.
     */
    private final MembershipProjection membership;

    /**
     * The owner's decisions about how the project is gated.
     */
    private final PolicyProjection policy;

    /**
     * The trashed work.
     */
    private final TrashProjection trash = new TrashProjection();

    /**
     * Every projection above, in validation and application order; the one place a new projection is registered.
     */
    private final List<Stage> stages = List.of(
            new Stage((event, mode, revision) -> prediction.validate(event, mode),
                    (event, revision) -> prediction.apply(event)),
            new Stage((event, mode, revision) -> coordination.validate(event, mode),
                    (event, revision) -> coordination.apply(event)),
            new Stage(capabilityRequests::validate, capabilityRequests::apply),
            new Stage((event, mode, revision) -> taskCompletion.validate(event, mode),
                    (event, revision) -> taskCompletion.apply(event)),
            new Stage(collaboration::validate, collaboration::apply),
            new Stage((event, mode, revision) -> workGroups.validate(event, mode),
                    (event, revision) -> workGroups.apply(event)),
            new Stage((event, mode, revision) -> contracts.validate(event, mode),
                    (event, revision) -> contracts.apply(event)),
            new Stage((event, mode, revision) -> operatorRequests.validate(event, mode),
                    (event, revision) -> operatorRequests.apply(event)),
            new Stage(conversations::validate, conversations::apply),
            new Stage((event, mode, revision) -> membership().validate(event, mode),
                    (event, revision) -> membership().apply(event)),
            new Stage((event, mode, revision) -> policy().validate(event, mode),
                    (event, revision) -> policy().apply(event)),
            new Stage((event, mode, revision) -> trash.validate(event, mode),
                    (event, revision) -> trash.apply(event)));

    // region Constructors

    /**
     * Creates empty projections of one project.
     *
     * @param project the project
     */
    Projections(ProjectId project) {
        this.project = CoordinationNullException.requireNonNull(project, "project");
        this.membership = new MembershipProjection(project.value());
        this.policy = new PolicyProjection(project.value(), membership);
    }

    // region Public methods

    /**
     * {@inheritDoc}
     */
    @Override
    public ProjectId projectIdentity() {
        return project;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public TaskCompletionProjection taskCompletionProjection() {
        return taskCompletion;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CollaborationProjection collaborationProjection() {
        return collaboration;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public WorkGroupProjection workGroupProjection() {
        return workGroups;
    }

    // region Package methods

    /**
     * Refuses this computer's own new entry when any rule refuses it. Nothing is changed.
     *
     * @param event    the signed entry about to be written
     * @param revision the local revision the entry would take
     * @throws IOException with the refusal code
     */
    void check(PredictionEvent event, long revision) throws IOException {
        for (var stage : stages) {
            stage.validate().accept(event, ApplyMode.CHECK, revision);
        }
        // Last, so a rule of one projection answers first. It reads every projection and applies nothing.
        AppendAdmission.check(event, this);
    }

    /**
     * Takes an entry of another computer's log: applies it, holds it back, or counts it for nothing. It never
     * throws for what the entry says, so one entry cannot stop a copy of a log.
     *
     * @param event    a verified entry of another computer's log
     * @param revision the local revision the entry takes if it applies
     * @return how it was taken
     * @throws IOException when the entry passed its trial and still failed to apply, which is a defect here
     */
    Arrival arrive(PredictionEvent event, long revision) throws IOException {
        try {
            AppendAdmission.checkArrival(event, this);
            for (var stage : stages) {
                stage.validate().accept(event, ApplyMode.ARRIVAL, revision);
            }
        } catch (MissingReferenceException waiting) {
            return new Arrival(waiting.code(), true);
        } catch (CoordinationException broken) {
            collaboration.countedForNothing(event);
            return new Arrival(broken.code(), false);
        } catch (CoordinationStateException broken) {
            collaboration.countedForNothing(event);
            return new Arrival("PREDICTION_TRANSITION_INVALID", false);
        } catch (IOException | RuntimeException unreadable) {
            collaboration.countedForNothing(event);
            LOGGER.log(System.Logger.Level.WARNING, "An arriving entry could not be applied and counts for nothing.",
                    unreadable);
            return new Arrival("ENTRY_UNREADABLE", false);
        }
        apply(event, revision);
        return Arrival.APPLIED;
    }

    /**
     * Applies an entry already judged: this computer's own after its check, or one in its applied order.
     *
     * @param event    the entry
     * @param revision its local revision
     * @throws IOException when a projection cannot apply it
     */
    void apply(PredictionEvent event, long revision) throws IOException {
        for (var stage : stages) {
            stage.apply().accept(event, revision);
        }
        // A removed computer's lane announced before its removal may arrive after it: it ends as its removal ended the
        // others, so every computer frees the same claims whatever the order (ADR-0098 step 6, designer item 10).
        if (event.type() == PredictionEventType.WORK_INTENT_ANNOUNCED && membership.removedHead(event.actorNodeId()).isPresent()) {
            collaboration.endLanesOf(event.actorNodeId());
        }
    }

    /**
     * Returns the prediction lifecycles.
     *
     * @return the projection
     */
    PredictionProjection prediction() {
        return prediction;
    }

    /**
     * Returns the tasks and their ownership claims.
     *
     * @return the projection
     */
    CoordinationProjection coordination() {
        return coordination;
    }

    /**
     * Returns the capability requests between lanes.
     *
     * @return the projection
     */
    CapabilityRequestProjection capabilityRequests() {
        return capabilityRequests;
    }

    /**
     * Returns the public contracts over claimed files.
     *
     * @return the projection
     */
    ContractProjection contracts() {
        return contracts;
    }

    /**
     * Returns the requests to the operator.
     *
     * @return the projection
     */
    OperatorRequestProjection operatorRequests() {
        return operatorRequests;
    }

    /**
     * Returns the owner's decisions about how the project is gated.
     *
     * @return the projection
     */
    PolicyProjection policy() {
        return policy;
    }

    /**
     * Returns who belongs to the shared project.
     *
     * @return the projection
     */
    MembershipProjection membership() {
        return membership;
    }

    /**
     * Returns the conversations between lanes.
     *
     * @return the projection
     */
    ConversationProjection conversations() {
        return conversations;
    }

    /**
     * Returns the trashed work.
     *
     * @return the projection
     */
    TrashProjection trash() {
        return trash;
    }

    // region Nested types

    /**
     * How one arriving entry was taken.
     *
     * @param code empty when the entry applied; otherwise the code it waits on or the rule it broke
     * @param held whether the entry waits for something it names, and is to be tried again
     */
    record Arrival(String code, boolean held) {

        /**
         * The taking of an entry that applied.
         */
        private static final Arrival APPLIED = new Arrival("", false);

        /**
         * Tells whether the entry applied.
         *
         * @return true when no code is given
         */
        boolean applied() {
            return code.isEmpty();
        }
    }

    /**
     * Judges an entry on a copy of one projection.
     */
    @FunctionalInterface
    private interface Judge {

        /**
         * Judges the entry.
         *
         * @param event    the entry
         * @param mode     how it is judged
         * @param revision the local revision it would take
         * @throws IOException with the rule it breaks, or {@link MissingReferenceException} when it waits
         */
        void accept(PredictionEvent event, ApplyMode mode, long revision) throws IOException;
    }

    /**
     * Applies a judged entry to one projection.
     */
    @FunctionalInterface
    private interface Transition {

        /**
         * Applies the entry.
         *
         * @param event    the entry
         * @param revision its local revision
         * @throws IOException when the projection cannot apply it
         */
        void accept(PredictionEvent event, long revision) throws IOException;
    }

    /**
     * How one projection judges an entry on a copy of itself, and applies it.
     *
     * @param validate how it judges an entry
     * @param apply    how it applies a judged entry
     */
    private record Stage(Judge validate, Transition apply) {
    }
}
