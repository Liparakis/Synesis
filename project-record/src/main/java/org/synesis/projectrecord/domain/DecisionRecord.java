package org.synesis.projectrecord.domain;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.projectrecord.guardrail.ScopeMatcher;

/**
 * Immutable canonical signed decision revision, wire version 2 (SDR2).
 *
 * <p>The encoding is deterministic: evidence is sorted before encoding, so the same content always yields the same
 * bytes, digest and signature input. Every field is bounded both when a record is created and when one is decoded, so
 * the store never holds a record it could not read back. Decoding trusts nothing; {@link #verify()} checks that the
 * embedded public key belongs to the owner and signed the record. Instances are immutable and thread-safe.</p>
 *
 * @since 1.0
 */
public final class DecisionRecord {

    // region Constants

    /**
     * Maximum complete encoded record size.
     */
    static final int MAX_BYTES = 16_384;

    /**
     * Maximum UTF-8 title size.
     */
    static final int MAX_TITLE_BYTES = 512;

    /**
     * Maximum UTF-8 rationale size.
     */
    private static final int MAX_RATIONALE_BYTES = 4_096;

    /**
     * Maximum evidence references per revision.
     */
    private static final int MAX_EVIDENCE = 8;

    /**
     * Wire marker that starts every record ("SDR2").
     */
    private static final int MAGIC = 0x53445232;

    /**
     * Wire version this class reads and writes.
     */
    private static final int VERSION = 2;

    /**
     * Maximum UTF-8 node ID size.
     */
    private static final int MAX_NODE_ID_BYTES = 128;

    /**
     * Maximum encoded public key size.
     */
    private static final int MAX_KEY_BYTES = 256;

    /**
     * Maximum signature size.
     */
    private static final int MAX_SIGNATURE_BYTES = 128;

    /**
     * Maximum scopes per constraint.
     */
    private static final int MAX_SCOPES = 16;

    /**
     * Maximum UTF-8 size of one scope.
     */
    private static final int MAX_SCOPE_BYTES = 1_024;

    /**
     * Maximum superseded record IDs per constraint.
     */
    private static final int MAX_SUPERSEDES = 16;

    /**
     * Length of a SHA-256 digest, used for predecessor and evidence digests.
     */
    static final int DIGEST_BYTES = 32;

    /**
     * Largest length an unsigned 16-bit length prefix can carry.
     */
    private static final int MAX_LENGTH_PREFIX = 65_535;

    /**
     * Nanoseconds in a millisecond; timestamps are encoded as epoch milliseconds, so finer precision would be lost.
     */
    private static final int NANOS_PER_MILLI = 1_000_000;

    /**
     * Placeholder signature for the unsigned record built only to produce the signing input.
     */
    private static final byte[] PLACEHOLDER_SIGNATURE = {0};

    // endregion

    // region Fields

    /**
     * Project namespace the record belongs to.
     */
    private final UUID projectId;

    /**
     * Stable identity shared by every revision of one decision.
     */
    private final UUID recordId;

    /**
     * Whether the record is an ordinary decision or a project constraint.
     */
    private final RecordType recordType;

    /**
     * Positive revision number within the record's chain.
     */
    private final long revision;

    /**
     * Digest of the previous revision, or null for revision one.
     */
    private final byte[] previousDigest;

    /**
     * Node whose key signs every revision of the record.
     */
    private final String ownerNodeId;

    /**
     * Provenance author; version 2 requires it to equal the owner.
     */
    private final String authorNodeId;

    /**
     * Decision lifecycle status.
     */
    private final DecisionStatus status;

    /**
     * Millisecond-precision creation time.
     */
    private final Instant createdAt;

    /**
     * Millisecond-precision time of this revision, never before {@link #createdAt}.
     */
    private final Instant updatedAt;

    /**
     * Bounded readable title.
     */
    private final String title;

    /**
     * Bounded readable rationale.
     */
    private final String rationale;

    /**
     * Evidence references in canonical order.
     */
    private final List<DecisionEvidence> evidence;

    /**
     * Constraint payload, present exactly when the record is a project constraint.
     */
    private final ConstraintPayload constraintPayload;

    /**
     * Owner's encoded public key, embedded so the record verifies on its own.
     */
    private final byte[] publicKey;

    /**
     * Encoding of every field before the signature; the signing input.
     */
    private final byte[] unsignedBytes;

    /**
     * Owner's signature over {@link #unsignedBytes}.
     */
    private final byte[] signature;

    /**
     * Complete canonical encoding: the unsigned bytes followed by the signature.
     */
    private final byte[] encoded;

    /**
     * SHA-256 digest of {@link #encoded}, which the next revision names as its predecessor.
     */
    private final byte[] digest;

    // endregion

    // region Constructors

    /**
     * Validates every field and computes the canonical encoding and digest.
     *
     * @param projectId         project namespace
     * @param recordId          decision identity
     * @param recordType        record classification
     * @param revision          positive revision number
     * @param previousDigest    predecessor digest, or null only for revision one
     * @param ownerNodeId       signer node ID
     * @param authorNodeId      provenance author ID; must equal the owner
     * @param status            decision status
     * @param createdAt         millisecond-precision creation time
     * @param updatedAt         millisecond-precision revision time
     * @param title             bounded title
     * @param rationale         bounded rationale
     * @param evidence          one to {@link #MAX_EVIDENCE} evidence references
     * @param constraintPayload payload, required exactly for a project constraint
     * @param publicKey         owner's encoded public key
     * @param signature         owner's signature
     * @throws NullPointerException     if a required argument is null
     * @throws IllegalArgumentException if a field is out of bounds or inconsistent
     */
    private DecisionRecord(UUID projectId, UUID recordId, RecordType recordType, long revision, byte[] previousDigest, String ownerNodeId, String authorNodeId, DecisionStatus status,
            Instant createdAt, Instant updatedAt, String title, String rationale, List<DecisionEvidence> evidence, ConstraintPayload constraintPayload, byte[] publicKey, byte[] signature) {
        this.projectId = Objects.requireNonNull(projectId, "project ID");
        this.recordId = Objects.requireNonNull(recordId, "record ID");
        this.recordType = Objects.requireNonNull(recordType, "record type");
        if (revision <= 0) {
            throw new IllegalArgumentException("revision must be positive");
        }
        this.revision = revision;
        if ((revision == 1) != (previousDigest == null)) {
            throw new IllegalArgumentException("revision one must have no predecessor");
        }
        if (previousDigest != null && previousDigest.length != DIGEST_BYTES) {
            throw new IllegalArgumentException("predecessor digest must be 32 bytes");
        }
        this.previousDigest = previousDigest == null ? null : previousDigest.clone();
        this.ownerNodeId = nodeId(ownerNodeId, "owner node ID");
        this.authorNodeId = nodeId(authorNodeId, "author node ID");
        if (!this.ownerNodeId.equals(this.authorNodeId)) {
            throw new IllegalArgumentException("v2 author must equal owner");
        }
        this.status = Objects.requireNonNull(status, "status");
        this.createdAt = canonicalInstant(createdAt, "created at");
        this.updatedAt = canonicalInstant(updatedAt, "updated at");
        if (updatedAt.isBefore(createdAt)) {
            throw new IllegalArgumentException("updated at precedes created at");
        }
        this.title = text(title, MAX_TITLE_BYTES, "title");
        this.rationale = text(rationale, MAX_RATIONALE_BYTES, "rationale");
        Objects.requireNonNull(evidence, "evidence");
        if (evidence.isEmpty() || evidence.size() > MAX_EVIDENCE) {
            throw new IllegalArgumentException("evidence count is outside the supported bound");
        }
        this.evidence = evidence.stream()
                .map(Objects::requireNonNull)
                .sorted(Comparator.comparing(DecisionEvidence::kind).thenComparing(DecisionEvidence::reference).thenComparing(DecisionEvidence::digestHex))
                .toList();
        if (recordType == RecordType.PROJECT_CONSTRAINT) {
            this.constraintPayload = Objects.requireNonNull(constraintPayload, "constraint payload required");
        } else if (constraintPayload != null) {
            throw new IllegalArgumentException("non-constraint record must not carry constraint payload");
        } else {
            this.constraintPayload = null;
        }
        this.publicKey = bounded(publicKey, MAX_KEY_BYTES, "public key");
        this.signature = bounded(signature, MAX_SIGNATURE_BYTES, "signature");
        this.unsignedBytes = encodeUnsigned();
        this.encoded = encodeComplete();
        if (encoded.length > MAX_BYTES) {
            throw new IllegalArgumentException("record exceeds the supported bound");
        }
        this.digest = sha256(encoded);
    }

    // endregion

    // region Factories

    /**
     * Creates and signs a typed project constraint record.
     *
     * @param projectId         stable local project namespace
     * @param recordId          stable decision identity
     * @param revision          positive revision number
     * @param previousDigest    predecessor digest, or null only for revision one
     * @param ownerNodeId       immutable signer node ID
     * @param authorNodeId      provenance author ID; must equal owner
     * @param status            decision status
     * @param createdAt         millisecond-precision UTC provenance timestamp
     * @param updatedAt         millisecond-precision UTC provenance timestamp
     * @param title             bounded readable title
     * @param rationale         bounded readable rationale
     * @param evidence          at least one bounded evidence reference
     * @param constraintPayload explicit constraint payload
     * @param signer            identity whose key signs the record
     * @return a canonical signed project constraint record
     * @throws GeneralSecurityException if signing fails
     * @throws IllegalArgumentException if the signer is not the owner or a field is out of bounds
     */
    static DecisionRecord createConstraint(UUID projectId, UUID recordId, long revision, byte[] previousDigest, String ownerNodeId, String authorNodeId, DecisionStatus status, Instant createdAt,
            Instant updatedAt, String title, String rationale, List<DecisionEvidence> evidence, ConstraintPayload constraintPayload, NodeIdentity signer) throws GeneralSecurityException {
        Objects.requireNonNull(signer, "signer");
        if (!signer.nodeId().equals(ownerNodeId)) {
            throw new IllegalArgumentException("signer does not match owner");
        }

        var publicKey = signer.publicKeyEncoded();
        var unsigned = new DecisionRecord(projectId, recordId, RecordType.PROJECT_CONSTRAINT, revision, previousDigest, ownerNodeId, authorNodeId, status, createdAt, updatedAt, title, rationale,
                evidence, constraintPayload, publicKey, PLACEHOLDER_SIGNATURE);
        return new DecisionRecord(projectId, recordId, RecordType.PROJECT_CONSTRAINT, revision, previousDigest, ownerNodeId, authorNodeId, status, createdAt, updatedAt, title, rationale,
                evidence, constraintPayload, publicKey, signer.sign(unsigned.unsignedBytes));
    }

    /**
     * Decodes a bounded record without trusting its signature.
     *
     * @param bytes complete SDR2 bytes
     * @return decoded immutable record
     * @throws IOException if framing, UTF-8, bounds, or values are invalid
     */
    public static DecisionRecord decode(byte[] bytes) throws IOException {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw new IOException("record exceeds bound");
        }

        try (var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (input.readInt() != MAGIC || input.readUnsignedByte() != VERSION) {
                throw new IOException("unsupported decision record version: expected SDR2");
            }

            var projectId = readUuid(input);
            var recordId = readUuid(input);
            var recordType = readEnum(input, RecordType.values(), "unknown record type");
            var revision = input.readLong();
            var predecessorFlag = input.readUnsignedByte();
            if (predecessorFlag > 1) {
                throw new IOException("invalid predecessor marker");
            }

            var previousDigest = predecessorFlag == 0 ? null : readDigest(input);
            var owner = readText(input, MAX_NODE_ID_BYTES);
            var author = readText(input, MAX_NODE_ID_BYTES);
            var status = readEnum(input, DecisionStatus.values(), "unknown decision status");
            var createdAt = readInstant(input);
            var updatedAt = readInstant(input);
            var title = readText(input, MAX_TITLE_BYTES);
            var rationale = readText(input, MAX_RATIONALE_BYTES);
            var evidence = readEvidence(input);
            var constraintPayload = recordType == RecordType.PROJECT_CONSTRAINT ? readConstraintPayload(input) : null;
            var publicKey = readBytes(input, MAX_KEY_BYTES);
            var signature = readBytes(input, MAX_SIGNATURE_BYTES);
            if (input.available() != 0) {
                throw new IOException("trailing record bytes");
            }
            return new DecisionRecord(projectId, recordId, recordType, revision, previousDigest, owner, author, status, createdAt, updatedAt, title, rationale, evidence, constraintPayload,
                    publicKey, signature);
        } catch (EOFException | DateTimeException | IllegalArgumentException exception) {
            throw new IOException("malformed decision record", exception);
        }
    }

    // endregion

    // region Public methods

    /**
     * Returns a copy of the complete encoded bytes.
     *
     * @return encoded bytes
     */
    public byte[] encoded() {
        return encoded.clone();
    }

    /**
     * Returns a copy of the SHA-256 digest.
     *
     * @return digest bytes
     */
    public byte[] digest() {
        return digest.clone();
    }

    /**
     * Returns the hex-encoded digest string.
     *
     * @return hex digest string
     */
    public String digestHex() {
        return HexFormat.of().formatHex(digest);
    }

    /**
     * Verifies that the embedded public key belongs to the owner and signed this record. The constructor already
     * guarantees that the author equals the owner.
     *
     * @return true if valid
     * @throws GeneralSecurityException if verification fails
     */
    public boolean verify() throws GeneralSecurityException {
        return NodeIdentity.deriveNodeId(publicKey).equals(ownerNodeId) && NodeIdentity.verifySignature(publicKey, unsignedBytes, signature);
    }

    /**
     * Returns the project ID.
     *
     * @return project ID
     */
    public UUID projectId() {
        return projectId;
    }

    /**
     * Returns the record ID.
     *
     * @return record ID
     */
    public UUID recordId() {
        return recordId;
    }

    /**
     * Returns the record type.
     *
     * @return record type
     */
    RecordType recordType() {
        return recordType;
    }

    /**
     * Returns the revision number.
     *
     * @return revision number
     */
    public long revision() {
        return revision;
    }

    /**
     * Returns a copy of the previous revision digest.
     *
     * @return previous digest bytes or null
     */
    public byte[] previousDigest() {
        return previousDigest == null ? null : previousDigest.clone();
    }

    /**
     * Returns the owner node ID.
     *
     * @return owner node ID
     */
    public String ownerNodeId() {
        return ownerNodeId;
    }

    /**
     * Returns the author node ID.
     *
     * @return author node ID
     */
    public String authorNodeId() {
        return authorNodeId;
    }

    /**
     * Returns the decision status.
     *
     * @return status
     */
    public DecisionStatus status() {
        return status;
    }

    /**
     * Returns the created instant.
     *
     * @return created instant
     */
    Instant createdAt() {
        return createdAt;
    }

    /**
     * Returns the updated instant.
     *
     * @return updated instant
     */
    Instant updatedAt() {
        return updatedAt;
    }

    /**
     * Returns the title.
     *
     * @return title
     */
    public String title() {
        return title;
    }

    /**
     * Returns the rationale.
     *
     * @return rationale
     */
    public String rationale() {
        return rationale;
    }

    /**
     * Returns the evidence list.
     *
     * @return evidence
     */
    List<DecisionEvidence> evidence() {
        return evidence;
    }

    /**
     * Returns the constraint payload if record type is PROJECT_CONSTRAINT, or null.
     *
     * @return constraint payload or null
     */
    ConstraintPayload constraintPayload() {
        return constraintPayload;
    }

    // endregion

    // region Shared validation

    /**
     * Checks a text field: non-empty, within its UTF-8 bound and free of NUL, which some readers treat as a terminator.
     *
     * @param value    text to check
     * @param maxBytes maximum UTF-8 size
     * @param name     field name for the error message
     * @return the value unchanged
     * @throws NullPointerException     if the value is null
     * @throws IllegalArgumentException if the value is empty, too long or contains NUL
     */
    static String text(String value, int maxBytes, String name) {
        Objects.requireNonNull(value, name);
        var bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0 || bytes.length > maxBytes || value.indexOf('\u0000') >= 0) {
            throw new IllegalArgumentException(name + " exceeds its supported bound");
        }
        return value;
    }

    /**
     * Computes a SHA-256 digest.
     *
     * @param bytes input bytes
     * @return 32-byte digest
     */
    static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError("SHA-256 is required by the JDK", impossible);
        }
    }

    /**
     * Checks a node ID field: a bounded text that is also a well-formed node ID.
     *
     * @param value node ID to check
     * @param name  field name for the error message
     * @return the value unchanged
     */
    private static String nodeId(String value, String name) {
        var result = text(value, MAX_NODE_ID_BYTES, name);
        if (!NodeIdentity.isNodeId(result)) {
            throw new IllegalArgumentException("invalid " + name);
        }
        return result;
    }

    /**
     * Checks a byte field: non-empty and within its bound.
     *
     * @param value bytes to check
     * @param max   maximum length
     * @param name  field name for the error message
     * @return a copy of the value
     */
    private static byte[] bounded(byte[] value, int max, String name) {
        Objects.requireNonNull(value, name);
        if (value.length == 0 || value.length > max) {
            throw new IllegalArgumentException(name + " exceeds the supported bound");
        }
        return value.clone();
    }

    /**
     * Checks that a timestamp survives the millisecond wire encoding unchanged.
     *
     * @param value timestamp to check
     * @param name  field name for the error message
     * @return the value unchanged
     */
    private static Instant canonicalInstant(Instant value, String name) {
        Objects.requireNonNull(value, name);
        if (value.getNano() % NANOS_PER_MILLI != 0) {
            throw new IllegalArgumentException(name + " must have millisecond precision");
        }
        return value;
    }

    // endregion

    // region Decoding

    /**
     * Reads a UUID as two big-endian longs.
     *
     * @param input record stream
     * @return UUID
     * @throws IOException if the stream ends early
     */
    private static UUID readUuid(DataInputStream input) throws IOException {
        return new UUID(input.readLong(), input.readLong());
    }

    /**
     * Reads an enum constant encoded as its one-byte ordinal.
     *
     * @param input   record stream
     * @param values  the enum's constants in ordinal order
     * @param message error message for an unknown ordinal
     * @param <E>     enum type
     * @return enum constant
     * @throws IOException if the ordinal is unknown or the stream ends early
     */
    private static <E extends Enum<E>> E readEnum(DataInputStream input, E[] values, String message) throws IOException {
        var ordinal = input.readUnsignedByte();
        if (ordinal >= values.length) {
            throw new IOException(message);
        }
        return values[ordinal];
    }

    /**
     * Reads epoch milliseconds as an instant.
     *
     * @param input record stream
     * @return instant
     * @throws IOException if the value is out of range or the stream ends early
     */
    private static Instant readInstant(DataInputStream input) throws IOException {
        try {
            return Instant.ofEpochMilli(input.readLong());
        } catch (DateTimeException exception) {
            throw new IOException("invalid timestamp", exception);
        }
    }

    /**
     * Reads a fixed-length digest.
     *
     * @param input record stream
     * @return 32 digest bytes
     * @throws IOException if fewer than 32 bytes remain
     */
    private static byte[] readDigest(DataInputStream input) throws IOException {
        if (input.available() < DIGEST_BYTES) {
            throw new IOException("invalid fixed field");
        }
        return input.readNBytes(DIGEST_BYTES);
    }

    /**
     * Reads a byte field with an unsigned 16-bit length prefix.
     *
     * @param input record stream
     * @param max   maximum length
     * @return field bytes
     * @throws IOException if the length is zero, over the bound, or longer than the remaining bytes
     */
    private static byte[] readBytes(DataInputStream input, int max) throws IOException {
        var length = input.readUnsignedShort();
        if (length == 0 || length > max || input.available() < length) {
            throw new IOException("invalid bounded field");
        }
        return input.readNBytes(length);
    }

    /**
     * Reads a length-prefixed field as strict UTF-8.
     *
     * @param input record stream
     * @param max   maximum UTF-8 size
     * @return decoded text
     * @throws IOException if the field is out of bounds or not valid UTF-8
     */
    private static String readText(DataInputStream input, int max) throws IOException {
        var bytes = readBytes(input, max);
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException exception) {
            throw new IOException("invalid UTF-8", exception);
        }
    }

    /**
     * Reads the counted evidence references.
     *
     * @param input record stream
     * @return evidence in wire order
     * @throws IOException if the count or an entry is invalid
     */
    private static List<DecisionEvidence> readEvidence(DataInputStream input) throws IOException {
        var count = input.readUnsignedByte();
        if (count == 0 || count > MAX_EVIDENCE) {
            throw new IOException("invalid evidence count");
        }

        var evidence = new ArrayList<DecisionEvidence>(count);
        for (var index = 0; index < count; index++) {
            evidence.add(new DecisionEvidence(readText(input, DecisionEvidence.MAX_KIND_BYTES), readText(input, DecisionEvidence.MAX_REFERENCE_BYTES), readDigest(input)));
        }
        return evidence;
    }

    /**
     * Reads the constraint payload that follows the evidence of a project constraint.
     *
     * @param input record stream
     * @return constraint payload
     * @throws IOException if an ordinal, count or scope is invalid
     */
    private static ConstraintPayload readConstraintPayload(DataInputStream input) throws IOException {
        var effect = readEnum(input, ProjectConstraint.Effect.values(), "invalid effect");
        var status = readEnum(input, ProjectConstraint.ConstraintStatus.values(), "invalid status");
        var scopeCount = input.readUnsignedByte();
        if (scopeCount == 0 || scopeCount > MAX_SCOPES) {
            throw new IOException("invalid scope count");
        }

        var scopes = new ArrayList<String>(scopeCount);
        for (var index = 0; index < scopeCount; index++) {
            scopes.add(readText(input, MAX_SCOPE_BYTES));
        }

        var supersedesCount = input.readUnsignedByte();
        if (supersedesCount > MAX_SUPERSEDES) {
            throw new IOException("invalid supersedes count");
        }

        var supersedes = new ArrayList<UUID>(supersedesCount);
        for (var index = 0; index < supersedesCount; index++) {
            supersedes.add(readUuid(input));
        }
        return new ConstraintPayload(effect, status, scopes, supersedes);
    }

    // endregion

    // region Encoding

    /**
     * Encodes every field before the signature, which is the signing input.
     *
     * @return unsigned bytes
     */
    private byte[] encodeUnsigned() {
        try {
            var bytes = new ByteArrayOutputStream();
            try (var output = new DataOutputStream(bytes)) {
                output.writeInt(MAGIC);
                output.writeByte(VERSION);
                writeUuid(output, projectId);
                writeUuid(output, recordId);
                output.writeByte(recordType.ordinal());
                output.writeLong(revision);
                output.writeByte(previousDigest == null ? 0 : 1);
                if (previousDigest != null) {
                    output.write(previousDigest);
                }
                writeText(output, ownerNodeId);
                writeText(output, authorNodeId);
                output.writeByte(status.ordinal());
                output.writeLong(createdAt.toEpochMilli());
                output.writeLong(updatedAt.toEpochMilli());
                writeText(output, title);
                writeText(output, rationale);
                output.writeByte(evidence.size());
                for (var item : evidence) {
                    writeText(output, item.kind());
                    writeText(output, item.reference());
                    output.write(item.digest());
                }
                if (recordType == RecordType.PROJECT_CONSTRAINT) {
                    output.writeByte(constraintPayload.effect().ordinal());
                    output.writeByte(constraintPayload.status().ordinal());
                    output.writeByte(constraintPayload.scopes().size());
                    for (var scope : constraintPayload.scopes()) {
                        writeText(output, scope);
                    }
                    output.writeByte(constraintPayload.supersedes().size());
                    for (var superseded : constraintPayload.supersedes()) {
                        writeUuid(output, superseded);
                    }
                }
                writeBytes(output, publicKey);
            }
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new AssertionError("byte array output cannot fail", impossible);
        }
    }

    /**
     * Appends the length-prefixed signature to the unsigned bytes.
     *
     * @return complete encoding
     */
    private byte[] encodeComplete() {
        try {
            var bytes = new ByteArrayOutputStream(unsignedBytes.length + signature.length + Short.BYTES);
            bytes.write(unsignedBytes);
            try (var output = new DataOutputStream(bytes)) {
                writeBytes(output, signature);
            }
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new AssertionError("byte array output cannot fail", impossible);
        }
    }

    /**
     * Writes a UUID as two big-endian longs.
     *
     * @param output record stream
     * @param value  UUID
     * @throws IOException if the stream fails
     */
    private static void writeUuid(DataOutputStream output, UUID value) throws IOException {
        output.writeLong(value.getMostSignificantBits());
        output.writeLong(value.getLeastSignificantBits());
    }

    /**
     * Writes text as length-prefixed UTF-8; an empty value is allowed here, the constructor rejects it.
     *
     * @param output record stream
     * @param value  text
     * @throws IOException if the stream fails
     */
    private static void writeText(DataOutputStream output, String value) throws IOException {
        var bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_LENGTH_PREFIX) {
            throw new IllegalArgumentException("text field exceeds encoding bound");
        }
        output.writeShort(bytes.length);
        output.write(bytes);
    }

    /**
     * Writes a non-empty length-prefixed byte field.
     *
     * @param output record stream
     * @param bytes  field bytes
     * @throws IOException if the stream fails
     */
    private static void writeBytes(DataOutputStream output, byte[] bytes) throws IOException {
        if (bytes.length == 0 || bytes.length > MAX_LENGTH_PREFIX) {
            throw new IllegalArgumentException("byte field exceeds bound");
        }
        output.writeShort(bytes.length);
        output.write(bytes);
    }

    // endregion

    // region Types

    /**
     * Record classification. The ordinal is the wire value, so constants may only be appended.
     */
    enum RecordType {
        /**
         * General architectural or project decision.
         */
        DECISION,
        /**
         * Enforceable project constraint record.
         */
        PROJECT_CONSTRAINT
    }

    /**
     * Bounded typed constraint payload embedded in SDR2 PROJECT_CONSTRAINT records. Scopes are normalized and must be
     * distinct after normalization; superseded IDs are de-duplicated in order.
     *
     * @param effect     enforcement effect
     * @param status     lifecycle status
     * @param scopes     target path scopes
     * @param supersedes list of superseded record UUIDs
     */
    record ConstraintPayload(ProjectConstraint.Effect effect, ProjectConstraint.ConstraintStatus status, List<String> scopes, List<UUID> supersedes) {

        /**
         * Validates and normalizes the payload.
         *
         * @throws NullPointerException     if a component is null
         * @throws IllegalArgumentException if a count is out of bounds or two scopes normalize to the same path
         */
        ConstraintPayload {
            Objects.requireNonNull(effect, "effect");
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(scopes, "scopes");
            Objects.requireNonNull(supersedes, "supersedes");
            if (scopes.isEmpty() || scopes.size() > MAX_SCOPES) {
                throw new IllegalArgumentException("scopes count outside bound");
            }
            var normalized = new ArrayList<String>();
            for (var scope : scopes) {
                var candidate = text(ScopeMatcher.normalizePath(scope), MAX_SCOPE_BYTES, "scope");
                if (normalized.contains(candidate)) {
                    throw new IllegalArgumentException("duplicate normalized scope: " + candidate);
                }
                normalized.add(candidate);
            }
            scopes = List.copyOf(normalized);
            if (supersedes.size() > MAX_SUPERSEDES) {
                throw new IllegalArgumentException("supersedes count outside bound");
            }
            // List.copyOf, unlike Stream.toList, rejects a null ID
            supersedes = List.copyOf(supersedes.stream().distinct().toList());
        }
    }

    // endregion
}
