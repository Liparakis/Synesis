package org.synesis.coordination.domain.capability;

import static org.synesis.coordination.domain.identity.WireFormat.readUuid;
import static org.synesis.coordination.domain.identity.WireFormat.writeUuid;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.synesis.coordination.domain.identity.CapabilityId;
import org.synesis.coordination.domain.identity.NodeId;
import org.synesis.coordination.domain.identity.WireFormat;
import org.synesis.coordination.exception.CoordinationArgumentException;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.exception.CoordinationNullException;

/**
 * Encodes and decodes durable payload data for capability events. The payload stores
 * the complete API contract and the contract revision expected by a state-changing response.
 *
 * @param handle                public request handle
 * @param capability            capability identifier
 * @param requesterNodeId       requester node identity
 * @param requesterSupervisorId requester supervisor identity
 * @param requesterWorkerId     requester worker identity
 * @param ownerNodeId           assigned owner node identity
 * @param ownerSupervisorId     assigned owner supervisor identity
 * @param ownerWorkerId         assigned owner worker identity
 * @param authorityLineageId    durable authority lineage required by the request
 * @param contract              capability contract specification
 * @param state                 current request lifecycle state
 * @param reason                optional rejection or revision reason
 * @param expectedContractRevision revision required by a response
 * @param publishedContractRevision the revision of the owner's published contract this entry carries, or 0 when it
 *                              names none (every entry but a revision written from a publication, and every entry of
 *                              format 4); it decides between two revisions written on computers apart (designer item 18
 *                              case 3)
 * @since 1.0
 */
public record CapabilityRequestPayload(CapabilityRequestHandle handle, String capability, String requesterNodeId,
                                       String requesterSupervisorId, String requesterWorkerId, String ownerNodeId,
                                       String ownerSupervisorId, String ownerWorkerId, UUID authorityLineageId,
                                       CapabilityContract contract, CapabilityLifecycleState state, String reason,
                                       long expectedContractRevision, long publishedContractRevision) {

    // region Constants

    /**
     * Magic number of the payload, {@code SCRP}.
     */
    private static final int MAGIC = 0x53435250;

    /**
     * Format 5 adds {@code publishedContractRevision} at the end; format 4 is still read, with it 0.
     */
    private static final int VERSION = 5;

    /**
     * The format before {@code publishedContractRevision}.
     */
    private static final int VERSION_WITHOUT_PUBLISHED_REVISION = 4;

    /**
     * Longest encoded payload, and longest text field, in bytes.
     */
    private static final int MAX_ENCODED_BYTES = 64 * 1024;

    /**
     * Most items a decoded list term may hold.
     */
    private static final int MAX_LIST_ITEMS = 16;

    /**
     * Longest capability identifier, in characters.
     */
    private static final int MAX_CAPABILITY_LENGTH = 128;

    /**
     * Rule for the text fields.
     */
    private static final WireFormat TEXT = WireFormat.bounded(MAX_ENCODED_BYTES, true, "Invalid text length bound", "Truncated text payload");

    // region Constructors

    /**
     * Compact constructor enforcing nullability and bounds.
     *
     * @param handle                public request handle
     * @param capability            capability identifier
     * @param requesterNodeId       requester node identity
     * @param requesterSupervisorId requester supervisor identity
     * @param requesterWorkerId     requester worker identity
     * @param ownerNodeId           assigned owner node identity
     * @param ownerSupervisorId     assigned owner supervisor identity
     * @param ownerWorkerId         assigned owner worker identity
     * @param authorityLineageId    durable authority lineage required by the request
     * @param contract              capability contract specification
     * @param state                 current request lifecycle state
     * @param reason                optional rejection or revision reason
     * @param expectedContractRevision revision being answered
     * @param publishedContractRevision published contract revision carried, or 0
     */
    public CapabilityRequestPayload {
        CoordinationNullException.requireNonNull(handle, "handle");
        CoordinationNullException.requireNonNull(capability, "capability");
        CoordinationNullException.requireNonNull(requesterNodeId, "requesterNodeId");
        requesterSupervisorId = requesterSupervisorId == null ? "" : requesterSupervisorId;
        requesterWorkerId = requesterWorkerId == null ? "" : requesterWorkerId;
        CoordinationNullException.requireNonNull(ownerNodeId, "ownerNodeId");
        ownerSupervisorId = ownerSupervisorId == null ? "" : ownerSupervisorId;
        ownerWorkerId = ownerWorkerId == null ? "" : ownerWorkerId;
        CoordinationNullException.requireNonNull(authorityLineageId, "authorityLineageId");
        CoordinationNullException.requireNonNull(contract, "contract");
        CoordinationNullException.requireNonNull(state, "state");
        if (expectedContractRevision < 0) {
            throw new CoordinationArgumentException("expectedContractRevision must not be negative");
        }

        if (publishedContractRevision < 0) {
            throw new CoordinationArgumentException("publishedContractRevision must not be negative");
        }

        if (capability.isBlank() || capability.length() > MAX_CAPABILITY_LENGTH) {
            throw new CoordinationArgumentException("capability must be between 1 and 128 characters");
        }
    }

    /**
     * Constructs a payload that carries no published contract revision.
     *
     * @param handle                public request handle
     * @param capability            capability identifier
     * @param requesterNodeId       requester node identity
     * @param requesterSupervisorId requester supervisor identity
     * @param requesterWorkerId     requester worker identity
     * @param ownerNodeId           assigned owner node identity
     * @param ownerSupervisorId     assigned owner supervisor identity
     * @param ownerWorkerId         assigned owner worker identity
     * @param authorityLineageId    durable authority lineage required by the request
     * @param contract              capability contract specification
     * @param state                 current request lifecycle state
     * @param reason                optional rejection or revision reason
     * @param expectedContractRevision revision being answered
     */
    public CapabilityRequestPayload(CapabilityRequestHandle handle, String capability, String requesterNodeId, String requesterSupervisorId,
            String requesterWorkerId, String ownerNodeId, String ownerSupervisorId, String ownerWorkerId, UUID authorityLineageId,
            CapabilityContract contract, CapabilityLifecycleState state, String reason, long expectedContractRevision) {
        this(handle, capability, requesterNodeId, requesterSupervisorId, requesterWorkerId, ownerNodeId, ownerSupervisorId, ownerWorkerId,
                authorityLineageId, contract, state, reason, expectedContractRevision, 0);
    }

    /**
     * Constructs a node-only payload with an explicit authority lineage and contract revision fence.
     *
     * @param handle public request handle
     * @param capability requested capability identifier
     * @param requesterNodeId authenticated requester node
     * @param ownerNodeId assigned owner node
     * @param authorityLineageId durable authority lineage
     * @param contract complete negotiated capability contract
     * @param state request lifecycle state
     * @param reason optional rejection or revision reason
     * @param expectedContractRevision revision the response is based on
     */
    public CapabilityRequestPayload(CapabilityRequestHandle handle,
            String capability,
            String requesterNodeId,
            String ownerNodeId,
            UUID authorityLineageId,
            CapabilityContract contract,
            CapabilityLifecycleState state,
            String reason,
            long expectedContractRevision) {
        this(handle, capability, requesterNodeId, "", "", ownerNodeId, "", "", authorityLineageId, contract, state, reason, expectedContractRevision);
    }

    // region Public methods

    /**
     * Decodes a complete-contract payload.
     *
     * @param encoded encoded payload bytes
     * @return decoded payload instance
     * @throws IOException if binary payload is malformed
     */
    public static CapabilityRequestPayload decode(byte[] encoded) throws IOException {
        CoordinationNullException.requireNonNull(encoded, "encoded payload");
        if (encoded.length > MAX_ENCODED_BYTES) {
            throw new CoordinationException("Capability request payload exceeds 64 KB");
        }

        try {
            var in = new DataInputStream(new ByteArrayInputStream(encoded));
            var magic = in.readInt();
            var version = in.readInt();
            if (magic != MAGIC || (version != VERSION && version != VERSION_WITHOUT_PUBLISHED_REVISION)) {
                throw new CoordinationException("Unsupported capability request payload format");
            }

            var handle = CapabilityRequestHandle.parse(TEXT.readText(in));
            var capability = TEXT.readText(in);
            var requesterNodeId = TEXT.readText(in);
            var requesterSupervisorId = TEXT.readText(in);
            var requesterWorkerId = TEXT.readText(in);
            var ownerNodeId = TEXT.readText(in);
            var ownerSupervisorId = TEXT.readText(in);
            var ownerWorkerId = TEXT.readText(in);
            var authorityLineageId = readUuid(in);
            var expectedContractRevision = in.readLong();

            var purpose = TEXT.readText(in);
            var inputs = TEXT.readText(in);
            var output = TEXT.readText(in);
            var requiredBehavior = readTextList(in);
            var acceptanceTests = readTextList(in);
            var errorSemantics = TEXT.readText(in);
            var sideEffects = TEXT.readText(in);
            var invariants = TEXT.readText(in);
            var compatibility = TEXT.readText(in);
            var performance = TEXT.readText(in);
            var concurrency = TEXT.readText(in);
            var contract = new CapabilityContract(purpose, inputs, output, requiredBehavior, errorSemantics, sideEffects, invariants, compatibility, performance, concurrency, acceptanceTests);
            var state = CapabilityLifecycleState.fromValue(TEXT.readText(in));
            var reasonRaw = TEXT.readText(in);
            var reason = reasonRaw.isBlank() ? null : reasonRaw;
            var publishedContractRevision = version == VERSION ? in.readLong() : 0;
            if (in.available() != 0) {
                throw new CoordinationException("Trailing capability request payload bytes");
            }

            return new CapabilityRequestPayload(handle, capability, requesterNodeId, requesterSupervisorId, requesterWorkerId, ownerNodeId, ownerSupervisorId, ownerWorkerId,
                    authorityLineageId, contract, state, reason, expectedContractRevision, publishedContractRevision);
        } catch (RuntimeException | EOFException failure) {
            throw new CoordinationException("Malformed capability request payload", failure);
        }
    }

    /**
     * Returns the requested capability as a typed identity.
     *
     * @return capability identity
     */
    public CapabilityId capabilityIdentity() {
        return new CapabilityId(capability);
    }

    /**
     * Returns the authenticated requester node identity.
     *
     * @return requester node identity
     */
    public NodeId requesterNodeIdentity() {
        return new NodeId(requesterNodeId);
    }

    /**
     * Encodes this payload into binary event format.
     *
     * @return encoded payload bytes
     */
    public byte[] encode() {
        return WireFormat.encode(MAGIC, out -> {
            out.writeInt(VERSION);
            TEXT.writeText(out, handle.value());
            TEXT.writeText(out, capability);
            TEXT.writeText(out, requesterNodeId);
            TEXT.writeText(out, requesterSupervisorId);
            TEXT.writeText(out, requesterWorkerId);
            TEXT.writeText(out, ownerNodeId);
            TEXT.writeText(out, ownerSupervisorId);
            TEXT.writeText(out, ownerWorkerId);
            writeUuid(out, authorityLineageId);
            out.writeLong(expectedContractRevision);
            TEXT.writeText(out, contract.purpose());
            TEXT.writeText(out, contract.inputs());
            TEXT.writeText(out, contract.output());
            writeTextList(out, contract.requiredBehavior());
            writeTextList(out, contract.acceptanceTests());
            TEXT.writeText(out, contract.errorSemantics());
            TEXT.writeText(out, contract.sideEffects());
            TEXT.writeText(out, contract.invariants());
            TEXT.writeText(out, contract.compatibility());
            TEXT.writeText(out, contract.performance());
            TEXT.writeText(out, contract.concurrency());

            TEXT.writeText(out, state.value());
            TEXT.writeText(out, reason != null ? reason : "");
            out.writeLong(publishedContractRevision);
        });
    }

    // region Private helpers

    /**
     * Writes one count-prefixed list of text values.
     *
     * @param out    destination
     * @param values the values, in order
     * @throws IOException when writing fails
     */
    private static void writeTextList(DataOutputStream out, List<String> values) throws IOException {
        out.writeInt(values.size());
        for (var value : values) {
            TEXT.writeText(out, value);
        }
    }

    /**
     * Reads one count-prefixed list of text values from the payload.
     *
     * @param in input positioned at the list count
     * @return values in encoded order
     * @throws IOException when a text value is truncated or malformed
     */
    private static List<String> readTextList(DataInputStream in) throws IOException {
        var count = in.readInt();
        if (count < 0 || count > MAX_LIST_ITEMS) {
            throw new CoordinationException("Invalid text list bound");
        }

        var values = new ArrayList<String>(count);
        for (var i = 0; i < count; i++) {
            values.add(TEXT.readText(in));
        }
        return values;
    }
}
