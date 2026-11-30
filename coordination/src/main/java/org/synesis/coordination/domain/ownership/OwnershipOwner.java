package org.synesis.coordination.domain.ownership;

import org.synesis.coordination.domain.identity.IntentVersion;
import org.synesis.coordination.domain.identity.NodeId;
import org.synesis.coordination.domain.identity.SupervisorId;
import org.synesis.coordination.exception.CoordinationArgumentException;

/**
 * Semantic owner identity and intent version.
 *
 * @param node       owning node identity
 * @param supervisor owning supervisor identity
 * @param version    version establishing current ownership
 */
public record OwnershipOwner(NodeId node, SupervisorId supervisor, IntentVersion version) {

    // region Constructors

    /**
     * Creates an owner from current provider-boundary values.
     *
     * @param nodeId        owning node identity value
     * @param supervisorId  owning supervisor identity value
     * @param intentVersion version establishing current ownership
     */
    public OwnershipOwner(String nodeId, String supervisorId, long intentVersion) {
        this(new NodeId(nodeId), new SupervisorId(supervisorId), new IntentVersion(intentVersion));
    }

    /**
     * Validates owner identity and version.
     */
    public OwnershipOwner {
        if (node == null || node.value().isBlank() || supervisor == null || supervisor.value().isBlank()
                || version == null || version.value() < 0) {
            throw new CoordinationArgumentException("invalid owner");
        }
    }

    // region Public methods

    /**
     * Returns the owning node as text, for adapters that predate the identity types.
     *
     * @return the node identity value
     */
    public String nodeId() {
        return node.value();
    }

    /**
     * Returns the owning supervisor as text, for adapters that predate the identity types.
     *
     * @return the supervisor identity value
     */
    public String supervisorId() {
        return supervisor.value();
    }

    /**
     * Returns the ownership version as a number, for adapters that predate the identity types.
     *
     * @return the intent version value
     */
    public long intentVersion() {
        return version.value();
    }
}
