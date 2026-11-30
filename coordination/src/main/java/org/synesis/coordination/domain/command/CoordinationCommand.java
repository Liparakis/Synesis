package org.synesis.coordination.domain.command;

import static org.synesis.coordination.domain.identity.WireFormat.encode;
import static org.synesis.coordination.domain.identity.WireFormat.readUuid;
import static org.synesis.coordination.domain.identity.WireFormat.writeUuid;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.Optional;
import java.util.UUID;
import org.synesis.coordination.domain.identity.CommandId;
import org.synesis.coordination.domain.identity.NodeId;
import org.synesis.coordination.domain.identity.PredictionId;
import org.synesis.coordination.domain.identity.ProjectId;
import org.synesis.coordination.domain.identity.SupervisorId;
import org.synesis.coordination.domain.identity.TaskId;
import org.synesis.coordination.domain.identity.WireFormat;
import org.synesis.coordination.domain.identity.WorkerId;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.exception.CoordinationArgumentException;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.exception.CoordinationNullException;
import org.synesis.link.identity.NodeIdentity;

/**
 * A bounded, signed request to append one coordination event.
 *
 * <p>Version one names only the actor node; version two adds the logical supervisor and worker. The signature
 * covers every field but itself, by the key whose node ID is the actor's.</p>
 */
@SuppressWarnings("DuplicatedCode")
public final class CoordinationCommand {

    // region Constants

    /**
     * Magic number of an encoded command, {@code SCC1}.
     */
    private static final int MAGIC = 0x53434331;

    /**
     * Version of a command that names only its actor node.
     */
    private static final int VERSION_NODE_ONLY = 1;

    /**
     * Version of a command that also names its logical supervisor and worker.
     */
    private static final int VERSION_WITH_ACTORS = 2;

    /**
     * Longest encoded command, and longest byte field, in bytes.
     */
    private static final int MAX_BYTES = 64 * 1024;

    /**
     * Longest actor identity a writer accepts, in UTF-8 bytes.
     */
    private static final int MAX_TEXT_BYTES = 8192;

    /**
     * Stand-in signature of the unsigned command whose canonical bytes are signed; the canonical bytes leave the
     * signature out, so its value does not matter.
     */
    private static final byte[] PLACEHOLDER_SIGNATURE = {1};

    /**
     * Rule for the byte fields: empty allowed, oversized refused on both sides.
     */
    private static final WireFormat BYTES = WireFormat.bounded(MAX_BYTES, true, "byte bound", "truncated command")
            .checkingWrites(MAX_BYTES, "byte bound");

    /**
     * Rule for the actor identities.
     */
    private static final WireFormat TEXT = BYTES.checkingWrites(MAX_TEXT_BYTES, "text bound");

    // region Fields

    /**
     * Idempotency key of the command.
     */
    private final UUID commandId;

    /**
     * Project the command belongs to.
     */
    private final UUID projectId;

    /**
     * Aggregate the requested event belongs to.
     */
    private final UUID predictionId;

    /**
     * Requested event kind.
     */
    private final PredictionEventType type;

    /**
     * Node that signed the command.
     */
    private final String actorNodeId;

    /**
     * Logical supervisor of a version-two command; null in version one.
     */
    private final String actorSupervisorId;

    /**
     * Logical worker of a version-two command; null in version one.
     */
    private final String actorWorkerId;

    /**
     * Requested event payload, owned by this command.
     */
    private final byte[] payload;

    /**
     * Encoded public key of the signer.
     */
    private final byte[] signerPublicKey;

    /**
     * Signature over the canonical bytes.
     */
    private final byte[] signature;

    // region Constructors

    /**
     * Validates and initializes this coordination command, copying every array.
     *
     * @param commandId         idempotency key
     * @param projectId         project
     * @param predictionId      aggregate
     * @param type              requested event kind
     * @param actorNodeId       signer node
     * @param actorSupervisorId logical supervisor, or null for version one
     * @param actorWorkerId     logical worker, or null for version one
     * @param payload           requested event payload
     * @param signerPublicKey   signer's encoded public key
     * @param signature         signature over the canonical bytes
     * @throws CoordinationArgumentException when a bound is violated
     */
    private CoordinationCommand(UUID commandId,
            UUID projectId,
            UUID predictionId,
            PredictionEventType type,
            String actorNodeId,
            String actorSupervisorId,
            String actorWorkerId,
            byte[] payload,
            byte[] signerPublicKey,
            byte[] signature) {
        this.commandId = CoordinationNullException.requireNonNull(commandId, "command ID");
        this.projectId = CoordinationNullException.requireNonNull(projectId, "project ID");
        this.predictionId = CoordinationNullException.requireNonNull(predictionId, "prediction ID");
        this.type = CoordinationNullException.requireNonNull(type, "event type");
        this.actorNodeId = CoordinationNullException.requireNonNull(actorNodeId, "actor node ID");
        this.actorSupervisorId = actorSupervisorId;
        this.actorWorkerId = actorWorkerId;
        this.payload = CoordinationNullException.requireNonNull(payload, "payload").clone();
        this.signerPublicKey = CoordinationNullException.requireNonNull(signerPublicKey, "signer public key").clone();
        this.signature = CoordinationNullException.requireNonNull(signature, "signature").clone();
        if (payload.length > MAX_BYTES || signerPublicKey.length == 0 || signature.length == 0) {
            throw new CoordinationArgumentException("command exceeds bounds");
        }

        TEXT.requireWritable(actorNodeId, "actor node ID");
        if (actorSupervisorId != null) {
            TEXT.requireWritable(actorSupervisorId, "actor supervisor ID");
        }

        if (actorWorkerId != null) {
            TEXT.requireWritable(actorWorkerId, "actor worker ID");
        }
    }

    // region Factories

    /**
     * Creates and signs a command with a node identity.
     *
     * @param commandId    idempotency identifier
     * @param projectId    project identifier
     * @param predictionId prediction identifier
     * @param type         event type
     * @param actorNodeId  actor node identifier
     * @param payload      command payload
     * @param signer       signing identity
     * @return signed command
     * @throws GeneralSecurityException      when signing fails
     * @throws CoordinationArgumentException when the signer is not the actor
     */
    public static CoordinationCommand create(UUID commandId,
            UUID projectId,
            UUID predictionId,
            PredictionEventType type,
            String actorNodeId,
            byte[] payload,
            NodeIdentity signer) throws GeneralSecurityException {
        CoordinationNullException.requireNonNull(signer, "signer");
        return signed(commandId, projectId, predictionId, type, actorNodeId, null, null, payload, signer);
    }

    /**
     * Creates a signed command with explicit logical supervisor and worker identity.
     *
     * @param commandId         idempotency identifier
     * @param projectId         project identifier
     * @param predictionId      target task or prediction
     * @param type              event type
     * @param actorNodeId       authenticated node identity
     * @param actorSupervisorId logical supervisor identity
     * @param actorWorkerId     logical worker identity
     * @param payload           command payload
     * @param signer            signing identity
     * @return signed version-two command
     * @throws GeneralSecurityException      when signing fails
     * @throws CoordinationArgumentException when an actor identity is blank or the signer is not the actor
     */
    public static CoordinationCommand createAs(UUID commandId,
            UUID projectId,
            UUID predictionId,
            PredictionEventType type,
            String actorNodeId,
            String actorSupervisorId,
            String actorWorkerId,
            byte[] payload,
            NodeIdentity signer) throws GeneralSecurityException {
        CoordinationNullException.requireNonNull(actorSupervisorId, "actor supervisor ID");
        CoordinationNullException.requireNonNull(actorWorkerId, "actor worker ID");
        if (actorSupervisorId.isBlank() || actorWorkerId.isBlank()) {
            throw new CoordinationArgumentException("actor identity blank");
        }

        return signed(commandId, projectId, predictionId, type, actorNodeId, actorSupervisorId, actorWorkerId, payload, signer);
    }

    /**
     * Decodes a command envelope.
     *
     * @param encoded bytes
     * @return command
     * @throws IOException malformed input
     */
    public static CoordinationCommand decode(byte[] encoded) throws IOException {
        CoordinationNullException.requireNonNull(encoded, "encoded command");
        if (encoded.length > MAX_BYTES) {
            throw new CoordinationException("command exceeds bound");
        }

        try {
            var in = new DataInputStream(new ByteArrayInputStream(encoded));
            if (in.readInt() != MAGIC) {
                throw new CoordinationException("unsupported command format");
            }

            var version = in.readInt();
            if (version != VERSION_NODE_ONLY && version != VERSION_WITH_ACTORS) {
                throw new CoordinationException("unsupported command format");
            }

            var commandId = readUuid(in);
            var projectId = readUuid(in);
            var predictionId = readUuid(in);
            var wireCode = in.readInt();
            PredictionEventType type;
            try {
                type = PredictionEventType.fromWireCode(wireCode);
            } catch (IllegalArgumentException unknown) {
                throw new CoordinationException("event type");
            }

            var actor = TEXT.readText(in);
            var supervisor = version == VERSION_WITH_ACTORS ? TEXT.readText(in) : null;
            var worker = version == VERSION_WITH_ACTORS ? TEXT.readText(in) : null;
            var payload = BYTES.readBytes(in);
            var key = BYTES.readBytes(in);
            var signature = BYTES.readBytes(in);
            if (in.available() != 0) {
                throw new CoordinationException("trailing command bytes");
            }

            return new CoordinationCommand(commandId, projectId, predictionId, type, actor, supervisor, worker, payload, key, signature);
        } catch (RuntimeException | EOFException failure) {
            throw new CoordinationException("malformed coordination command", failure);
        }
    }

    // region Public methods

    /**
     * Returns the idempotency key with its command-specific type.
     *
     * @return command identity used for durable idempotency
     */
    public CommandId identity() {
        return new CommandId(commandId);
    }

    /**
     * Returns the project identity without conflating it with task or event IDs.
     *
     * @return typed project namespace
     */
    public ProjectId projectIdentity() {
        return new ProjectId(projectId);
    }

    /**
     * Returns the prediction identifier.
     *
     * @return prediction ID
     */
    public UUID predictionId() {
        return predictionId;
    }

    /**
     * Returns the prediction stream identity.
     *
     * @return typed prediction identity
     */
    public PredictionId predictionIdentity() {
        return new PredictionId(predictionId);
    }

    /**
     * Returns the aggregate UUID as a task identity for task-scoped event types.
     *
     * @return typed task identity for task-scoped commands
     */
    public TaskId taskIdentity() {
        return new TaskId(predictionId);
    }

    /**
     * Returns the requested event type.
     *
     * @return event type
     */
    public PredictionEventType type() {
        return type;
    }

    /**
     * Returns the authenticated actor node identity.
     *
     * @return authenticated node identity
     */
    public NodeId actorNode() {
        return new NodeId(actorNodeId);
    }

    /**
     * Returns the logical supervisor actor, when supplied by a version-two command.
     *
     * @return supervisor identity, or null for version one
     */
    public String actorSupervisorId() {
        return actorSupervisorId;
    }

    /**
     * Returns the optional logical supervisor identity.
     *
     * @return supervisor identity, when supplied by a version-two command
     */
    public Optional<SupervisorId> actorSupervisor() {
        return Optional.ofNullable(actorSupervisorId).map(SupervisorId::new);
    }

    /**
     * Returns the logical worker actor, when supplied by a version-two command.
     *
     * @return worker identity, or null for version one
     */
    public String actorWorkerId() {
        return actorWorkerId;
    }

    /**
     * Returns the optional logical worker identity.
     *
     * @return worker identity, when supplied by a version-two command
     */
    public Optional<WorkerId> actorWorker() {
        return Optional.ofNullable(actorWorkerId).map(WorkerId::new);
    }

    /**
     * Returns a copy of the command payload.
     *
     * @return payload copy
     */
    public byte[] payload() {
        return payload.clone();
    }

    /**
     * Verifies signer binding and command signature.
     *
     * @return true when valid
     * @throws GeneralSecurityException when verification cannot be performed
     */
    public boolean verify() throws GeneralSecurityException {
        return NodeIdentity.deriveNodeId(signerPublicKey).equals(actorNodeId)
                && NodeIdentity.verifySignature(signerPublicKey, canonical(), signature);
    }

    /**
     * Encodes this command for HTTP transport or durable audit.
     *
     * @return encoded command
     */
    public byte[] encoded() {
        return encode(MAGIC, out -> {
            writeSignedFields(out);
            BYTES.writeBytes(out, signature);
        });
    }

    // region Private helpers

    /**
     * Builds a command and signs its canonical bytes.
     *
     * @param commandId         idempotency key
     * @param projectId         project
     * @param predictionId      aggregate
     * @param type              requested event kind
     * @param actorNodeId       signer node
     * @param actorSupervisorId logical supervisor, or null for version one
     * @param actorWorkerId     logical worker, or null for version one
     * @param payload           requested event payload
     * @param signer            signing identity
     * @return the signed command
     * @throws GeneralSecurityException      when signing fails
     * @throws CoordinationArgumentException when the signer is not the actor
     */
    private static CoordinationCommand signed(UUID commandId,
            UUID projectId,
            UUID predictionId,
            PredictionEventType type,
            String actorNodeId,
            String actorSupervisorId,
            String actorWorkerId,
            byte[] payload,
            NodeIdentity signer) throws GeneralSecurityException {
        if (!signer.nodeId().equals(actorNodeId)) {
            throw new CoordinationArgumentException("actor does not match signer");
        }

        var key = signer.publicKeyEncoded();
        var unsigned = new CoordinationCommand(commandId, projectId, predictionId, type, actorNodeId, actorSupervisorId, actorWorkerId, payload, key, PLACEHOLDER_SIGNATURE);
        return new CoordinationCommand(commandId, projectId, predictionId, type, actorNodeId, actorSupervisorId, actorWorkerId, payload, key, signer.sign(unsigned.canonical()));
    }

    /**
     * Produces the canonical bytes the signature covers.
     *
     * @return the canonical bytes
     */
    private byte[] canonical() {
        return encode(MAGIC, this::writeSignedFields);
    }

    /**
     * Writes every field after the magic number except the signature.
     *
     * @param out destination
     * @throws IOException when a field exceeds its bound
     */
    private void writeSignedFields(DataOutputStream out) throws IOException {
        var version = formatVersion();
        out.writeInt(version);
        writeUuid(out, commandId);
        writeUuid(out, projectId);
        writeUuid(out, predictionId);
        out.writeInt(type.wireCode());
        TEXT.writeText(out, actorNodeId);
        if (version == VERSION_WITH_ACTORS) {
            TEXT.writeText(out, actorSupervisorId);
            TEXT.writeText(out, actorWorkerId);
        }
        BYTES.writeBytes(out, payload);
        BYTES.writeBytes(out, signerPublicKey);
    }

    /**
     * Selects the command payload version from its logical identity fields.
     *
     * @return {@link #VERSION_WITH_ACTORS} when a supervisor is named, else {@link #VERSION_NODE_ONLY}
     */
    private int formatVersion() {
        return actorSupervisorId == null ? VERSION_NODE_ONLY : VERSION_WITH_ACTORS;
    }
}
