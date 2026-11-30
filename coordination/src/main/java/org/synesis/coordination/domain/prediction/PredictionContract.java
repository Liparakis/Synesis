package org.synesis.coordination.domain.prediction;

import static org.synesis.coordination.domain.identity.WireFormat.encode;
import static org.synesis.coordination.domain.identity.WireFormat.readUuid;
import static org.synesis.coordination.domain.identity.WireFormat.writeUuid;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.synesis.coordination.domain.identity.NodeId;
import org.synesis.coordination.domain.identity.PredictionId;
import org.synesis.coordination.domain.identity.ProjectId;
import org.synesis.coordination.domain.identity.SupervisorId;
import org.synesis.coordination.domain.identity.WireFormat;
import org.synesis.coordination.domain.identity.WorkerId;
import org.synesis.coordination.exception.CoordinationArgumentException;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.exception.CoordinationNullException;

/**
 * Immutable, bounded description of the capability a requester predicts. Text is canonicalized as strict UTF-8 and the
 * encoded contract is safe to sign and persist.
 *
 * @param predictionId          prediction identifier
 * @param projectId             project identifier
 * @param requesterNodeId       requester node identifier
 * @param requesterSupervisorId requester supervisor identifier
 * @param requesterWorkerId     requester worker identifier
 * @param requestingTaskId      requesting task identifier
 * @param owningCapability      semantic capability name
 * @param ownerNodeId           owner node identifier
 * @param ownerSupervisorId     owner supervisor identifier
 * @param protectedScopes       protected scope names
 * @param baseProjectSequence   project sequence used as the base
 * @param baseCommit            base commit identifier
 * @param baseScopeHashes       scope hashes used as the base
 * @param ownerIntentVersion    owner intent version
 * @param purpose               capability purpose
 * @param inputs                input contract
 * @param outputs               output contract
 * @param behavior              behavior contract
 * @param errorSemantics        error contract
 * @param sideEffects           side-effect contract
 * @param invariants            invariants
 * @param compatibility         compatibility requirements
 * @param performance           performance requirements
 * @param concurrency           concurrency requirements
 * @param acceptanceTests       acceptance tests
 * @param confidence            confidence score
 * @param speculationRisk       speculation risk score
 * @param expiresAtEpochMillis  expiry timestamp
 */
@SuppressWarnings("DuplicatedCode")
public record PredictionContract(UUID predictionId, UUID projectId, String requesterNodeId,
                                 String requesterSupervisorId, String requesterWorkerId, UUID requestingTaskId,
                                 String owningCapability, String ownerNodeId, String ownerSupervisorId,
                                 List<String> protectedScopes, long baseProjectSequence, String baseCommit,
                                 List<String> baseScopeHashes, long ownerIntentVersion, String purpose, String inputs,
                                 String outputs, String behavior, String errorSemantics, String sideEffects,
                                 String invariants, String compatibility, String performance, String concurrency,
                                 List<String> acceptanceTests, int confidence, int speculationRisk,
                                 long expiresAtEpochMillis) {

    // region Constants

    /**
     * Maximum encoded contract size.
     */
    static final int MAX_ENCODED_BYTES = 64 * 1024;

    /**
     * Magic number of an encoded contract, {@code SCP1}.
     */
    private static final int MAGIC = 0x53435031;

    /**
     * Version of the encoded form, written as one byte after the magic number.
     */
    private static final int FORMAT_VERSION = 1;

    /**
     * Longest text field, in UTF-8 bytes.
     */
    private static final int MAX_TEXT_BYTES = 8 * 1024;

    /**
     * Rule for the contract's text fields.
     */
    private static final WireFormat TEXT = WireFormat.bounded(MAX_TEXT_BYTES, false, "text bound", "truncated text");

    /**
     * Most entries one list field may hold.
     */
    private static final int MAX_LIST_ENTRIES = 128;

    /**
     * Highest confidence or risk score; scores are percentages.
     */
    private static final int MAX_SCORE = 100;

    // region Constructors

    /**
     * Validates identities, bounds, and deterministic collection ordering.
     */
    public PredictionContract {
        CoordinationNullException.requireNonNull(predictionId, "prediction ID");
        CoordinationNullException.requireNonNull(projectId, "project ID");
        requireText(requesterNodeId, "requester node ID");
        requireText(requesterSupervisorId, "requester supervisor ID");
        requireText(requesterWorkerId, "requester worker ID");
        CoordinationNullException.requireNonNull(requestingTaskId, "requesting task ID");
        requireText(owningCapability, "owning capability");
        requireText(ownerNodeId, "owner node ID");
        requireText(ownerSupervisorId, "owner supervisor ID");
        protectedScopes = boundedList(protectedScopes, "protected scopes");
        baseScopeHashes = boundedList(baseScopeHashes, "base scope hashes");
        requireText(baseCommit, "base commit");
        requireText(purpose, "purpose");
        requireText(inputs, "inputs");
        requireText(outputs, "outputs");
        requireText(behavior, "behavior");
        requireText(errorSemantics, "error semantics");
        requireText(sideEffects, "side effects");
        requireText(invariants, "invariants");
        requireText(compatibility, "compatibility");
        requireText(performance, "performance");
        requireText(concurrency, "concurrency");
        acceptanceTests = boundedList(acceptanceTests, "acceptance tests");
        if (baseProjectSequence < 0 || ownerIntentVersion < 0 || expiresAtEpochMillis < 0) {
            throw new CoordinationArgumentException("sequence, version, and expiry must be non-negative");
        }

        if (confidence < 0 || confidence > MAX_SCORE || speculationRisk < 0 || speculationRisk > MAX_SCORE) {
            throw new CoordinationArgumentException("confidence and risk must be between 0 and 100");
        }
    }

    // region Public methods

    /**
     * Decodes one bounded canonical contract.
     *
     * @param encoded canonical contract bytes
     * @return decoded contract
     * @throws IOException when the bytes are malformed or unsupported
     */
    public static PredictionContract decode(byte[] encoded) throws IOException {
        CoordinationNullException.requireNonNull(encoded, "encoded contract");
        if (encoded.length > MAX_ENCODED_BYTES) {
            throw new CoordinationException("contract exceeds bound");
        }

        try {
            return readCanonicalPayload(encoded);
        } catch (RuntimeException | EOFException failure) {
            throw new CoordinationException("malformed prediction contract", failure);
        }
    }

    /**
     * Returns the prediction stream identity.
     *
     * @return the prediction
     */
    public PredictionId predictionIdentity() {
        return new PredictionId(predictionId);
    }

    /**
     * Returns the project identity.
     *
     * @return the project
     */
    public ProjectId projectIdentity() {
        return new ProjectId(projectId);
    }

    /**
     * Returns the requester node identity.
     *
     * @return the requester node
     */
    public NodeId requesterNode() {
        return new NodeId(requesterNodeId);
    }

    /**
     * Returns the requester supervisor identity.
     *
     * @return the requester supervisor
     */
    public SupervisorId requesterSupervisor() {
        return new SupervisorId(requesterSupervisorId);
    }

    /**
     * Returns the requester worker identity.
     *
     * @return the requester worker
     */
    public WorkerId requesterWorker() {
        return new WorkerId(requesterWorkerId);
    }

    /**
     * Returns the owner node identity.
     *
     * @return the owner node
     */
    public NodeId ownerNode() {
        return new NodeId(ownerNodeId);
    }

    /**
     * Returns the owner supervisor identity.
     *
     * @return the owner supervisor
     */
    public SupervisorId ownerSupervisor() {
        return new SupervisorId(ownerSupervisorId);
    }

    /**
     * Returns deterministic UTF-8 bytes suitable for signing.
     *
     * @return canonical encoded contract
     * @throws CoordinationArgumentException when the encoded contract exceeds {@link #MAX_ENCODED_BYTES}
     */
    public byte[] encoded() {
        var encoded = encode(MAGIC, out -> {
            out.writeByte(FORMAT_VERSION);
            writeUuid(out, predictionId);
            writeUuid(out, projectId);
            String[] values = {requesterNodeId, requesterSupervisorId, requesterWorkerId, owningCapability, ownerNodeId,
                    ownerSupervisorId, baseCommit, purpose, inputs, outputs, behavior, errorSemantics, sideEffects,
                    invariants, compatibility, performance, concurrency};
            for (var value : values) {
                TEXT.writeText(out, value);
            }
            writeUuid(out, requestingTaskId);
            writeList(out, protectedScopes);
            out.writeLong(baseProjectSequence);
            writeList(out, baseScopeHashes);
            out.writeLong(ownerIntentVersion);
            writeList(out, acceptanceTests);
            out.writeInt(confidence);
            out.writeInt(speculationRisk);
            out.writeLong(expiresAtEpochMillis);
        });
        if (encoded.length > MAX_ENCODED_BYTES) {
            throw new CoordinationArgumentException("contract exceeds bound");
        }

        return encoded;
    }

    // region Private helpers

    /**
     * Reads the canonical contract fields after the public decoder checks the input bound.
     *
     * @param encoded canonical contract bytes
     * @return decoded contract
     * @throws IOException when the header or field sequence is malformed
     */
    private static PredictionContract readCanonicalPayload(byte[] encoded) throws IOException {
        var in = new DataInputStream(new ByteArrayInputStream(encoded));
        if (in.readInt() != MAGIC || in.readUnsignedByte() != FORMAT_VERSION) {
            throw new CoordinationException("unsupported contract format");
        }

        var predictionId = readUuid(in);
        var projectId = readUuid(in);
        var requesterNodeId = TEXT.readText(in);
        var requesterSupervisorId = TEXT.readText(in);
        var requesterWorkerId = TEXT.readText(in);
        var owningCapability = TEXT.readText(in);
        var ownerNodeId = TEXT.readText(in);
        var ownerSupervisorId = TEXT.readText(in);
        var baseCommit = TEXT.readText(in);
        var purpose = TEXT.readText(in);
        var inputs = TEXT.readText(in);
        var outputs = TEXT.readText(in);
        var behavior = TEXT.readText(in);
        var errorSemantics = TEXT.readText(in);
        var sideEffects = TEXT.readText(in);
        var invariants = TEXT.readText(in);
        var compatibility = TEXT.readText(in);
        var performance = TEXT.readText(in);
        var concurrency = TEXT.readText(in);
        var requestingTaskId = readUuid(in);
        var protectedScopes = readList(in);
        var baseProjectSequence = in.readLong();
        var baseScopeHashes = readList(in);
        var ownerIntentVersion = in.readLong();
        var acceptanceTests = readList(in);
        var confidence = in.readInt();
        var speculationRisk = in.readInt();
        var expiresAtEpochMillis = in.readLong();
        if (in.available() != 0) {
            throw new CoordinationException("trailing contract bytes");
        }

        return new PredictionContract(predictionId,
                projectId,
                requesterNodeId,
                requesterSupervisorId,
                requesterWorkerId,
                requestingTaskId,
                owningCapability,
                ownerNodeId,
                ownerSupervisorId,
                protectedScopes,
                baseProjectSequence,
                baseCommit,
                baseScopeHashes,
                ownerIntentVersion,
                purpose,
                inputs,
                outputs,
                behavior,
                errorSemantics,
                sideEffects,
                invariants,
                compatibility,
                performance,
                concurrency,
                acceptanceTests,
                confidence,
                speculationRisk,
                expiresAtEpochMillis);
    }

    /**
     * Copies a list after checking its maximum size and validating each bounded value.
     *
     * @param values the list
     * @param label  name of the list in failure messages
     * @return an immutable copy
     * @throws CoordinationArgumentException when the list is too long or an entry is blank or too long
     */
    private static List<String> boundedList(List<String> values, String label) {
        CoordinationNullException.requireNonNull(values, label);
        if (values.size() > MAX_LIST_ENTRIES) {
            throw new CoordinationArgumentException(label + " exceed bound");
        }

        var copy = List.copyOf(values);
        copy.forEach(value -> requireText(value, label + " entry"));
        return copy;
    }

    /**
     * Checks that a text value is present, not blank, and within {@link #MAX_TEXT_BYTES}.
     *
     * @param value the text
     * @param label name of the value in the failure message
     * @throws CoordinationArgumentException when the text is blank or too long
     */
    private static void requireText(String value, String label) {
        CoordinationNullException.requireNonNull(value, label);
        if (value.isBlank() || value.getBytes(StandardCharsets.UTF_8).length > MAX_TEXT_BYTES) {
            throw new CoordinationArgumentException(label + " is empty or exceeds bound");
        }
    }

    /**
     * Writes a list as its count followed by its entries.
     *
     * @param out    destination
     * @param values the list
     * @throws IOException when writing fails
     */
    private static void writeList(DataOutputStream out, List<String> values) throws IOException {
        out.writeInt(values.size());
        for (var value : values) {
            TEXT.writeText(out, value);
        }
    }

    /**
     * Reads a list written by {@link #writeList}.
     *
     * @param in source
     * @return an immutable list
     * @throws IOException when the count is out of bounds or an entry is malformed
     */
    private static List<String> readList(DataInputStream in) throws IOException {
        var count = in.readInt();
        if (count < 0 || count > MAX_LIST_ENTRIES) {
            throw new CoordinationException("list bound");
        }

        var values = new ArrayList<String>(count);
        for (var index = 0; index < count; index++) {
            values.add(TEXT.readText(in));
        }
        return List.copyOf(values);
    }
}
