package org.synesis.coordination.domain.capability;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import org.synesis.coordination.domain.identity.ImplementationRevision;
import org.synesis.coordination.domain.identity.NodeId;
import org.synesis.coordination.domain.integration.ImplementationEventPayload;
import org.synesis.coordination.domain.integration.ImplementationRevisionRecord;
import org.synesis.coordination.domain.integration.ValidationContextRecord;
import org.synesis.coordination.domain.collaboration.CollaborationCodec;
import org.synesis.coordination.domain.collaboration.LaneContinuation;
import org.synesis.coordination.domain.prediction.ApplyMode;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.exception.CoordinationNullException;
import org.synesis.coordination.exception.MissingReferenceException;

/**
 * Deterministic capability request projection over the shared event sequence.
 *
 * <p>Reconstructs capability request handles, contracts, lifecycle states,
 * owner assignments, pending actions, immutable implementation revisions, and active validation contexts strictly from
 * signed coordination
 * events.
 *
 * @since 1.0
 */
public final class CapabilityRequestProjection {

    // region Constants

    /**
     * Refusal of a verdict on a revision that is not the current one, or of a request not in a state to take it.
     */
    private static final String VALIDATION_STALE = "CAPABILITY_VALIDATION_STALE";

    /**
     * Refusal of a continuation that would make one actor both requester and owner of a request.
     */
    private static final String SELF_OWNERSHIP_FORBIDDEN = "CAPABILITY_CONTINUATION_SELF_OWNERSHIP_FORBIDDEN";

    // region Fields

    /**
     * Every request, by handle, in creation order.
     */
    private final Map<CapabilityRequestHandle, CapabilityRequestRecord> records = new LinkedHashMap<>();

    /**
     * Every published implementation revision, by request and revision.
     */
    private final Map<ImplementationRevisionKey, ImplementationRevisionRecord> implementations = new LinkedHashMap<>();

    /**
     * The newest implementation revision of each request.
     */
    private final Map<CapabilityRequestHandle, ImplementationRevision> latestRevision = new LinkedHashMap<>();

    /**
     * The validation under way for each request that has one.
     */
    private final Map<CapabilityRequestHandle, ValidationContextRecord> validationContexts = new LinkedHashMap<>();

    /**
     * Every lane continuation applied, in order. A request that arrives after its requester or owner was continued
     * follows them too, as it would have had it arrived first (designer item 18 case 4).
     */
    private final List<PredictionEvent> continuations = new ArrayList<>();
    /**
     * The published contract revision each request's contract came from, and the node that wrote it: of two revisions
     * written on computers apart, the higher number stands, and at one number the lower node's (designer item 18 case 3).
     */
    private final Map<CapabilityRequestHandle, PublishedRevision> publishedRevisions = new LinkedHashMap<>();

    /**
     * How this projection judges the events applied to it.
     */
    private final ApplyMode mode;

    /**
     * The local revision of the event being applied; a contract revision is named by it.
     */
    private long revision;

    // region Constructors

    /**
     * Creates an empty capability request projection.
     */
    public CapabilityRequestProjection() {
        mode = ApplyMode.REPLAY;
    }

    /**
     * Copy constructor for non-mutating validation.
     *
     * @param source source projection
     * @param mode   how the copy judges the event it is given
     */
    private CapabilityRequestProjection(CapabilityRequestProjection source, ApplyMode mode) {
        records.putAll(source.records);
        implementations.putAll(source.implementations);
        latestRevision.putAll(source.latestRevision);
        validationContexts.putAll(source.validationContexts);
        continuations.addAll(source.continuations);
        publishedRevisions.putAll(source.publishedRevisions);
        this.mode = mode;
    }

    // region Public methods

    /**
     * Applies one capability event to update this projection.
     *
     * @param event event to apply
     * @throws IOException when an event payload is malformed
     */
    public synchronized void apply(PredictionEvent event) throws IOException {
        apply(event, event.sequence());
    }

    /**
     * Applies an event at a local revision, its position in this computer's applied order (ADR-0098 step 4). The
     * revision, not the entry's sequence in its own log, is what the fences of this projection compare with.
     *
     * @param event    event to apply
     * @param revision the event's local revision
     * @throws IOException when the event is malformed or refused
     */
    public synchronized void apply(PredictionEvent event, long revision) throws IOException {
        CoordinationNullException.requireNonNull(event, "event");
        this.revision = revision;
        switch (event.type()) {
            case CAPABILITY_REQUEST_CREATED -> processCreated(event);
            case CAPABILITY_REQUEST_CONTRACT_REVISED -> processRevised(event);
            case CAPABILITY_REQUEST_ACCEPTED -> processAccepted(event);
            case CAPABILITY_REQUEST_SUPERSEDED -> processSuperseded(event);
            case CAPABILITY_IMPLEMENTATION_PUBLISHED -> processImplementationPublished(event);
            case CAPABILITY_VALIDATION_STARTED -> processValidationStarted(event);
            case CAPABILITY_IMPLEMENTATION_VALIDATED -> processValidated(event);
            case CAPABILITY_IMPLEMENTATION_REVISION_REQUIRED -> processRevisionRequired(event);
            case LANE_CONTINUATION_ACCEPTED -> processLaneContinuation(event);
            default -> {
            }
        }
    }

    /**
     * Validates one event without mutating this projection.
     *
     * @param event event to validate
     * @throws IOException when the event payload or state transition is invalid
     */
    public synchronized void validate(PredictionEvent event) throws IOException {
        validate(event, ApplyMode.CHECK);
    }

    /**
     * Applies an event to a copy of this projection, judged as {@code mode} says (ADR-0100, "Every rule an arriving
     * entry can reach"). Off this computer's own append, an entry naming a request or a revision not seen yet waits
     * for it, a superseded request absorbs what arrives after it, and a verdict or an acceptance on an older
     * revision than the one held is history with no effect.
     *
     * @param event event to validate
     * @param mode  how the event is judged
     * @throws IOException when the event payload or state transition is invalid
     */
    public synchronized void validate(PredictionEvent event, ApplyMode mode) throws IOException {
        validate(event, mode, event.sequence());
    }

    /**
     * Applies an event at a local revision to a copy of this projection, judged as {@code mode} says.
     *
     * @param event    event to validate
     * @param mode     how the event is judged
     * @param revision the local revision the event takes
     * @throws IOException when the event payload or state transition is invalid
     */
    public synchronized void validate(PredictionEvent event, ApplyMode mode, long revision) throws IOException {
        new CapabilityRequestProjection(this, mode).apply(event, revision);
    }

    /**
     * Looks up a capability request by public handle string.
     *
     * @param handleValue handle string (e.g. {@code req_...})
     * @return record when found
     */
    public synchronized Optional<CapabilityRequestRecord> findByHandle(String handleValue) {
        if (handleValue == null || handleValue.isBlank()) {
            return Optional.empty();
        }

        try {
            return findByHandle(CapabilityRequestHandle.parse(handleValue));
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    /**
     * Looks up a request by its validated capability-request identity.
     *
     * @param handle validated request identity
     * @return matching request when known
     */
    public synchronized Optional<CapabilityRequestRecord> findByHandle(CapabilityRequestHandle handle) {
        return Optional.ofNullable(records.get(CoordinationNullException.requireNonNull(handle, "handle")));
    }

    /**
     * Returns all capability requests for an owner node that require a validation revision response.
     *
     * @param ownerNodeId assigned owner node ID
     * @return list of records needing validation revision response
     */
    public synchronized List<CapabilityRequestRecord> findValidationRevisionForOwner(String ownerNodeId) {
        if (ownerNodeId == null) {
            return List.of();
        }

        return findValidationRevisionForOwner(new NodeId(ownerNodeId));
    }

    /**
     * Returns requests awaiting a validation revision for a typed owner node.
     *
     * @param ownerNodeId assigned owner node identity
     * @return immutable list of records needing validation revision response
     */
    public synchronized List<CapabilityRequestRecord> findValidationRevisionForOwner(NodeId ownerNodeId) {
        var owner = CoordinationNullException.requireNonNull(ownerNodeId, "owner node ID");
        var list = new ArrayList<CapabilityRequestRecord>();
        for (var rec : records.values()) {
            if (rec.ownerNodeIdentity().equals(owner) && rec.state() == CapabilityLifecycleState.IMPLEMENTING
                    && rec.reason() != null && !rec.reason().isBlank()) {
                list.add(rec);
            }
        }
        return List.copyOf(list);
    }

    /**
     * Returns all active or actionable capability requests for a requester node.
     *
     * @param requesterNodeId requester node ID
     * @return list of active requests for requester
     */
    public synchronized List<CapabilityRequestRecord> findPendingForRequester(String requesterNodeId) {
        if (requesterNodeId == null) {
            return List.of();
        }

        return findPendingForRequester(new NodeId(requesterNodeId));
    }

    /**
     * Returns active or actionable requests for a typed requester node.
     *
     * @param requesterNodeId requester node identity
     * @return immutable list of active requests
     */
    public synchronized List<CapabilityRequestRecord> findPendingForRequester(NodeId requesterNodeId) {
        var requester = CoordinationNullException.requireNonNull(requesterNodeId, "requester node ID");
        var list = new ArrayList<CapabilityRequestRecord>();
        for (var rec : records.values()) {
            if (rec.requesterNodeIdentity().equals(requester)) {
                if (rec.state().isActionableForRequester()) {
                    list.add(rec);
                }
            }
        }
        return List.copyOf(list);
    }

    /**
     * Returns all capability requests created by a requester node, regardless of state.
     *
     * @param requesterNodeId requester node ID
     * @return list of all capability requests for requester
     */
    public synchronized List<CapabilityRequestRecord> findAllForRequester(String requesterNodeId) {
        if (requesterNodeId == null) {
            return List.of();
        }

        return findAllForRequester(new NodeId(requesterNodeId));
    }

    /**
     * Returns all capability requests created by a typed requester node.
     *
     * @param requesterNodeId requester node identity
     * @return immutable list of all matching requests
     */
    public synchronized List<CapabilityRequestRecord> findAllForRequester(NodeId requesterNodeId) {
        var requester = CoordinationNullException.requireNonNull(requesterNodeId, "requester node ID");
        var list = new ArrayList<CapabilityRequestRecord>();
        for (var rec : records.values()) {
            if (rec.requesterNodeIdentity().equals(requester)) {
                list.add(rec);
            }
        }
        return List.copyOf(list);
    }

    /**
     * Returns the latest implementation revision record for a given handle, if any.
     *
     * @param handleValue public request handle string
     * @return latest revision record when found
     */
    public synchronized Optional<ImplementationRevisionRecord> findLatestImplementation(String handleValue) {
        if (handleValue == null || handleValue.isBlank()) {
            return Optional.empty();
        }

        try {
            return findLatestImplementation(CapabilityRequestHandle.parse(handleValue));
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    /**
     * Returns the current implementation revision for a typed request handle.
     *
     * @param handle validated request identity
     * @return current implementation revision when present
     */
    public synchronized Optional<ImplementationRevisionRecord> findLatestImplementation(CapabilityRequestHandle handle) {
        var identity = CoordinationNullException.requireNonNull(handle, "handle");
        var revision = latestRevision.get(identity);
        return revision == null ? Optional.empty()
                : Optional.ofNullable(implementations.get(new ImplementationRevisionKey(identity, revision)));
    }

    /**
     * Returns a specific implementation revision record, if any.
     *
     * @param handleValue    public request handle string
     * @param revisionNumber revision number to look up
     * @return revision record when found
     */
    public synchronized Optional<ImplementationRevisionRecord> findImplementation(String handleValue,
            int revisionNumber) {
        if (handleValue == null || handleValue.isBlank()) {
            return Optional.empty();
        }

        if (revisionNumber < 1) {
            return Optional.empty();
        }

        try {
            return findImplementation(CapabilityRequestHandle.parse(handleValue), revisionNumber);
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    /**
     * Returns one implementation revision by typed request handle and revision number.
     *
     * @param handle         validated request identity
     * @param revisionNumber one-based implementation revision number
     * @return revision record when found
     */
    public synchronized Optional<ImplementationRevisionRecord> findImplementation(CapabilityRequestHandle handle,
            int revisionNumber) {
        if (revisionNumber < 1) {
            return Optional.empty();
        }

        return findImplementation(handle, new ImplementationRevision(revisionNumber));
    }

    /**
     * Returns one implementation revision by typed request handle and revision identity.
     *
     * @param handle   request handle
     * @param revision implementation revision
     * @return revision record when found
     */
    public synchronized Optional<ImplementationRevisionRecord> findImplementation(CapabilityRequestHandle handle,
            ImplementationRevision revision) {
        return Optional.ofNullable(implementations.get(new ImplementationRevisionKey(CoordinationNullException.requireNonNull(
                handle,
                "handle"), CoordinationNullException.requireNonNull(revision, "implementation revision"))));
    }

    /**
     * Returns the active validation context for a given handle, if any.
     *
     * @param handleValue public request handle string
     * @return active validation context when found
     */
    public synchronized Optional<ValidationContextRecord> findValidationContext(String handleValue) {
        if (handleValue == null || handleValue.isBlank()) {
            return Optional.empty();
        }

        try {
            return findValidationContext(CapabilityRequestHandle.parse(handleValue));
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    /**
     * Returns the active validation context for a typed request handle.
     *
     * @param handle validated request identity
     * @return validation context when active
     */
    public synchronized Optional<ValidationContextRecord> findValidationContext(CapabilityRequestHandle handle) {
        return Optional.ofNullable(validationContexts.get(CoordinationNullException.requireNonNull(handle, "handle")));
    }

    /**
     * Returns all active validation contexts; used by diagnostics to discover abandoned worktrees.
     *
     * @return immutable map of handleKey to validation context
     */
    public synchronized Map<String, ValidationContextRecord> allValidationContexts() {
        var snapshot = new LinkedHashMap<String, ValidationContextRecord>();
        validationContexts.forEach((handle, context) -> snapshot.put(handle.value(), context));
        return Map.copyOf(snapshot);
    }

    /**
     * Returns a stable snapshot of all capability request records.
     *
     * @return immutable map of handle to record
     */
    public synchronized Map<String, CapabilityRequestRecord> records() {
        var snapshot = new LinkedHashMap<String, CapabilityRequestRecord>();
        records.forEach((handle, record) -> snapshot.put(handle.value(), record));
        return Map.copyOf(snapshot);
    }

    /**
     * Returns all capability requests keyed by typed request handle.
     *
     * @return immutable typed record map
     */
    public synchronized Map<CapabilityRequestHandle, CapabilityRequestRecord> recordsByHandle() {
        return Map.copyOf(records);
    }

    // region Applying events

    /**
     * Applies the created event to this projection.
     *
     * @param event event to apply
     * @throws IOException when payload validation or durable I/O fails
     */
    private void processCreated(PredictionEvent event) throws IOException {
        var payload = CapabilityRequestPayload.decode(event.payload());
        var handleKey = payload.handle();
        if (records.containsKey(handleKey)) {
            throw new CoordinationException("DUPLICATE_CAPABILITY_REQUEST_HANDLE");
        }

        var rec = new CapabilityRequestRecord(payload.handle(),
                payload.capability(),
                payload.requesterNodeId(),
                payload.requesterSupervisorId(),
                payload.requesterWorkerId(),
                payload.ownerNodeId(),
                payload.ownerSupervisorId(),
                payload.ownerWorkerId(),
                payload.authorityLineageId(),
                payload.contract(),
                payload.state(),
                payload.reason(),
                event.createdAtEpochMillis(),
                event.createdAtEpochMillis(),
                revision);
        records.put(handleKey, rec);
        for (var continuation : continuations) {
            continueRequest(handleKey, CollaborationCodec.decodeContinuation(continuation.payload()), continuation.createdAtEpochMillis());
        }
    }

    /**
     * Applies the revised event to this projection.
     *
     * @param event event to apply
     * @throws IOException when payload validation or durable I/O fails
     */
    private void processRevised(PredictionEvent event) throws IOException {
        var payload = CapabilityRequestPayload.decode(event.payload());
        // The owner's contract can be revised while a consumer is bound to it in any live state
        // (ADR-0092): the binding then waits to be made again, and what was being validated or
        // had been validated under the earlier revision no longer counts.
        var current = requireRequest(payload,
                CapabilityLifecycleState::bindsLanes,
                "TERMINAL_CAPABILITY_REQUEST_CANNOT_BE_REVISED");
        if (current == null) {
            return;
        }

        if (!payload.state().isUnderNegotiation()) {
            throw new CoordinationException("INVALID_CAPABILITY_CONTRACT_REVISION_STATE");
        }

        if (payload.publishedContractRevision() > 0) {
            var incoming = new PublishedRevision(payload.publishedContractRevision(), event.actorNodeId());
            var standing = publishedRevisions.get(payload.handle());
            if (standing != null && !incoming.supersedes(standing)) {
                return;
            }

            publishedRevisions.put(payload.handle(), incoming);
        }
        validationContexts.remove(payload.handle());
        records.put(payload.handle(),
                current.withUpdate(payload.state(),
                        payload.contract(),
                        payload.reason(),
                        event.createdAtEpochMillis(),
                        revision));
    }

    /**
     * Applies the accepted event to this projection.
     *
     * @param event event to apply
     * @throws IOException when payload validation or durable I/O fails
     */
    private void processAccepted(PredictionEvent event) throws IOException {
        var payload = CapabilityRequestPayload.decode(event.payload());
        var current = requireRequest(payload,
                CapabilityLifecycleState::isUnderNegotiation,
                "STALE_CAPABILITY_REQUEST_ACCEPTANCE");
        if (current == null) {
            return;
        }

        if (!current.contract().isEquivalent(payload.contract())) {
            if (!mode.checking()) {
                // The owner revised the contract while the requester accepted the one before (ADR-0100 row 10):
                // the revision stands and the acceptance of the older one has no effect, in either order.
                return;
            }

            throw new CoordinationException("CAPABILITY_CONTRACT_REVISION_MISMATCH");
        }

        records.put(payload.handle(),
                current.withUpdate(CapabilityLifecycleState.ACCEPTED,
                        payload.contract(),
                        null,
                        event.createdAtEpochMillis()));
    }

    /**
     * Applies the superseded event to this projection.
     *
     * @param event event to apply
     * @throws IOException when payload validation or durable I/O fails
     */
    private void processSuperseded(PredictionEvent event) throws IOException {
        var payload = CapabilityRequestPayload.decode(event.payload());
        var current = requireRequest(payload, state -> true, null);
        // A binding can be closed while its consumer is validating: the consumer's lane was
        // cancelled, or the owner's lane ended. The validation ends with it. Left standing it
        // counted as running for good, and no lane of the project could finish again.
        validationContexts.remove(payload.handle());
        records.put(payload.handle(),
                current.withUpdate(CapabilityLifecycleState.SUPERSEDED,
                        null,
                        payload.reason(),
                        event.createdAtEpochMillis()));
    }

    /**
     * Applies the implementation published event to this projection.
     *
     * @param event event to apply
     * @throws IOException when payload validation or durable I/O fails
     */
    private void processImplementationPublished(PredictionEvent event) throws IOException {
        var payload = ImplementationEventPayload.decode(event.payload());
        var handleKey = payload.handle();
        var current = requireRecord(handleKey);
        if (!current.authorityLineageIdentity().equals(payload.authorityLineageIdentity())) {
            throw new CoordinationException("CAPABILITY_LINEAGE_MISMATCH");
        }

        var latest = latestRevision.get(handleKey);
        int expectedRevision = latest == null ? 1 : latest.value() + 1;
        if (!mode.checking()) {
            if (current.state() == CapabilityLifecycleState.SUPERSEDED || payload.revisionNumber() < expectedRevision) {
                // Ended, or a revision this computer already holds: the first one applied here stays.
                return;
            }

            if (payload.revisionNumber() > expectedRevision || (!current.state().hasAcceptedContract()
                    && !current.state().acceptsImplementation())) {
                // The acceptance, or an earlier revision, is in a log that has not arrived.
                throw new MissingReferenceException("CAPABILITY_REQUEST_NOT_ACCEPTED");
            }
        } else if (!current.state().acceptsImplementation()) {
            // An owner that revised its files publishes again to a request it had already published
            // to, and the requester validates the new commit (ADR-0089). The same commit again would
            // only discard a validation, so it is refused.
            ImplementationRevisionRecord published = latest == null ? null : implementations.get(new ImplementationRevisionKey(handleKey, latest));
            if (!current.state().hasAcceptedContract() || published == null || published.commitSha().equals(payload.commitSha())) {
                throw new CoordinationException("CAPABILITY_REQUEST_NOT_ACCEPTED");
            }
        }
        if (!current.state().acceptsImplementation()) {
            validationContexts.remove(handleKey);
        }
        if (payload.revisionNumber() != expectedRevision) {
            throw new CoordinationException("CAPABILITY_IMPLEMENTATION_REVISION_STALE");
        }

        // Transition to IMPLEMENTATION_AVAILABLE
        var updated = current.withUpdate(CapabilityLifecycleState.IMPLEMENTATION_AVAILABLE,
                null,
                null,
                event.createdAtEpochMillis());
        records.put(handleKey, updated);

        var revision = payload.revisionIdentity();
        var revKey = new ImplementationRevisionKey(handleKey, revision);
        // Idempotency is valid only for the same immutable publisher lineage
        // and commit.  A stale or unrelated publisher must never overwrite a
        // revision number that has already become authoritative.
        var existing = implementations.get(revKey);
        if (existing != null && (!existing.authorityLineageIdentity().equals(payload.authorityLineageIdentity())
                || !existing.commitSha().equals(payload.commitSha()))) {
            throw new CoordinationException("CAPABILITY_PUBLISHER_STALE");
        }

        if (existing == null) {
            implementations.put(revKey,
                    new ImplementationRevisionRecord(payload.handle(),
                            payload.authorityLineageId(),
                            revision.value(),
                            payload.baseCommit(),
                            payload.commitSha(),
                            payload.changedPaths(),
                            payload.summary(),
                            event.createdAtEpochMillis()));
        }
        latestRevision.put(handleKey, revision);
    }

    /**
     * Applies the validation started event to this projection.
     *
     * @param event event to apply
     * @throws IOException when payload validation or durable I/O fails
     */
    private void processValidationStarted(PredictionEvent event) throws IOException {
        var payload = ImplementationEventPayload.decode(event.payload());
        var handleKey = payload.handle();
        var current = requireRecord(handleKey);
        if (!requireCurrentImplementation(current, payload, CapabilityLifecycleState.IMPLEMENTATION_AVAILABLE, CapabilityLifecycleState.VALIDATING)) {
            return;
        }

        var updated = current.withUpdate(CapabilityLifecycleState.VALIDATING,
                null,
                null,
                event.createdAtEpochMillis());
        records.put(handleKey, updated);
        // Store the validation context including worktree path for restart recovery
        if (!payload.worktreePath().isBlank()) {
            validationContexts.put(handleKey,
                    new ValidationContextRecord(payload.handle(),
                            payload.revisionNumber(),
                            payload.worktreePath(),
                            payload.requesterSessionId(),
                            event.createdAtEpochMillis()));
        }
    }

    /**
     * Applies the validated event to this projection.
     *
     * @param event event to apply
     * @throws IOException when payload validation or durable I/O fails
     */
    private void processValidated(PredictionEvent event) throws IOException {
        var payload = ImplementationEventPayload.decode(event.payload());
        var handleKey = payload.handle();
        var current = requireRecord(handleKey);
        if (!requireCurrentImplementation(current, payload, CapabilityLifecycleState.VALIDATING)) {
            return;
        }

        var updated = current.withUpdate(CapabilityLifecycleState.VALIDATED,
                null,
                null,
                event.createdAtEpochMillis());
        records.put(handleKey, updated);
        validationContexts.remove(handleKey);
    }

    /**
     * Applies the revision required event to this projection.
     *
     * @param event event to apply
     * @throws IOException when payload validation or durable I/O fails
     */
    private void processRevisionRequired(PredictionEvent event) throws IOException {
        var payload = ImplementationEventPayload.decode(event.payload());
        var handleKey = payload.handle();
        var current = requireRecord(handleKey);
        if (!requireCurrentImplementation(current, payload, CapabilityLifecycleState.VALIDATING)) {
            return;
        }

        String reason =
                payload.validationReason().isBlank() ? "Revision required by requester" : payload.validationReason();
        var updated = current.withUpdate(CapabilityLifecycleState.IMPLEMENTING,
                null,
                reason,
                event.createdAtEpochMillis());
        records.put(handleKey, updated);
        validationContexts.remove(handleKey);
    }

    // region Checks

    /**
     * Finds the request an event names.
     *
     * @param handle the request's handle
     * @return the request
     * @throws MissingReferenceException {@code CAPABILITY_REQUEST_NOT_FOUND} when it has not been created here
     */
    private CapabilityRequestRecord requireRecord(CapabilityRequestHandle handle) throws IOException {
        var current = records.get(handle);
        if (current == null) {
            throw new MissingReferenceException("CAPABILITY_REQUEST_NOT_FOUND");
        }

        return current;
    }

    /**
     * Looks up the request a contract event names, fences its contract revision, then requires its state to be
     * one the event may leave; the checks run in this order because it decides which error a caller sees. The
     * fence and the state are the writer's to judge: off this computer's own append, a request no longer in a
     * state the event may leave returns {@code null}, and the event has no effect.
     *
     * @param payload     the event's payload
     * @param allowedFrom the states the event may leave
     * @param staleCode   the refusal when the request is in another state
     * @return the request, or null when an event from elsewhere has no effect
     * @throws IOException when the request is unknown, or this computer's event is stale
     */
    private CapabilityRequestRecord requireRequest(CapabilityRequestPayload payload,
            Predicate<CapabilityLifecycleState> allowedFrom,
            String staleCode) throws IOException {
        var current = requireRecord(payload.handle());
        if (!mode.checking()) {
            return allowedFrom.test(current.state()) ? current : null;
        }

        requireExpectedContractRevision(current, payload);
        if (!allowedFrom.test(current.state())) {
            throw new CoordinationException(staleCode);
        }

        return current;
    }

    /**
     * Requires a response to answer the request's current contract revision.
     *
     * @param current the request
     * @param payload the response
     * @throws IOException {@code CAPABILITY_CONTRACT_REVISION_STALE} when it answers another revision
     */
    private static void requireExpectedContractRevision(CapabilityRequestRecord current,
            CapabilityRequestPayload payload) throws IOException {
        if (payload.expectedContractRevision() != current.contractRevision()) {
            throw new CoordinationException("CAPABILITY_CONTRACT_REVISION_STALE");
        }
    }

    /**
     * Requires a verdict to name the request's current implementation revision, under its authority lineage and
     * commit, while the request is in a state to take it.
     *
     * @param current       the request
     * @param payload       the verdict
     * @param allowedStates the states the verdict may be given in
     * @return true when the verdict takes effect; false for an arriving verdict that is history
     * @throws IOException {@code CAPABILITY_VALIDATION_STALE} when this computer's verdict is stale, or an arriving
     *                     one names a revision that has not arrived
     */
    private boolean requireCurrentImplementation(CapabilityRequestRecord current,
            ImplementationEventPayload payload,
            CapabilityLifecycleState... allowedStates) throws IOException {
        var stateAllowed = Arrays.asList(allowedStates).contains(current.state());
        var latest = latestRevision.get(current.handle());
        var implementation = latest == null ? null : implementations.get(new ImplementationRevisionKey(current.handle(), latest));
        if (!mode.checking()) {
            if (latest == null || latest.value() < payload.revisionNumber()) {
                // The owner's publication of the revision this verdict names has not arrived
                throw new MissingReferenceException(VALIDATION_STALE);
            }

            // A verdict on an older revision, or on a request that ended, is history (ADR-0100 row 10)
            return stateAllowed && latest.value() == payload.revisionNumber();
        }

        if (!stateAllowed || latest == null || implementation == null || latest.value() != payload.revisionNumber()
                || !current.authorityLineageId().equals(payload.authorityLineageId())
                || !implementation.authorityLineageId().equals(payload.authorityLineageId())
                || !implementation.commitSha().equals(payload.commitSha())) {
            throw new CoordinationException(VALIDATION_STALE);
        }

        return true;
    }

    // region Lane continuation

    /**
     * Transfers actionable capability actors as part of the signed lane continuation event, and keeps the event for
     * requests created after it. The payload is decoded once, not once per request.
     *
     * @param event the {@code LANE_CONTINUATION_ACCEPTED} event
     * @throws IOException when the payload is malformed or a transfer would make one actor both parties
     */
    private void processLaneContinuation(PredictionEvent event) throws IOException {
        var continuation = CollaborationCodec.decodeContinuation(event.payload());
        for (var handle : List.copyOf(records.keySet())) {
            continueRequest(handle, continuation, event.createdAtEpochMillis());
        }
        continuations.add(event);
    }

    /**
     * Moves one request's requester or owner to its successor when the continuation names it.
     *
     * @param handle       the request
     * @param continuation the continuation
     * @param createdAt    the continuation event's timestamp, which an interrupted validation is updated at
     * @throws IOException when the transfer would make one actor both parties
     */
    private void continueRequest(CapabilityRequestHandle handle, LaneContinuation continuation, long createdAt) throws IOException {
        var source = continuation.sourceActorScope();
        var successor = continuation.targetActorScope();
        if (source == null || successor == null) {
            return;
        }

        var current = records.get(handle);
        // A request its owner superseded by finishing binds nobody, yet the requester's
        // successor is the one who has to learn that the owner went ahead and what it last
        // proposed. Left with the predecessor, the successor would see a dependency it
        // apparently never requested and no explanation. The owner's side is over.
        var informsRequester = current.ownerFinishedWithoutAnswer() && current.matchesRequester(source);
        if (!current.state().bindsLanes() && !informsRequester) {
            return;
        }

        var requester = current.matchesRequester(source);
        var owner = !informsRequester && current.matchesOwner(source);
        if (!requester && !owner) {
            return;
        }

        if (requester && owner) {
            throw new CoordinationException(SELF_OWNERSHIP_FORBIDDEN);
        }

        var updated = requester ? current.withRequesterActor(successor) : current.withOwnerActor(successor);
        if (updated.matchesRequester(successor) && updated.matchesOwner(successor)) {
            throw new CoordinationException(SELF_OWNERSHIP_FORBIDDEN);
        }

        if (requester && current.state() == CapabilityLifecycleState.VALIDATING) {
            // A validation workspace belongs to the predecessor session. Keep the exact
            // implementation revision, but require the successor to inspect it again.
            updated = updated.withUpdate(CapabilityLifecycleState.IMPLEMENTATION_AVAILABLE, null, null, createdAt);
            validationContexts.remove(current.handle());
        }
        records.put(handle, updated);
    }

    // region Nested types

    /**
     * A published contract revision and the node whose entry carried it to this request.
     *
     * @param number the published revision
     * @param node   the node whose entry carried it
     */
    private record PublishedRevision(long number, String node) {

        /**
         * Tells whether this revision stands over another: the higher number, and at one number the lower node.
         *
         * @param standing the revision that stands now
         * @return true when this one replaces it
         */
        boolean supersedes(PublishedRevision standing) {
            return number > standing.number || number == standing.number && node.compareTo(standing.node) < 0;
        }
    }

    /**
     * Distinguishes one immutable implementation revision from every other revision.
     *
     * @param handle   the request
     * @param revision the implementation revision
     */
    private record ImplementationRevisionKey(CapabilityRequestHandle handle, ImplementationRevision revision) {
    }
}
