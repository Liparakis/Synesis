package org.synesis.workspace.application.collaboration;

import static org.synesis.workspace.application.collaboration.WorkspaceCollaborationService.participantHandle;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.domain.identity.ParticipantId;
import org.synesis.coordination.domain.identity.ProviderSessionId;
import org.synesis.coordination.domain.task.TaskCompletionState;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;

/**
 * Decides whether a file mutation is covered by an active claim.
 *
 * <p>It reads durable coordination state only and holds none of its own, so the decision stays stateless and
 * fail-closed: any failure to read that state classifies the mutation as requiring a coordination intent. Every
 * part of one decision is read from a single replay of the log, so a claim and its completion fence are never
 * judged on two different states. It is separate from {@link WorkspaceCollaborationService} because the
 * completion-fence and claim-ownership rules form one authority policy that the binding delegates should not
 * obscure.</p>
 */
final class MutationAdmission {

    // region Constants

    /**
     * The classification of a mutation the caller may make.
     */
    private static final String ALLOWED = "allowed";

    /**
     * The classification of a mutation another participant's active claim overlaps.
     */
    private static final String OVERLAPPING_CLAIM = "overlapping_claim";

    /**
     * The classification of a mutation that needs a claim of the caller's own first, and of every decision whose
     * state cannot be read.
     */
    private static final String COORDINATION_INTENT_REQUIRED = "coordination_intent_required";

    /**
     * Task states that fence a lane's worktree: a completion has been prepared or published, so the tree a snapshot
     * holds must not change under it, even while the claim projection still lists the reserved selector. An enum set,
     * because a task with no recorded state is not fenced and {@code Set.of} would throw on the lookup.
     */
    private static final Set<TaskCompletionState> FENCING_STATES = EnumSet.of(TaskCompletionState.COMPLETION_PREPARED,
            TaskCompletionState.INTEGRATION_PENDING,
            TaskCompletionState.INTEGRATING,
            TaskCompletionState.INTEGRATION_BLOCKED,
            TaskCompletionState.REPAIR_REQUIRED);

    // endregion

    // region Constructors

    /**
     * Prevents instantiation of this holder of static policy.
     */
    private MutationAdmission() {
    }

    // endregion

    // region Package methods

    /**
     * Returns a stable mutation authorization classification for an already resolved binding.
     *
     * @param location     initialized project location
     * @param binding      exact provider binding
     * @param relativePath repository-relative target
     * @return {@code allowed}, {@code overlapping_claim}, or {@code coordination_intent_required}
     */
    static String mutationReason(ProjectLocation location, ProviderSessionBindingService.Binding binding, String relativePath) {
        try {
            return classify(location.openCoordinationStore(), binding, relativePath);
        } catch (Exception failure) {
            return COORDINATION_INTENT_REQUIRED;
        }
    }

    /**
     * Returns whether an exact active claim authorizes this binding to mutate the target.
     *
     * <p>This is narrower than {@link #mutationReason(ProjectLocation, ProviderSessionBindingService.Binding, String)},
     * which intentionally allows legacy projects that have not activated collaboration. A claim is required when
     * continuing a stale assigned worktree after a sibling advances the control checkout.</p>
     *
     * @param location     initialized project location
     * @param binding      exact provider binding
     * @param relativePath repository-relative target
     * @return true only when the binding's active intent owns the target and has no completion fence
     */
    static boolean hasActiveMutationClaim(ProjectLocation location, ProviderSessionBindingService.Binding binding, String relativePath) {
        if (binding == null || relativePath == null || relativePath.isBlank()) {
            return false;
        }

        try {
            var store = location.openCoordinationStore();
            var active = store.collaborationProjection().activeIntents();
            return owns(active, participantHandle(binding.sessionId()), ResourceSelector.pathExact(relativePath)) && ALLOWED.equals(classify(store, binding, relativePath));
        } catch (Exception failure) {
            return false;
        }
    }

    // endregion

    // region Classification

    /**
     * Classifies a mutation against one replay of the log.
     *
     * @param store        the replayed coordination store
     * @param binding      exact provider binding
     * @param relativePath repository-relative target
     * @return {@code allowed}, {@code overlapping_claim}, or {@code coordination_intent_required}
     */
    private static String classify(PredictionEventStore store, ProviderSessionBindingService.Binding binding, String relativePath) {
        var active = store.collaborationProjection().activeIntents();
        if (active.isEmpty() && !store.collaborationProjection().activated()) {
            return ALLOWED;
        }

        var participant = participantHandle(binding.sessionId());
        if (fenced(store, active, binding, participant)) {
            return COORDINATION_INTENT_REQUIRED;
        }

        var selector = ResourceSelector.pathExact(relativePath);
        if (owns(active, participant, selector)) {
            return ALLOWED;
        }

        return active.stream().anyMatch(intent -> intent.selectors().stream().anyMatch(selector::overlaps)) ? OVERLAPPING_CLAIM : COORDINATION_INTENT_REQUIRED;
    }

    /**
     * Tells whether the caller's lane is fenced by a completion: a snapshot of its session or participant is in a
     * {@link #FENCING_STATES fencing state}, or a prepared completion names its active intent at its current epoch.
     *
     * @param store       the replayed coordination store
     * @param active      the active intents of that replay
     * @param binding     exact provider binding
     * @param participant participant handle of the binding
     * @return whether a mutation must be refused whatever the claim
     */
    private static boolean fenced(PredictionEventStore store, List<WorkIntent> active, ProviderSessionBindingService.Binding binding, String participant) {
        var completion = store.taskCompletionProjection();
        var session = new ProviderSessionId(binding.sessionId());
        var published = completion.allSnapshots().stream()
                .filter(snapshot -> snapshot.provenance().bindingSessionIdentity().equals(session) || snapshot.provenance().participant().equals(participant))
                .anyMatch(snapshot -> FENCING_STATES.contains(completion.taskState(snapshot.taskId())));
        return published || completion.allPrepared().stream()
                .anyMatch(prepared -> active.stream().anyMatch(intent -> intent.intentId().equals(prepared.laneId()) && intent.participant().equals(participant) && intent.version() == prepared.claimEpoch()));
    }

    /**
     * Tells whether the participant holds an active claim overlapping the selector, by the same rule as
     * {@code WorkIntentService.owns}.
     *
     * @param active      the active intents of one replay
     * @param participant exact participant handle
     * @param selector    the mutation target
     * @return whether one of the participant's intents covers the target
     */
    private static boolean owns(List<WorkIntent> active, String participant, ResourceSelector selector) {
        var owner = new ParticipantId(participant);
        return active.stream().filter(intent -> intent.participantIdentity().equals(owner)).anyMatch(intent -> intent.selectors().stream().anyMatch(selector::overlaps));
    }

    // endregion
}
