package org.synesis.coordination.domain.prediction;

import java.io.IOException;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.synesis.coordination.domain.identity.PredictionId;
import org.synesis.coordination.exception.CoordinationNullException;
import org.synesis.coordination.exception.CoordinationStateException;
import org.synesis.coordination.exception.MissingReferenceException;

/**
 * Deterministic in-memory projection of prediction events.
 *
 * <p>This computer's own steps must follow the lifecycle exactly. A step from another computer's log is a fact: it
 * waits for a step it follows that has not arrived, and otherwise never refuses, so two computers that took sibling
 * steps settle on the same state in either order.</p>
 */
public final class PredictionProjection {

    // region Constants

    /**
     * The states a prediction can take from {@code RECEIVED}, of which a computer takes one.
     */
    private static final Set<PredictionState> FORK = EnumSet.of(PredictionState.ACCEPTED_EXACT, PredictionState.ACCEPTED_EQUIVALENT, PredictionState.REVISED);

    /**
     * The states no step leaves.
     */
    private static final Set<PredictionState> TERMINAL = EnumSet.of(PredictionState.RETIRED, PredictionState.INVALIDATED, PredictionState.REJECTED, PredictionState.EXPIRED);

    // region Fields

    /**
     * The current state of each prediction, guarded by this projection's monitor.
     */
    private final Map<PredictionId, PredictionState> states = new LinkedHashMap<>();

    /**
     * The node whose step set each prediction's current state; it decides between two sibling steps.
     */
    private final Map<PredictionId, String> writers = new LinkedHashMap<>();

    // region Constructors

    /**
     * Creates an empty projection.
     */
    public PredictionProjection() {
    }

    // region Public methods

    /**
     * Applies one event and rejects illegal lifecycle transitions.
     *
     * @param event event to apply
     * @throws CoordinationStateException when the event cannot follow the current state
     */
    public synchronized void apply(PredictionEvent event) {
        CoordinationNullException.requireNonNull(event, "event");
        PredictionState next;
        try {
            next = next(event, ApplyMode.REPLAY);
        } catch (MissingReferenceException unreachable) {
            throw new CoordinationStateException(unreachable.code());
        }

        if (next != null && next != states.put(event.predictionIdentity(), next)) {
            writers.put(event.predictionIdentity(), event.actorNodeId());
        }
    }

    /**
     * Judges an event as {@code mode} says without mutating the projection (ADR-0100, "Every rule an arriving
     * entry can reach"). Off this computer's own append, a step written by the other party while this one was
     * already past it keeps the state, a terminal state absorbs later steps, and a step whose predecessor has not
     * arrived waits for it.
     *
     * @param event event to judge
     * @param mode  how the event is judged
     * @throws IOException {@link MissingReferenceException} when an earlier step has not arrived
     */
    public synchronized void validate(PredictionEvent event, ApplyMode mode) throws IOException {
        next(event, mode);
    }

    /**
     * Validates an event against the current state without mutating the projection.
     *
     * @param event event to validate
     * @return resulting state if the event were applied, or {@code null} for an event outside the prediction
     *         lifecycle
     * @throws CoordinationStateException when the event cannot follow the current state
     */
    public synchronized PredictionState validate(PredictionEvent event) {
        CoordinationNullException.requireNonNull(event, "event");
        if (!event.type().isPredictionLifecycle()) {
            return null;
        }

        return transition(states.get(event.predictionIdentity()), event.type());
    }

    /**
     * Returns the current state, or empty when no creation event has arrived.
     *
     * @param predictionId prediction identifier
     * @return current state when known
     */
    public synchronized Optional<PredictionState> state(UUID predictionId) {
        return predictionId == null ? Optional.empty() : state(new PredictionId(predictionId));
    }

    /**
     * Returns the current state for a typed prediction identity.
     *
     * @param predictionId prediction identity
     * @return current state when known
     */
    public synchronized Optional<PredictionState> state(PredictionId predictionId) {
        return Optional.ofNullable(states.get(CoordinationNullException.requireNonNull(predictionId, "prediction ID")));
    }

    /**
     * Returns a stable snapshot of all known prediction states.
     *
     * @return immutable state snapshot
     */
    public synchronized Map<UUID, PredictionState> snapshot() {
        var snapshot = new LinkedHashMap<UUID, PredictionState>();
        states.forEach((id, state) -> snapshot.put(id.value(), state));
        return Map.copyOf(snapshot);
    }

    // region Judging an event

    /**
     * Returns the state an event leads to, as {@code mode} judges it.
     *
     * @param event the event
     * @param mode  how the event is judged
     * @return the resulting state, or null for an event outside the prediction lifecycle
     * @throws MissingReferenceException  when an arriving step follows one that has not arrived
     * @throws CoordinationStateException when this computer's own step, or a replayed one, cannot follow
     */
    private PredictionState next(PredictionEvent event, ApplyMode mode) throws MissingReferenceException {
        if (mode.checking()) {
            return validate(event);
        }

        try {
            return validate(event);
        } catch (CoordinationStateException refused) {
            var current = states.get(event.predictionIdentity());
            var predecessor = predecessor(event.type());
            if (current == null || (predecessor != null && current.ordinal() < predecessor.ordinal() && !TERMINAL.contains(current))) {
                if (mode == ApplyMode.ARRIVAL) {
                    throw new MissingReferenceException("PREDICTION_STEP_NOT_SEEN");
                }

                throw refused;
            }

            if (event.type() == PredictionEventType.PREDICTION_CREATED) {
                throw refused;
            }

            // Two computers took sibling steps (an exact acceptance and a revision, both after RECEIVED) or two terminal
            // steps: the lower node's stands, so the state is the same in either order (designer item 18 case 2). A
            // later step follows any of the siblings, so past the fork nothing is replaced.
            var sibling = siblingState(event.type());
            var writer = writers.get(event.predictionIdentity());
            if (sibling != null && writer != null && event.actorNodeId().compareTo(writer) < 0
                    && (TERMINAL.contains(current) ? TERMINAL.contains(sibling) : FORK.contains(current) && FORK.contains(sibling))) {
                return sibling;
            }

            return current;
        }
    }

    // region Transition table

    /**
     * Selects the transition table for the prediction's current lifecycle state.
     *
     * @param current the current state, or null before creation
     * @param type    the step
     * @return the state the step leads to
     * @throws CoordinationStateException when the step cannot follow the current state
     */
    private static PredictionState transition(PredictionState current, PredictionEventType type) {
        if (current != null) {
            return transitionAfterCreation(current, type);
        }

        if (type != PredictionEventType.PREDICTION_CREATED) {
            throw new CoordinationStateException("prediction must be created first");
        }

        return PredictionState.PROPOSED;
    }

    /**
     * Applies an event to an already-created prediction lifecycle.
     *
     * @param current the current state
     * @param type    the step
     * @return the state the step leads to
     * @throws CoordinationStateException when the step cannot follow the current state
     */
    private static PredictionState transitionAfterCreation(PredictionState current, PredictionEventType type) {
        return switch (type) {
            case PREDICTION_CREATED -> throw new CoordinationStateException("duplicate creation from " + current + " via " + type);
            case PREDICTION_ROUTED -> require(current, PredictionState.ROUTED, PredictionState.PROPOSED);
            case REQUEST_RECEIVED -> require(current, PredictionState.RECEIVED, PredictionState.ROUTED);
            case ACCEPTED_EXACT -> require(current, PredictionState.ACCEPTED_EXACT, PredictionState.RECEIVED);
            case ACCEPTED_EQUIVALENT -> require(current, PredictionState.ACCEPTED_EQUIVALENT, PredictionState.RECEIVED);
            case CONTRACT_REVISED -> require(current, PredictionState.REVISED, PredictionState.RECEIVED);
            case IMPLEMENTATION_STARTED -> require(current,
                    PredictionState.IMPLEMENTING,
                    PredictionState.ACCEPTED_EXACT,
                    PredictionState.ACCEPTED_EQUIVALENT,
                    PredictionState.REVISED);
            case PATCH_READY -> require(current, PredictionState.PATCH_READY, PredictionState.IMPLEMENTING);
            case CAPABILITY_AVAILABLE -> require(current, PredictionState.AVAILABLE, PredictionState.PATCH_READY);
            case VALIDATION_STARTED -> require(current, PredictionState.VALIDATING, PredictionState.AVAILABLE);
            case SPECULATION_RETIRED -> require(current, PredictionState.RETIRED, PredictionState.VALIDATING);
            case PREDICTION_INVALIDATED -> requireNonTerminal(current, PredictionState.INVALIDATED);
            case REQUEST_REJECTED -> requireNonTerminal(current, PredictionState.REJECTED);
            case PREDICTION_EXPIRED -> requireNonTerminal(current, PredictionState.EXPIRED);
            default -> current;
        };
    }

    /**
     * Allows a step only from the states it follows.
     *
     * @param current the current state
     * @param result  the state the step leads to
     * @param allowed the states the step may follow
     * @return {@code result}
     * @throws CoordinationStateException when the current state is not one of {@code allowed}
     */
    private static PredictionState require(PredictionState current, PredictionState result, PredictionState... allowed) {
        if (!Arrays.asList(allowed).contains(current)) {
            throw new CoordinationStateException("invalid transition from " + current);
        }

        return result;
    }

    /**
     * Allows a step from any state but a terminal one.
     *
     * @param current the current state
     * @param result  the state the step leads to
     * @return {@code result}
     * @throws CoordinationStateException when the current state is terminal
     */
    private static PredictionState requireNonTerminal(PredictionState current, PredictionState result) {
        if (TERMINAL.contains(current)) {
            throw new CoordinationStateException("terminal prediction cannot transition");
        }

        return result;
    }

    /**
     * Returns the state a fork or terminal step leads to.
     *
     * @param type the step
     * @return the state, or null for any other step
     */
    private static PredictionState siblingState(PredictionEventType type) {
        return switch (type) {
            case ACCEPTED_EXACT -> PredictionState.ACCEPTED_EXACT;
            case ACCEPTED_EQUIVALENT -> PredictionState.ACCEPTED_EQUIVALENT;
            case CONTRACT_REVISED -> PredictionState.REVISED;
            case PREDICTION_INVALIDATED -> PredictionState.INVALIDATED;
            case REQUEST_REJECTED -> PredictionState.REJECTED;
            case PREDICTION_EXPIRED -> PredictionState.EXPIRED;
            default -> null;
        };
    }

    /**
     * Returns the earliest state a step can follow.
     *
     * @param type the step
     * @return the state, or null for a step allowed from any state that is not terminal
     */
    private static PredictionState predecessor(PredictionEventType type) {
        return switch (type) {
            case PREDICTION_ROUTED -> PredictionState.PROPOSED;
            case REQUEST_RECEIVED -> PredictionState.ROUTED;
            case ACCEPTED_EXACT, ACCEPTED_EQUIVALENT, CONTRACT_REVISED -> PredictionState.RECEIVED;
            case IMPLEMENTATION_STARTED -> PredictionState.ACCEPTED_EXACT;
            case PATCH_READY -> PredictionState.IMPLEMENTING;
            case CAPABILITY_AVAILABLE -> PredictionState.PATCH_READY;
            case VALIDATION_STARTED -> PredictionState.AVAILABLE;
            case SPECULATION_RETIRED -> PredictionState.VALIDATING;
            default -> null;
        };
    }
}
