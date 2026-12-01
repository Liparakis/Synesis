package org.synesis.coordination;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Arrays;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;
import org.synesis.coordination.domain.capability.CapabilityRequestProjection;
import org.synesis.coordination.domain.collaboration.CollaborationProjection;
import org.synesis.coordination.domain.collaboration.WorkGroupProjection;
import org.synesis.coordination.domain.contract.ContractProjection;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionProjection;
import org.synesis.coordination.domain.task.CoordinationProjection;
import org.synesis.coordination.domain.task.TaskCompletionProjection;

/**
 * Checks, for every event projection, that validating an event never changes the projection, and that whatever
 * validation accepts, applying the same event to an identical copy accepts too.
 *
 * <p>Validation judges this computer's own new entry by every rule; applying takes an entry already judged, which
 * may have been judged on another computer against another view (ADR-0098 step 4), so applying refuses less. Before
 * step 4 the two were the same function and this check required them to decide alike.</p>
 */
public final class ProjectionValidation {

    // region Constants

    /**
     * Every event projection that the check covers.
     */
    private static final List<Subject<?>> SUBJECTS = List.of(
            new Subject<>("prediction",
                    PredictionProjection::new,
                    PredictionProjection::apply,
                    PredictionProjection::validate,
                    projection -> projection.snapshot()),
            new Subject<>("coordination",
                    CoordinationProjection::new,
                    CoordinationProjection::apply,
                    CoordinationProjection::validate,
                    projection -> Arrays.asList(projection.tasks(), projection.ownerships())),
            new Subject<>("capability",
                    CapabilityRequestProjection::new,
                    CapabilityRequestProjection::apply,
                    CapabilityRequestProjection::validate,
                    projection -> Arrays.asList(projection.records(),
                            projection.allValidationContexts(),
                            projection.recordsByHandle().keySet().stream()
                                    .map(projection::findLatestImplementation).toList())),
            new Subject<>("task completion",
                    TaskCompletionProjection::new,
                    TaskCompletionProjection::apply,
                    TaskCompletionProjection::validate,
                    projection -> Arrays.asList(projection.allSnapshots(),
                            projection.allPrepared(),
                            projection.allPrepared().stream()
                                    .map(prepared -> projection.taskState(prepared.taskIdentity())).toList(),
                            projection.readySnapshots(),
                            projection.pendingReviewSnapshots(),
                            projection.activeIntegrationAttempt(),
                            projection.lastControlHeadAdvanced())),
            new Subject<>("collaboration",
                    CollaborationProjection::new,
                    CollaborationProjection::apply,
                    CollaborationProjection::validate,
                    projection -> Arrays.asList(projection.activeIntents(),
                            projection.participants(),
                            projection.requests(),
                            projection.noChangeCompletions(),
                            projection.activated())),
            new Subject<>("work group",
                    WorkGroupProjection::new,
                    WorkGroupProjection::apply,
                    WorkGroupProjection::validate,
                    projection -> Arrays.asList(projection.groups(),
                            projection.grants(),
                            projection.reviewValidations(),
                            projection.grants().stream()
                                    .map(grant -> Arrays.asList(projection.grantAvailable(grant.identity()),
                                            projection.grantConsumed(grant.identity()),
                                            projection.grantSuperseded(grant.identity()),
                                            projection.continuationGrant(grant.identity()))).toList())),
            new Subject<>("contract",
                    ContractProjection::new,
                    ContractProjection::apply,
                    ContractProjection::validate,
                    projection -> Arrays.asList(projection.contracts(),
                            projection.contracts().stream()
                                    .map(contract -> Arrays.asList(projection.bindings(contract.contractId()),
                                            projection.openChangeRequestsFor(contract.ownerLineageId()),
                                            projection.changeRequestsFiledBy(contract.ownerLineageId()))).toList())));

    // endregion

    // region Helpers

    /**
     * Not instantiable; the class only offers a static check.
     */
    private ProjectionValidation() {
    }

    /**
     * Replays {@code log} into each projection. Before each event, and again for every event once the whole log
     * is applied, validation must leave the projection unchanged, and an event it accepts must apply to a copy.
     *
     * @param log the signed events of one project, in order
     */
    public static void assertValidateMatchesApplyOnCopy(List<PredictionEvent> log) throws Exception {
        for (Subject<?> subject : SUBJECTS) {
            check(subject, log);
        }
    }

    /**
     * Compares validation with apply for every prefix of the log and then for every event against the whole log.
     */
    private static <P> void check(Subject<P> subject, List<PredictionEvent> log) throws Exception {
        for (int prefix = 0; prefix < log.size(); prefix++) {
            compare(subject, log.subList(0, prefix), log.get(prefix));
        }
        for (PredictionEvent event : log) {
            compare(subject, log, event);
        }
    }

    /**
     * Replays the prefix into two copies, validates the event on one and applies it to the other, and fails if
     * validation changed state or accepted what apply refuses.
     */
    private static <P> void compare(Subject<P> subject, List<PredictionEvent> prefix, PredictionEvent event)
            throws Exception {
        P live = replay(subject, prefix);
        P twin = replay(subject, prefix);
        Object before = subject.state().apply(live);
        String validated = outcome(() -> subject.validate().run(live, event));
        assertEquals(before, subject.state().apply(live), subject.name() + " changed by validate");
        String applied = outcome(() -> subject.apply().run(twin, event));
        if (validated.equals("accepted")) {
            assertEquals("accepted", applied, subject.name() + " validate accepts what apply on a copy refuses");
        }
    }

    /**
     * Builds a projection by applying the events in order.
     */
    private static <P> P replay(Subject<P> subject, List<PredictionEvent> events) throws Exception {
        P projection = subject.create().get();
        for (PredictionEvent event : events) {
            subject.apply().run(projection, event);
        }
        return projection;
    }

    /**
     * Runs an action and returns accepted or the exception type and message.
     */
    private static String outcome(Action action) {
        try {
            action.run();
            return "accepted";
        } catch (Exception rejection) {
            return rejection.getClass().getName() + ": " + rejection.getMessage();
        }
    }

    // endregion

    // region Types

    /**
     * One projection operation that may throw.
     */
    private interface Step<P> {

        /**
         * Runs the operation on a projection for an event.
         */
        void run(P projection, PredictionEvent event) throws Exception;
    }

    /**
     * One projection under check, with how to create it, apply and validate events and read its observable state.
     */
    private record Subject<P>(String name, Supplier<P> create, Step<P> apply, Step<P> validate,
                              Function<P, Object> state) {}

    /**
     * An operation that may throw, whose outcome is recorded as text.
     */
    private interface Action {

        /**
         * Runs the operation.
         */
        void run() throws Exception;
    }

    // endregion
}
