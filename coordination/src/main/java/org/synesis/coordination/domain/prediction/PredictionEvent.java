package org.synesis.coordination.domain.prediction;

import static org.synesis.coordination.domain.identity.WireFormat.encode;
import static org.synesis.coordination.domain.identity.WireFormat.readUuid;
import static org.synesis.coordination.domain.identity.WireFormat.writeUuid;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;
import org.synesis.coordination.domain.identity.EventSequence;
import org.synesis.coordination.domain.identity.NodeId;
import org.synesis.coordination.domain.identity.PredictionId;
import org.synesis.coordination.domain.identity.ProjectId;
import org.synesis.coordination.domain.identity.WireFormat;
import org.synesis.coordination.exception.CoordinationArgumentException;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.exception.CoordinationInvariantError;
import org.synesis.coordination.exception.CoordinationNullException;
import org.synesis.link.identity.NodeIdentity;

/**
 * Immutable signed event in the project coordination log.
 *
 * <p>The digest covers the canonical bytes (everything but the digest, key and signature), and the signature is
 * over the same bytes by the key whose node ID is the actor's. The wire code is kept as it was read, so an entry
 * written under a retired code re-encodes byte-identically.</p>
 */
@SuppressWarnings("DuplicatedCode")
public final class PredictionEvent {

    // region Constants

    /**
     * Magic number of an encoded event and of its canonical bytes, {@code SCE1}.
     */
    private static final int MAGIC = 0x53434531;

    /**
     * Version of the encoded form that follows the magic number.
     */
    private static final int FORMAT_VERSION = 1;

    /**
     * Longest payload, in bytes.
     */
    private static final int MAX_PAYLOAD_BYTES = 64 * 1024;

    /**
     * Longest actor node ID a writer accepts, in UTF-8 bytes.
     */
    private static final int MAX_TEXT_BYTES = 8192;

    /**
     * Length of a SHA-256 digest.
     */
    private static final int DIGEST_BYTES = 32;

    /**
     * Length of the magic number at the start of a payload.
     */
    private static final int MAGIC_BYTES = Integer.BYTES;

    /**
     * Rule for the byte fields: empty allowed, oversized refused on both sides.
     */
    private static final WireFormat BYTES = WireFormat.bounded(MAX_PAYLOAD_BYTES, true, "byte bound", "truncated event")
            .checkingWrites(MAX_PAYLOAD_BYTES, "payload bound");

    /**
     * Rule for the actor node ID.
     */
    private static final WireFormat TEXT = BYTES.checkingWrites(MAX_TEXT_BYTES, "text bound");

    /**
     * Wire codes shared, before collaboration codes were stable, by lane announcements, lane releases and
     * dependency invalidations; the payload's magic number tells them apart.
     */
    private static final Set<Integer> SHARED_LEGACY_WIRE_CODES = Set.of(42, 43, 44);

    /**
     * Payload magic numbers of a lane announcement, {@code SIN1} to {@code SIN7}.
     */
    private static final Set<Integer> ANNOUNCEMENT_MAGICS = Set.of(0x53494e31, 0x53494e32, 0x53494e33, 0x53494e34, 0x53494e35, 0x53494e36, 0x53494e37);

    /**
     * Payload magic numbers of a lane release, {@code SRL1} and {@code SNC1}.
     */
    private static final Set<Integer> RELEASE_MAGICS = Set.of(0x53524c31, 0x534e4331);

    // region Fields

    /**
     * Event ID derived from the project, prediction and sequence.
     */
    private final UUID eventId;

    /**
     * Project the event belongs to.
     */
    private final UUID projectId;

    /**
     * Aggregate the event belongs to.
     */
    private final UUID predictionId;

    /**
     * Position in the writer's log, from 1.
     */
    private final long sequence;

    /**
     * Event kind.
     */
    private final PredictionEventType type;

    /**
     * The wire code as read or written, which may be a retired code of {@link #type}.
     */
    private final int encodedWireCode;

    /**
     * Node that wrote and signed the event.
     */
    private final String actorNodeId;

    /**
     * Writer's timestamp, in epoch milliseconds.
     */
    private final long createdAtEpochMillis;

    /**
     * The event's payload, owned by this event.
     */
    private final byte[] payload;

    /**
     * Digest of the previous entry of the log.
     */
    private final byte[] previousDigest;

    /**
     * SHA-256 of the canonical bytes.
     */
    private final byte[] digest;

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
     * Validates and initializes this prediction event, copying every array.
     *
     * @param eventId              event ID
     * @param projectId            project
     * @param predictionId         aggregate
     * @param sequence             position in the log, positive
     * @param type                 event kind
     * @param encodedWireCode      wire code as read or written
     * @param actorNodeId          writer node
     * @param createdAtEpochMillis timestamp, non-negative
     * @param payload              payload
     * @param previousDigest       digest of the previous entry
     * @param digest               digest of the canonical bytes
     * @param signerPublicKey      signer's encoded public key
     * @param signature            signature over the canonical bytes
     * @throws CoordinationArgumentException when a bound is violated
     */
    private PredictionEvent(UUID eventId,
            UUID projectId,
            UUID predictionId,
            long sequence,
            PredictionEventType type,
            int encodedWireCode,
            String actorNodeId,
            long createdAtEpochMillis,
            byte[] payload,
            byte[] previousDigest,
            byte[] digest,
            byte[] signerPublicKey,
            byte[] signature) {
        this.eventId = CoordinationNullException.requireNonNull(eventId, "event ID");
        this.projectId = CoordinationNullException.requireNonNull(projectId, "project ID");
        this.predictionId = CoordinationNullException.requireNonNull(predictionId, "prediction ID");
        this.sequence = sequence;
        this.type = CoordinationNullException.requireNonNull(type, "event type");
        this.encodedWireCode = encodedWireCode;
        this.actorNodeId = CoordinationNullException.requireNonNull(actorNodeId, "actor node ID");
        this.createdAtEpochMillis = createdAtEpochMillis;
        this.payload = CoordinationNullException.requireNonNull(payload, "payload").clone();
        this.previousDigest = CoordinationNullException.requireNonNull(previousDigest, "previous digest").clone();
        this.digest = CoordinationNullException.requireNonNull(digest, "digest").clone();
        this.signerPublicKey = CoordinationNullException.requireNonNull(signerPublicKey, "signer public key").clone();
        this.signature = CoordinationNullException.requireNonNull(signature, "signature").clone();
        if (sequence <= 0 || createdAtEpochMillis < 0 || payload.length > MAX_PAYLOAD_BYTES
                || previousDigest.length != DIGEST_BYTES || digest.length != DIGEST_BYTES || signerPublicKey.length == 0
                || signature.length == 0) {
            throw new CoordinationArgumentException("invalid event bounds");
        }

        TEXT.requireWritable(actorNodeId, "actor node ID");
    }

    // region Factories

    /**
     * Creates, hashes, and signs an event with the supplied node identity.
     *
     * @param projectId            project identifier
     * @param predictionId         prediction identifier
     * @param sequence             project sequence
     * @param type                 event type
     * @param actorNodeId          authenticated actor node identifier
     * @param payload              event payload
     * @param previousDigest       previous event digest
     * @param signer               signing node identity
     * @param createdAtEpochMillis event timestamp
     * @return signed event
     * @throws GeneralSecurityException when signing fails
     */
    public static PredictionEvent create(UUID projectId,
            UUID predictionId,
            long sequence,
            PredictionEventType type,
            String actorNodeId,
            byte[] payload,
            byte[] previousDigest,
            NodeIdentity signer,
            long createdAtEpochMillis) throws GeneralSecurityException {
        return create(new ProjectId(projectId),
                new PredictionId(predictionId),
                new EventSequence(sequence),
                type,
                new NodeId(actorNodeId),
                payload,
                previousDigest,
                signer,
                createdAtEpochMillis);
    }

    /**
     * Creates a signed event using distinct project, aggregate, sequence, and actor identities.
     *
     * @param projectId            project namespace
     * @param predictionId         event aggregate identity
     * @param sequence             position in the project event log
     * @param type                 event kind
     * @param actorNodeId          authenticated actor node
     * @param payload              event payload
     * @param previousDigest       prior event digest
     * @param signer               signing identity matching the actor node
     * @param createdAtEpochMillis event timestamp
     * @return signed coordination event
     * @throws GeneralSecurityException      when signing fails
     * @throws CoordinationArgumentException when the signer is not the actor
     */
    public static PredictionEvent create(ProjectId projectId,
            PredictionId predictionId,
            EventSequence sequence,
            PredictionEventType type,
            NodeId actorNodeId,
            byte[] payload,
            byte[] previousDigest,
            NodeIdentity signer,
            long createdAtEpochMillis) throws GeneralSecurityException {
        var rawProjectId = CoordinationNullException.requireNonNull(projectId, "project ID").value();
        var rawPredictionId = CoordinationNullException.requireNonNull(predictionId, "prediction ID").value();
        var rawSequence = CoordinationNullException.requireNonNull(sequence, "event sequence").value();
        var rawActorNodeId = CoordinationNullException.requireNonNull(actorNodeId, "actor node ID").value();
        CoordinationNullException.requireNonNull(signer, "signer");
        if (!signer.nodeId().equals(rawActorNodeId)) {
            throw new CoordinationArgumentException("actor does not match signer");
        }

        var eventId = eventIdFor(rawSequence, rawProjectId, rawPredictionId);
        var canonical = canonical(eventId, rawProjectId, rawPredictionId, rawSequence, type.wireCode(), rawActorNodeId, createdAtEpochMillis, payload, previousDigest);
        return new PredictionEvent(eventId,
                rawProjectId,
                rawPredictionId,
                rawSequence,
                type,
                type.wireCode(),
                rawActorNodeId,
                createdAtEpochMillis,
                payload,
                previousDigest,
                sha256(canonical),
                signer.publicKeyEncoded(),
                signer.sign(canonical));
    }

    /**
     * Decodes and validates a persisted event envelope.
     *
     * @param encoded encoded event bytes
     * @return decoded event
     * @throws IOException when the envelope is malformed
     */
    public static PredictionEvent decode(byte[] encoded) throws IOException {
        CoordinationNullException.requireNonNull(encoded, "encoded event");
        try {
            var in = new DataInputStream(new ByteArrayInputStream(encoded));
            if (in.readInt() != MAGIC || in.readInt() != FORMAT_VERSION) {
                throw new CoordinationException("unsupported event format");
            }

            var eventId = readUuid(in);
            var projectId = readUuid(in);
            var predictionId = readUuid(in);
            var sequence = in.readLong();
            var wireCode = in.readInt();
            var actor = TEXT.readText(in);
            var created = in.readLong();
            var payload = BYTES.readBytes(in);
            var previous = BYTES.readBytes(in);
            var digest = BYTES.readBytes(in);
            var key = BYTES.readBytes(in);
            var signature = BYTES.readBytes(in);
            if (in.available() != 0) {
                throw new CoordinationException("trailing event bytes");
            }

            var type = decodeWireType(wireCode, payload);
            return new PredictionEvent(eventId, projectId, predictionId, sequence, type, wireCode, actor, created, payload, previous, digest, key, signature);
        } catch (RuntimeException | EOFException failure) {
            throw new CoordinationException("malformed coordination event", failure);
        }
    }

    // region Public methods

    /**
     * Returns the deterministic event identifier.
     *
     * @return event identifier
     */
    public UUID eventId() {
        return eventId;
    }

    /**
     * Returns the project namespace.
     *
     * @return project identifier
     */
    public UUID projectId() {
        return projectId;
    }

    /**
     * Returns the prediction identity.
     *
     * @return prediction identifier
     */
    public UUID predictionId() {
        return predictionId;
    }

    /**
     * Returns the typed prediction identity affected by this event.
     *
     * @return the prediction
     */
    public PredictionId predictionIdentity() {
        return new PredictionId(predictionId);
    }

    /**
     * Returns the node that signed this event; {@link #verify()} binds it to the signing key.
     *
     * @return signing node identifier
     */
    public String actorNodeId() {
        return actorNodeId;
    }

    /**
     * Returns the monotonic project sequence.
     *
     * @return sequence
     */
    public long sequence() {
        return sequence;
    }

    /**
     * Returns the event kind.
     *
     * @return event type
     */
    public PredictionEventType type() {
        return type;
    }

    /**
     * Returns the coordinator timestamp as epoch milliseconds.
     *
     * @return timestamp
     */
    public long createdAtEpochMillis() {
        return createdAtEpochMillis;
    }

    /**
     * Returns a copy of the event payload.
     *
     * @return payload copy
     */
    public byte[] payload() {
        return payload.clone();
    }

    /**
     * Returns a copy of the previous event digest.
     *
     * @return previous digest copy
     */
    public byte[] previousDigest() {
        return previousDigest.clone();
    }

    /**
     * Returns a copy of the event digest.
     *
     * @return digest copy
     */
    public byte[] digest() {
        return digest.clone();
    }

    /**
     * Verifies the hash, signer binding, and Ed25519 signature.
     *
     * @return true when all authenticity checks pass
     * @throws GeneralSecurityException when the public key or signature cannot be checked
     */
    public boolean verify() throws GeneralSecurityException {
        var canonical = canonical(encodedWireCode);
        if (!Arrays.equals(digest, sha256(canonical))) {
            // An entry read under a retired wire code may have been hashed with its type's current code
            canonical = canonical(type.wireCode());
            if (!Arrays.equals(digest, sha256(canonical))) {
                return false;
            }
        }

        return NodeIdentity.deriveNodeId(signerPublicKey).equals(actorNodeId)
                && NodeIdentity.verifySignature(signerPublicKey, canonical, signature);
    }

    /**
     * Encodes the complete event for atomic persistence.
     *
     * @return canonical encoded event
     */
    public byte[] encoded() {
        return encode(MAGIC, out -> {
            out.writeInt(FORMAT_VERSION);
            writeUuid(out, eventId);
            writeUuid(out, projectId);
            writeUuid(out, predictionId);
            out.writeLong(sequence);
            out.writeInt(encodedWireCode);
            TEXT.writeText(out, actorNodeId);
            out.writeLong(createdAtEpochMillis);
            BYTES.writeBytes(out, payload);
            BYTES.writeBytes(out, previousDigest);
            BYTES.writeBytes(out, digest);
            BYTES.writeBytes(out, signerPublicKey);
            BYTES.writeBytes(out, signature);
        });
    }

    // region Private helpers

    /**
     * Derives the deterministic event ID for the specified sequence.
     *
     * @param sequence     position in the log
     * @param projectId    project
     * @param predictionId aggregate
     * @return the name-based UUID of {@code project:prediction:sequence}
     */
    private static UUID eventIdFor(long sequence, UUID projectId, UUID predictionId) {
        return UUID.nameUUIDFromBytes((projectId + ":" + predictionId + ":" + sequence).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Decodes one event type from its stable wire code, telling apart the kinds that once shared a code by their
     * payload's magic number.
     *
     * @param wireCode the wire code
     * @param payload  the payload
     * @return the event type
     * @throws IOException when the code names no type
     */
    private static PredictionEventType decodeWireType(int wireCode, byte[] payload) throws IOException {
        if (SHARED_LEGACY_WIRE_CODES.contains(wireCode)) {
            var magic = magicOf(payload);
            if (ANNOUNCEMENT_MAGICS.contains(magic)) {
                return PredictionEventType.WORK_INTENT_ANNOUNCED;
            }

            if (RELEASE_MAGICS.contains(magic)) {
                return PredictionEventType.WORK_INTENT_RELEASED;
            }

            // Before stable collaboration codes, this slot represented the dependency invalidation event
            return PredictionEventType.DEPENDENCY_INVALIDATED;
        }

        try {
            return PredictionEventType.fromWireCode(wireCode);
        } catch (IllegalArgumentException failure) {
            throw new CoordinationException("invalid event type", failure);
        }
    }

    /**
     * Reads the big-endian magic number at the start of a payload.
     *
     * @param payload the payload
     * @return the magic number, or 0, which no format uses, when the payload is shorter than one
     */
    private static int magicOf(byte[] payload) {
        if (payload.length < MAGIC_BYTES) {
            return 0;
        }

        return (payload[0] & 0xff) << 24 | (payload[1] & 0xff) << 16 | (payload[2] & 0xff) << 8 | (payload[3] & 0xff);
    }

    /**
     * Produces this event's canonical bytes under one wire code.
     *
     * @param wireCode the wire code to hash
     * @return the canonical bytes
     */
    private byte[] canonical(int wireCode) {
        return canonical(eventId, projectId, predictionId, sequence, wireCode, actorNodeId, createdAtEpochMillis, payload, previousDigest);
    }

    /**
     * Produces the canonical event bytes used for signing and hashing.
     *
     * @param eventId      event ID
     * @param projectId    project
     * @param predictionId aggregate
     * @param sequence     position in the log
     * @param wireCode     wire code
     * @param actor        writer node
     * @param created      timestamp
     * @param payload      payload
     * @param previous     digest of the previous entry
     * @return the canonical bytes
     */
    private static byte[] canonical(UUID eventId,
            UUID projectId,
            UUID predictionId,
            long sequence,
            int wireCode,
            String actor,
            long created,
            byte[] payload,
            byte[] previous) {
        return encode(MAGIC, out -> {
            out.writeInt(FORMAT_VERSION);
            writeUuid(out, eventId);
            writeUuid(out, projectId);
            writeUuid(out, predictionId);
            out.writeLong(sequence);
            out.writeInt(wireCode);
            TEXT.writeText(out, actor);
            out.writeLong(created);
            BYTES.writeBytes(out, payload);
            BYTES.writeBytes(out, previous);
        });
    }

    /**
     * Computes the SHA-256 digest of the canonical event bytes.
     *
     * @param input the canonical bytes
     * @return the digest
     */
    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException impossible) {
            throw new CoordinationInvariantError(impossible);
        }
    }
}
