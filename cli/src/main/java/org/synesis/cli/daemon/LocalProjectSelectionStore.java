package org.synesis.cli.daemon;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Bounded, process-local state for one-shot local project selection.
 *
 * <p>The store deliberately retains no durable state. The original link is kept only until the first valid selection,
 * because the daemon must dispatch the exact text that caused the selection request. A selection is claimed at most
 * once, expires after {@link #ttl}, and the store refuses new selections once {@link #maxContexts} are held, so a caller
 * cannot grow it without bound.</p>
 */
final class LocalProjectSelectionStore {

    // region Constants

    /**
     * How many selections the daemon's store holds at once.
     */
    static final int DEFAULT_MAX_CONTEXTS = 64;

    /**
     * How long the daemon's selections stay claimable.
     */
    static final Duration DEFAULT_TTL = Duration.ofMinutes(2);

    // endregion

    // region Fields

    /**
     * The source of the current time, injectable so expiry can be tested.
     */
    private final Clock clock;

    /**
     * The most selections held at once, ended ones included until they are forgotten.
     */
    private final int maxContexts;

    /**
     * How long a selection stays claimable, and how long an ended one is remembered after that.
     */
    private final Duration ttl;

    /**
     * Every held selection by ID, guarded by this object's monitor.
     */
    private final Map<UUID, Context> contexts = new LinkedHashMap<>();

    // endregion

    // region Constructors

    /**
     * Creates the daemon's store, with the system clock and the default bounds.
     */
    LocalProjectSelectionStore() {
        this(Clock.systemUTC(), DEFAULT_MAX_CONTEXTS, DEFAULT_TTL);
    }

    /**
     * Creates a store with explicit bounds.
     *
     * @param clock       the source of the current time
     * @param maxContexts the most selections held at once, positive
     * @param ttl         how long a selection stays claimable, positive
     * @throws IllegalArgumentException when a bound is not positive
     */
    LocalProjectSelectionStore(Clock clock, int maxContexts, Duration ttl) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.ttl = Objects.requireNonNull(ttl, "ttl");
        if (maxContexts <= 0) {
            throw new IllegalArgumentException("max contexts must be positive, got " + maxContexts);
        }

        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive, got " + ttl);
        }

        this.maxContexts = maxContexts;
    }

    // endregion

    // region Selections

    /**
     * Holds a new selection of one of {@code eligibleProjectIds} for {@code invitation}.
     *
     * @param invitation         the exact link to dispatch once a project is chosen
     * @param eligibleProjectIds the projects the person may choose from, unique
     * @return the new selection's ID and expiry
     * @throws CapacityExceededException when the store already holds its maximum
     * @throws IllegalArgumentException  when a project ID is null or repeated
     */
    synchronized Creation create(String invitation, List<UUID> eligibleProjectIds) {
        Objects.requireNonNull(invitation, "invitation");
        var projects = uniqueProjects(eligibleProjectIds);
        var now = clock.instant();
        expire(now);
        if (contexts.size() >= maxContexts) {
            throw new CapacityExceededException();
        }

        UUID selectionId;
        do {
            selectionId = UUID.randomUUID();
        } while (contexts.containsKey(selectionId));

        var expiresAt = now.plus(ttl);
        contexts.put(selectionId, new Context(projects, invitation, expiresAt, State.PENDING));
        return new Creation(selectionId, expiresAt);
    }

    /**
     * Claims a selection for one project, at most once.
     *
     * @param selectionId                 the selection
     * @param selectedProjectId           the project the person chose
     * @param currentlyEligibleProjectIds the projects that are eligible now, which may have changed since creation
     * @return the invitation to dispatch, or why the claim is refused
     */
    synchronized Claim claim(UUID selectionId, UUID selectedProjectId, List<UUID> currentlyEligibleProjectIds) {
        Objects.requireNonNull(selectionId, "selection ID");
        Objects.requireNonNull(selectedProjectId, "selected project ID");
        var eligible = uniqueProjects(currentlyEligibleProjectIds);
        var context = contexts.get(selectionId);
        if (context == null) {
            return Claim.failure("SELECTION_UNKNOWN");
        }

        if (!clock.instant().isBefore(context.expiresAt())) {
            contexts.put(selectionId, context.ended(State.EXPIRED));
            return Claim.failure("SELECTION_EXPIRED");
        }

        if (context.state() == State.CONSUMED) {
            return Claim.failure("SELECTION_CONSUMED");
        }

        if (!context.eligibleProjectIds().contains(selectedProjectId)) {
            return Claim.failure("PROJECT_NOT_ELIGIBLE");
        }

        // A project that became unavailable still spends the selection, so a retry cannot reach another one
        contexts.put(selectionId, context.ended(State.CONSUMED));
        if (!eligible.contains(selectedProjectId)) {
            return Claim.failure("PROJECT_UNAVAILABLE");
        }

        return Claim.success(context.invitation(), selectedProjectId);
    }

    /**
     * Describes a pending selection without its invitation.
     *
     * @param selectionId the selection
     * @return the eligible projects and expiry, or why the selection is not pending
     */
    synchronized Description describe(UUID selectionId) {
        Objects.requireNonNull(selectionId, "selection ID");
        var context = contexts.get(selectionId);
        if (context == null) {
            return Description.failure("SELECTION_UNKNOWN");
        }

        if (!clock.instant().isBefore(context.expiresAt()) && context.state() == State.PENDING) {
            context = context.ended(State.EXPIRED);
            contexts.put(selectionId, context);
        }

        return switch (context.state()) {
            case PENDING -> Description.success(context.eligibleProjectIds(), context.expiresAt());
            case EXPIRED -> Description.failure("SELECTION_EXPIRED");
            case CONSUMED -> Description.failure("SELECTION_CONSUMED");
        };
    }

    /**
     * Expires pending selections that are past their time and forgets ended ones.
     */
    synchronized void expireStale() {
        expire(clock.instant());
    }

    // endregion

    // region Helpers

    /**
     * Copies a list of project IDs, refusing nulls and repeats.
     */
    private static List<UUID> uniqueProjects(List<UUID> projectIds) {
        Objects.requireNonNull(projectIds, "project IDs");
        if (projectIds.stream().anyMatch(Objects::isNull) || projectIds.stream().distinct().count() != projectIds.size()) {
            throw new IllegalArgumentException("project IDs must be unique and non-null, got " + projectIds);
        }

        return List.copyOf(projectIds);
    }

    /**
     * Marks pending selections past their expiry as expired, and forgets ended ones one {@link #ttl} after their expiry.
     */
    private void expire(Instant now) {
        contexts.replaceAll((id, context) -> !now.isBefore(context.expiresAt()) && context.state() == State.PENDING ? context.ended(State.EXPIRED) : context);
        contexts.values().removeIf(context -> context.state() != State.PENDING && !now.isBefore(context.expiresAt().plus(ttl)));
    }

    // endregion

    // region Types

    /**
     * Where a selection is in its one-shot life.
     */
    private enum State {
        /**
         * Waiting for the person's choice.
         */
        PENDING,
        /**
         * Not claimed in time.
         */
        EXPIRED,
        /**
         * Claimed, successfully or not.
         */
        CONSUMED
    }

    /**
     * One held selection.
     *
     * @param eligibleProjectIds the projects the person may choose from
     * @param invitation         the link to dispatch, or {@code null} once the selection ended
     * @param expiresAt          when the selection stops being claimable
     * @param state              where the selection is in its life
     */
    private record Context(List<UUID> eligibleProjectIds, String invitation, Instant expiresAt, State state) {

        /**
         * The same selection, ended, with its invitation dropped so it is held no longer than needed.
         */
        private Context ended(State endState) {
            return new Context(eligibleProjectIds, null, expiresAt, endState);
        }
    }

    /**
     * A selection just created.
     *
     * @param selectionId the selection's ID
     * @param expiresAt   when it stops being claimable
     */
    record Creation(UUID selectionId, Instant expiresAt) {

    }

    /**
     * The outcome of a claim.
     *
     * @param accepted          whether the claim succeeded
     * @param error             the refusal code, or {@code null} on success
     * @param invitation        the link to dispatch, or {@code null} on refusal
     * @param selectedProjectId the chosen project, or {@code null} on refusal
     */
    record Claim(boolean accepted, String error, String invitation, UUID selectedProjectId) {

        /**
         * A successful claim.
         */
        static Claim success(String invitation, UUID selectedProjectId) {
            return new Claim(true, null, invitation, selectedProjectId);
        }

        /**
         * A refused claim.
         */
        static Claim failure(String error) {
            return new Claim(false, error, null, null);
        }
    }

    /**
     * The outcome of describing a selection.
     *
     * @param available          whether the selection is pending
     * @param error              the refusal code, or {@code null} when pending
     * @param eligibleProjectIds the projects the person may choose from, empty when not pending
     * @param expiresAt          when the selection stops being claimable, or {@code null} when not pending
     */
    record Description(boolean available, String error, List<UUID> eligibleProjectIds, Instant expiresAt) {

        /**
         * A pending selection.
         */
        static Description success(List<UUID> eligibleProjectIds, Instant expiresAt) {
            return new Description(true, null, List.copyOf(eligibleProjectIds), expiresAt);
        }

        /**
         * A selection that is not pending.
         */
        static Description failure(String error) {
            return new Description(false, error, List.of(), null);
        }
    }

    /**
     * Thrown when the store already holds its maximum number of selections.
     */
    static final class CapacityExceededException extends RuntimeException {

        /**
         * Serialization version of this exception.
         */
        private static final long serialVersionUID = 1L;
    }

    // endregion
}
