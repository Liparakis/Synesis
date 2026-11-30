package org.synesis.coordination.domain.contract;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.prediction.ApplyMode;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.exception.MissingReferenceException;
import org.synesis.coordination.exception.CoordinationNullException;

/**
 * Deterministic replay projection of the public contracts, the consumers bound to them, and the
 * change requests against them (ADR-0092).
 *
 * <p>Who may publish is decided by the service that appends, under the project append lock,
 * against the claims of that moment: a projection does not see claims. What can be judged from
 * the contracts alone is refused here as well, on append and on replay: a revision from another
 * lineage than the owner's, a revision number that does not follow, a second active contract
 * over a covered file, and a binding to a revision that is not the current one.</p>
 */
public final class ContractProjection {

    // region Constants

    /**
     * Refusal of a revision or binding that does not follow the current revision.
     */
    private static final String REVISION_STALE = "CONTRACT_REVISION_STALE";

    /**
     * Refusal of an answer to a change request that is not open.
     */
    private static final String REQUEST_NOT_OPEN = "CONTRACT_CHANGE_REQUEST_NOT_OPEN";

    // region Fields

    /**
     * Every contract at its current revision, by contract ID, in publication order.
     */
    private final Map<UUID, ContractRecord> contracts = new LinkedHashMap<>();

    /**
     * Every consumer binding, by the handle of its request record.
     */
    private final Map<String, ContractBinding> bindings = new LinkedHashMap<>();

    /**
     * Every change request, by its ID, in filing order.
     */
    private final Map<UUID, ContractChangeRequest> changeRequests = new LinkedHashMap<>();

    /**
     * The node that published each contract's current revision; it decides between two publications of one number.
     */
    private final Map<UUID, String> publishers = new LinkedHashMap<>();

    /**
     * How this projection judges the events applied to it.
     */
    private final ApplyMode mode;

    // region Constructors

    /**
     * Creates an empty replay projection.
     */
    public ContractProjection() {
        mode = ApplyMode.REPLAY;
    }

    /**
     * Copies a projection to judge one event on.
     *
     * @param source the projection to copy
     * @param mode   how the copy judges events
     */
    private ContractProjection(ContractProjection source, ApplyMode mode) {
        contracts.putAll(source.contracts);
        bindings.putAll(source.bindings);
        changeRequests.putAll(source.changeRequests);
        publishers.putAll(source.publishers);
        this.mode = mode;
    }

    // region Public methods

    /**
     * Applies a contract event.
     *
     * @param event signed event
     * @throws IOException if the event violates contract invariants
     */
    public synchronized void apply(PredictionEvent event) throws IOException {
        CoordinationNullException.requireNonNull(event, "event");
        switch (event.type()) {
            case CONTRACT_PUBLISHED -> publish(ContractCodec.decodePublished(event.payload()), event.actorNodeId());
            case CONTRACT_DEPENDENCY_BOUND -> bind(ContractCodec.decodeBound(event.payload()));
            case CONTRACT_CHANGE_REQUESTED -> requestChange(ContractCodec.decodeChangeRequested(event.payload()));
            case CONTRACT_CHANGE_ANSWERED -> answerChange(ContractCodec.decodeChangeAnswered(event.payload()));
            case CONTRACT_LANE_ENDED -> endLane(ContractCodec.decodeLaneEnded(event.payload()));
            default -> {
            }
        }
    }

    /**
     * Validates a contract event without mutating this projection.
     *
     * @param event signed event
     * @throws IOException if the event violates contract invariants
     */
    public synchronized void validate(PredictionEvent event) throws IOException {
        validate(event, ApplyMode.CHECK);
    }

    /**
     * Applies an event to a copy of this projection, judged as {@code mode} says (ADR-0100, "Every rule an arriving
     * entry can reach").
     *
     * @param event signed event
     * @param mode  how the event is judged
     * @throws IOException if the event violates contract invariants, or names a contract or request not seen yet
     */
    public synchronized void validate(PredictionEvent event, ApplyMode mode) throws IOException {
        new ContractProjection(this, mode).apply(event);
    }

    /**
     * Returns every contract at its current revision, oldest first.
     *
     * @return immutable contract snapshot
     */
    public synchronized List<ContractRecord> contracts() {
        return List.copyOf(contracts.values());
    }

    /**
     * Finds one contract.
     *
     * @param contractId contract identifier
     * @return the contract at its current revision, or empty
     */
    public synchronized Optional<ContractRecord> contract(UUID contractId) {
        return Optional.ofNullable(contracts.get(contractId));
    }

    /**
     * Finds the contract that can still be revised and covers a file. At most one does.
     *
     * @param path file or subtree
     * @return the active contract covering it, or empty
     */
    public synchronized Optional<ContractRecord> activeCovering(ResourceSelector path) {
        return contracts.values().stream().filter(contract -> contract.state() == ContractRecord.State.ACTIVE && contract.covers(path)).findFirst();
    }

    /**
     * Finds the contract over a file whose owner's lane finished with its work integrated. The
     * text stays readable, and a consumer that arrives late still learns what the file was built
     * to. A contract withdrawn because its owner ended with nothing integrated is not one.
     *
     * @param path file or subtree
     * @return the most recently published frozen contract covering it, or empty
     */
    public synchronized Optional<ContractRecord> frozenCovering(ResourceSelector path) {
        return contracts.values().stream().filter(contract -> contract.state() == ContractRecord.State.FROZEN && contract.covers(path)).reduce((earlier, later) -> later);
    }

    /**
     * Returns the contracts a lineage owns.
     *
     * @param lineageId authority lineage
     * @return its contracts, oldest first
     */
    public synchronized List<ContractRecord> ownedBy(UUID lineageId) {
        return contracts.values().stream().filter(contract -> contract.ownerLineageId().equals(lineageId)).toList();
    }

    /**
     * Finds what a consumer's request record is bound to.
     *
     * @param handle handle of the request record
     * @return its binding, or empty when the record is not a binding
     */
    public synchronized Optional<ContractBinding> binding(String handle) {
        return Optional.ofNullable(bindings.get(handle));
    }

    /**
     * Returns the bindings to one contract, at whatever revision each was last made.
     *
     * @param contractId contract identifier
     * @return its bindings, oldest first
     */
    public synchronized List<ContractBinding> bindings(UUID contractId) {
        return bindings.values().stream().filter(binding -> binding.contractId().equals(contractId)).toList();
    }

    /**
     * Returns the change requests a lineage has not answered.
     *
     * @param ownerLineageId authority lineage of the lane that claims the files
     * @return its open change requests, oldest first
     */
    public synchronized List<ContractChangeRequest> openChangeRequestsFor(UUID ownerLineageId) {
        return changeRequests.values().stream().filter(request -> request.state() == ContractChangeRequest.State.OPEN && request.ownerLineageId().equals(ownerLineageId)).toList();
    }

    /**
     * Returns the change requests a lineage filed, in every state.
     *
     * @param filerLineageId authority lineage of the consumer's lane
     * @return its change requests, oldest first
     */
    public synchronized List<ContractChangeRequest> changeRequestsFiledBy(UUID filerLineageId) {
        return changeRequests.values().stream().filter(request -> request.filerLineageId().equals(filerLineageId)).toList();
    }

    /**
     * Returns every change request, in every state, oldest first. They are as public as the
     * contracts they are about.
     *
     * @return immutable change request snapshot
     */
    public synchronized List<ContractChangeRequest> changeRequests() {
        return List.copyOf(changeRequests.values());
    }

    /**
     * Finds one change request.
     *
     * @param id change request identifier
     * @return the request, or empty
     */
    public synchronized Optional<ContractChangeRequest> changeRequest(UUID id) {
        return Optional.ofNullable(changeRequests.get(id));
    }

    // region Applying events

    /**
     * Applies the publication of a revision.
     *
     * @param published the revision
     * @param publisher the node that published it
     * @throws IOException when this computer's own revision breaks a rule, or an arriving one follows a revision
     *                     that has not arrived
     */
    private void publish(ContractRecord published, String publisher) throws IOException {
        var prior = contracts.get(published.contractId());
        var expected = prior == null ? 1 : prior.revision() + 1;
        if (!mode.checking() && published.revision() > expected) {
            // An earlier revision, written by the lane this one continues, has not arrived
            throw new MissingReferenceException(REVISION_STALE);
        }

        if (mode.checking() && published.revision() != expected) {
            throw new CoordinationException(REVISION_STALE);
        }

        if (prior != null && !prior.ownerLineageId().equals(published.ownerLineageId())) {
            throw new CoordinationException("CONTRACT_OWNED_BY_ANOTHER_LANE");
        }

        if (prior != null && prior.state() != ContractRecord.State.ACTIVE) {
            if (mode.checking()) {
                throw new CoordinationException("CONTRACT_FROZEN");
            }

            // The lane ended before this revision arrived: an ended contract stays as it ended
            return;
        }

        if (published.revision() < expected) {
            // Two revisions of one number, from a lane and its successor on computers apart: the lower node's stands, in
            // either order (designer item 18 case 3). An older number, or a tie once a later revision is built, changes
            // nothing.
            var lowerTie = prior != null && published.revision() == prior.revision() && publisher.compareTo(publishers.getOrDefault(published.contractId(), publisher)) < 0;
            if (!lowerTie) {
                return;
            }
        }

        var covered = contracts.values().stream()
                .anyMatch(other -> !other.contractId().equals(published.contractId()) && other.state() == ContractRecord.State.ACTIVE && published.paths().stream().anyMatch(other::covers));
        if (covered && mode.checking()) {
            throw new CoordinationException("CONTRACT_PATH_ALREADY_COVERED");
        }

        contracts.put(published.contractId(), published);
        publishers.put(published.contractId(), publisher);
    }

    /**
     * Applies a consumer's binding to a revision.
     *
     * @param binding the binding
     * @throws IOException when this computer's binding is not to the current active revision, or an arriving one
     *                     names a revision that has not arrived
     */
    private void bind(ContractBinding binding) throws IOException {
        var contract = contracts.get(binding.contractId());
        if (!mode.checking() && (contract == null || contract.revision() < binding.revision())) {
            throw new MissingReferenceException(REVISION_STALE);
        }

        if (mode.checking() && (contract == null || contract.state() != ContractRecord.State.ACTIVE
                || contract.revision() != binding.revision())) {
            throw new CoordinationException(REVISION_STALE);
        }

        bindings.put(binding.handle(), binding);
    }

    /**
     * Applies the filing of a change request.
     *
     * @param request the open request
     * @throws IOException when a request with its ID exists
     */
    private void requestChange(ContractChangeRequest request) throws IOException {
        if (changeRequests.containsKey(request.id())) {
            throw new CoordinationException("CONTRACT_CHANGE_REQUEST_EXISTS");
        }

        changeRequests.put(request.id(), request);
    }

    /**
     * Applies the owner's answer to a change request.
     *
     * @param answer the answer
     * @throws IOException when the request is not open, an acceptance names no covering revision, or a decline
     *                     gives no reason
     */
    private void answerChange(ContractCodec.ChangeAnswer answer) throws IOException {
        var request = changeRequests.get(answer.id());
        if (request == null && !mode.checking()) {
            throw new MissingReferenceException(REQUEST_NOT_OPEN);
        }

        if (request == null || request.state() != ContractChangeRequest.State.OPEN) {
            if (mode.checking()) {
                throw new CoordinationException(REQUEST_NOT_OPEN);
            }

            // Ended by a lane's end that arrived first: the first ending applied here stays
            return;
        }

        switch (answer.answer()) {
            case ACCEPTED -> {
                // Accepted means a revision covers it, and that revision has to exist
                var covers = contracts.values().stream()
                        .anyMatch(contract -> contract.ownerLineageId().equals(request.ownerLineageId()) && contract.covers(request.path())
                                && (mode.checking() ? contract.revision() == answer.revision() : contract.revision() >= answer.revision()));
                if (!covers) {
                    throw mode.checking() ? new CoordinationException(REVISION_STALE) : new MissingReferenceException(REVISION_STALE);
                }
            }
            case DECLINED -> {
                if (answer.reason().isBlank()) {
                    throw new CoordinationException("CONTRACT_CHANGE_DECLINED_WITHOUT_REASON");
                }
            }
            default -> throw new CoordinationException("CONTRACT_CHANGE_ANSWER_INVALID");
        }
        changeRequests.put(request.id(), request.answered(answer.answer(), answer.revision(), answer.reason()));
    }

    /**
     * Ends everything a lane held here: its contracts are frozen when its work was integrated
     * and withdrawn when it was not, the change requests waiting for it are declined, and the
     * change requests it filed are withdrawn. Applying it twice changes nothing, so a release and
     * a cancellation need not know of each other.
     *
     * @param ended the end of the lane
     */
    private void endLane(ContractCodec.LaneEnded ended) {
        var lineageId = ended.lineageId();
        contracts.replaceAll((id, contract) -> contract.ownerLineageId().equals(lineageId) ? contract.ended(ended.integrated()) : contract);
        changeRequests.replaceAll((id, request) -> {
            if (request.state() != ContractChangeRequest.State.OPEN) {
                return request;
            }

            if (request.ownerLineageId().equals(lineageId)) {
                return request.answered(ContractChangeRequest.State.DECLINED, 0, ContractChangeRequest.OWNER_LANE_ENDED);
            }

            return request.filerLineageId().equals(lineageId) ? request.answered(ContractChangeRequest.State.WITHDRAWN, 0, ContractChangeRequest.FILER_LANE_ENDED) : request;
        });
    }
}
