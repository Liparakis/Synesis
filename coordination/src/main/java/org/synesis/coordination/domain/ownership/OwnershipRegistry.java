package org.synesis.coordination.domain.ownership;


import java.util.LinkedHashMap;
import java.util.Map;
import org.synesis.coordination.domain.identity.CapabilityId;
import org.synesis.coordination.domain.identity.NodeId;
import org.synesis.coordination.exception.CoordinationArgumentException;
import org.synesis.coordination.exception.CoordinationNullException;

/**
 * Durable semantic capability ownership view used by provider guardrails.
 */
public final class OwnershipRegistry {

    // region Constants

    /**
     * Reason given when a capability has no registered owner.
     */
    private static final String NO_OWNER = "No semantic owner is registered";

    /**
     * Start of the reason given when another node owns a capability.
     */
    private static final String OWNED_BY = "Capability is owned by ";

    // region Fields

    /**
     * The owner of each claimed capability, guarded by this registry's monitor.
     */
    private final Map<CapabilityId, OwnershipOwner> owners = new LinkedHashMap<>();

    // region Constructors

    /**
     * Creates an empty ownership view.
     */
    public OwnershipRegistry() {
    }

    // region Public methods

    /**
     * Records or replaces an explicit semantic ownership claim.
     *
     * @param capability capability name
     * @param owner      owner descriptor
     */
    public synchronized void claim(String capability, OwnershipOwner owner) {
        if (capability == null || capability.isBlank()) {
            throw new CoordinationArgumentException("capability required");
        }

        claim(new CapabilityId(capability), owner);
    }

    /**
     * Records or replaces an ownership claim using its typed capability key.
     *
     * @param capability capability identity
     * @param owner      owner descriptor
     */
    public synchronized void claim(CapabilityId capability, OwnershipOwner owner) {
        var identity = CoordinationNullException.requireNonNull(capability, "capability ID");
        if (identity.value().isBlank()) {
            throw new CoordinationArgumentException("capability required");
        }

        owners.put(identity, CoordinationNullException.requireNonNull(owner, "owner"));
    }

    /**
     * Evaluates a capability for a requester without mutating ownership.
     *
     * @param capability      capability name
     * @param requesterNodeId requester node identifier
     * @return ownership decision
     */
    public synchronized OwnershipDecision evaluate(String capability, String requesterNodeId) {
        if (capability == null) {
            return new OwnershipDecision(Result.UNKNOWN, null, NO_OWNER);
        }

        var capabilityIdentity = new CapabilityId(capability);
        var owner = owners.get(capabilityIdentity);
        if (owner == null) {
            return new OwnershipDecision(Result.UNKNOWN, null, NO_OWNER);
        }

        if (requesterNodeId == null) {
            return new OwnershipDecision(Result.REQUEST_OWNER, owner, OWNED_BY + owner.nodeId());
        }

        return evaluate(capabilityIdentity, new NodeId(requesterNodeId));
    }

    /**
     * Evaluates a typed capability for a typed requester without mutating ownership.
     *
     * @param capability      capability identity
     * @param requesterNodeId requesting node identity
     * @return ownership decision
     * @throws CoordinationNullException when either argument is null
     */
    public synchronized OwnershipDecision evaluate(CapabilityId capability, NodeId requesterNodeId) {
        var identity = CoordinationNullException.requireNonNull(capability, "capability ID");
        var requester = CoordinationNullException.requireNonNull(requesterNodeId, "requester node ID");
        var owner = owners.get(identity);
        if (owner == null) {
            return new OwnershipDecision(Result.UNKNOWN, null, NO_OWNER);
        }

        if (owner.node().equals(requester)) {
            return new OwnershipDecision(Result.ALLOW, owner, "Owned by requester");
        }

        return new OwnershipDecision(Result.REQUEST_OWNER, owner, OWNED_BY + owner.nodeId());
    }

    // region Nested types

    /**
     * Possible ownership evaluation outcomes.
     */
    public enum Result {
        /**
         * No owner is registered.
         */
        UNKNOWN,

        /**
         * The requester owns the capability.
         */
        ALLOW,

        /**
         * Another node owns the capability; the requester must ask it.
         */
        REQUEST_OWNER
    }
}
