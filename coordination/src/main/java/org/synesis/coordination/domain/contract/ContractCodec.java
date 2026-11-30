package org.synesis.coordination.domain.contract;

import static org.synesis.coordination.domain.identity.WireFormat.encode;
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

import org.synesis.coordination.domain.capability.CapabilityContract;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.identity.WireFormat;
import org.synesis.coordination.exception.CoordinationException;

/**
 * Canonical payloads of the contract events. Magic values prevent one payload from being decoded
 * as another.
 */
public final class ContractCodec {

    // region Constants

    /**
     * Magic number of a published revision, {@code SCP2}.
     */
    private static final int MAGIC_PUBLISHED = 0x53435032;

    /**
     * Magic number of a consumer's binding, {@code SCB2}.
     */
    private static final int MAGIC_BOUND = 0x53434232;

    /**
     * Magic number of a filed change request, {@code SCQ2}.
     */
    private static final int MAGIC_CHANGE_REQUESTED = 0x53435132;

    /**
     * Magic number of an owner's answer, {@code SCA2}.
     */
    private static final int MAGIC_CHANGE_ANSWERED = 0x53434132;

    /**
     * Magic number of a lane's end, {@code SCE2}.
     */
    private static final int MAGIC_LANE_ENDED = 0x53434532;

    /**
     * Longest text field, in UTF-8 bytes.
     */
    private static final int MAX_TEXT_BYTES = 16 * 1024;

    /**
     * Most entries one list field may hold.
     */
    private static final int MAX_LIST_ITEMS = 64;

    /**
     * Rule for the text fields, checked on both sides.
     */
    private static final WireFormat TEXT = WireFormat.bounded(MAX_TEXT_BYTES, true, "contract text bound", "truncated contract text").checkingWrites(MAX_TEXT_BYTES, "contract text bound");

    // region Constructors

    /**
     * Holds only static codecs.
     */
    private ContractCodec() {
    }

    // region Codecs

    /**
     * Encodes the publication of a contract revision.
     *
     * @param record the revision as published
     * @return canonical event payload
     */
    public static byte[] encodePublished(ContractRecord record) {
        return encode(MAGIC_PUBLISHED, out -> {
            writeUuid(out, record.contractId());
            writeUuid(out, record.ownerLineageId());
            out.writeLong(record.revision());
            writeList(out, record.paths().stream().map(ResourceSelector::encode).toList());
            var terms = record.terms();
            TEXT.writeText(out, terms.purpose());
            TEXT.writeText(out, terms.inputs());
            TEXT.writeText(out, terms.output());
            writeList(out, terms.requiredBehavior());
            TEXT.writeText(out, terms.errorSemantics());
            TEXT.writeText(out, terms.sideEffects());
            TEXT.writeText(out, terms.invariants());
            TEXT.writeText(out, terms.compatibility());
            TEXT.writeText(out, terms.performance());
            TEXT.writeText(out, terms.concurrency());
            writeList(out, terms.acceptanceTests());
        });
    }

    /**
     * Decodes a payload written by {@link #encodePublished}.
     *
     * @param encoded the payload
     * @return the revision, active
     * @throws IOException when the payload is malformed
     */
    static ContractRecord decodePublished(byte[] encoded) throws IOException {
        return decode(encoded, MAGIC_PUBLISHED, in -> {
            var contractId = readUuid(in);
            var ownerLineageId = readUuid(in);
            var revision = in.readLong();
            var paths = new ArrayList<ResourceSelector>();
            for (var path : readList(in)) {
                paths.add(ResourceSelector.parse(path).orElseThrow(() -> new CoordinationException("contract path")));
            }
            var purpose = TEXT.readText(in);
            var inputs = TEXT.readText(in);
            var output = TEXT.readText(in);
            var requiredBehavior = readList(in);
            var errorSemantics = TEXT.readText(in);
            var sideEffects = TEXT.readText(in);
            var invariants = TEXT.readText(in);
            var compatibility = TEXT.readText(in);
            var performance = TEXT.readText(in);
            var concurrency = TEXT.readText(in);
            var acceptanceTests = readList(in);
            return new ContractRecord(contractId, ownerLineageId, revision, paths,
                    new CapabilityContract(purpose, inputs, output, requiredBehavior, errorSemantics, sideEffects, invariants, compatibility, performance, concurrency, acceptanceTests),
                    ContractRecord.State.ACTIVE);
        });
    }

    /**
     * Encodes a consumer's binding to one revision of a contract.
     *
     * @param binding the binding
     * @return canonical event payload
     */
    public static byte[] encodeBound(ContractBinding binding) {
        return encode(MAGIC_BOUND, out -> {
            TEXT.writeText(out, binding.handle());
            writeUuid(out, binding.contractId());
            out.writeLong(binding.revision());
        });
    }

    /**
     * Decodes a payload written by {@link #encodeBound}.
     *
     * @param encoded the payload
     * @return the binding
     * @throws IOException when the payload is malformed
     */
    static ContractBinding decodeBound(byte[] encoded) throws IOException {
        return decode(encoded, MAGIC_BOUND, in -> new ContractBinding(TEXT.readText(in), readUuid(in), in.readLong()));
    }

    /**
     * Encodes the filing of a change request.
     *
     * @param request the open request
     * @return canonical event payload
     */
    public static byte[] encodeChangeRequested(ContractChangeRequest request) {
        return encode(MAGIC_CHANGE_REQUESTED, out -> {
            writeUuid(out, request.id());
            writeUuid(out, request.ownerLineageId());
            TEXT.writeText(out, request.path().encode());
            writeUuid(out, request.filerLineageId());
            TEXT.writeText(out, request.need());
            out.writeLong(request.baseRevision());
        });
    }

    /**
     * Decodes a payload written by {@link #encodeChangeRequested}.
     *
     * @param encoded the payload
     * @return the open request
     * @throws IOException when the payload is malformed
     */
    static ContractChangeRequest decodeChangeRequested(byte[] encoded) throws IOException {
        return decode(encoded, MAGIC_CHANGE_REQUESTED, in -> {
            var id = readUuid(in);
            var ownerLineageId = readUuid(in);
            var path = ResourceSelector.parse(TEXT.readText(in)).orElseThrow(() -> new CoordinationException("change request path"));
            return ContractChangeRequest.open(id, ownerLineageId, path, readUuid(in), TEXT.readText(in), in.readLong());
        });
    }

    /**
     * Encodes the owner's answer to one change request.
     *
     * @param id       change request identifier
     * @param answer   {@code ACCEPTED} or {@code DECLINED}
     * @param revision revision that covers the need, or zero when declined
     * @param reason   why it was declined, or empty
     * @return canonical event payload
     */
    public static byte[] encodeChangeAnswered(UUID id, ContractChangeRequest.State answer, long revision, String reason) {
        return encode(MAGIC_CHANGE_ANSWERED, out -> {
            writeUuid(out, id);
            TEXT.writeText(out, answer.name());
            out.writeLong(revision);
            TEXT.writeText(out, reason == null ? "" : reason);
        });
    }

    /**
     * Decodes a payload written by {@link #encodeChangeAnswered}.
     *
     * @param encoded the payload
     * @return the answer
     * @throws IOException when the payload is malformed or names an unknown state
     */
    static ChangeAnswer decodeChangeAnswered(byte[] encoded) throws IOException {
        return decode(encoded, MAGIC_CHANGE_ANSWERED, in -> new ChangeAnswer(readUuid(in), ContractChangeRequest.State.valueOf(TEXT.readText(in)), in.readLong(), TEXT.readText(in)));
    }

    /**
     * Encodes the end of a lane, for the contracts it owned and the change requests it filed.
     *
     * @param lineageId  authority lineage of the lane that ended
     * @param integrated whether the lane's work is in the control branch
     * @return canonical event payload
     */
    public static byte[] encodeLaneEnded(UUID lineageId, boolean integrated) {
        return encode(MAGIC_LANE_ENDED, out -> {
            writeUuid(out, lineageId);
            out.writeBoolean(integrated);
        });
    }

    /**
     * Decodes a payload written by {@link #encodeLaneEnded}.
     *
     * @param encoded the payload
     * @return the end of the lane
     * @throws IOException when the payload is malformed
     */
    static LaneEnded decodeLaneEnded(byte[] encoded) throws IOException {
        return decode(encoded, MAGIC_LANE_ENDED, in -> new LaneEnded(readUuid(in), in.readBoolean()));
    }

    // region Private helpers

    /**
     * Writes a list as its count followed by its entries.
     *
     * @param out    destination
     * @param values the list
     * @throws IOException when an entry exceeds the text bound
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
     * @return the entries
     * @throws IOException when the count is out of bounds or an entry is malformed
     */
    private static List<String> readList(DataInputStream in) throws IOException {
        var count = in.readInt();
        if (count < 0 || count > MAX_LIST_ITEMS) {
            throw new CoordinationException("contract list bound");
        }

        var values = new ArrayList<String>(count);
        for (var index = 0; index < count; index++) {
            values.add(TEXT.readText(in));
        }
        return values;
    }

    /**
     * Decodes one payload: checks its magic number, reads its fields, and refuses trailing bytes.
     *
     * @param <T>     decoded type
     * @param encoded the payload
     * @param magic   the magic number it must start with
     * @param fields  reader of the fields after the magic number
     * @return the decoded value
     * @throws IOException when the payload is malformed
     */
    private static <T> T decode(byte[] encoded, int magic, Fields<T> fields) throws IOException {
        try {
            var in = new DataInputStream(new ByteArrayInputStream(encoded));
            if (in.readInt() != magic) {
                throw new CoordinationException("contract payload format");
            }

            var value = fields.read(in);
            if (in.available() != 0) {
                throw new CoordinationException("trailing contract payload bytes");
            }

            return value;
        } catch (RuntimeException | EOFException failure) {
            throw new CoordinationException("malformed contract payload", failure);
        }
    }

    // region Nested types

    /**
     * Reads the fields of one payload after its magic number.
     *
     * @param <T> decoded type
     */
    @FunctionalInterface
    private interface Fields<T> {

        /**
         * Reads the fields.
         *
         * @param in source positioned after the magic number
         * @return the decoded value
         * @throws IOException when a field is malformed
         */
        T read(DataInputStream in) throws IOException;
    }

    /**
     * The end of a lane, as the contract projection reads it.
     *
     * @param lineageId  authority lineage of the lane
     * @param integrated whether the lane's work is in the control branch
     */
    record LaneEnded(UUID lineageId, boolean integrated) {
    }

    /**
     * The owner's answer to one change request.
     *
     * @param id       change request identifier
     * @param answer   how it was answered
     * @param revision revision that covers the need, or zero
     * @param reason   why it was declined, or empty
     */
    record ChangeAnswer(UUID id, ContractChangeRequest.State answer, long revision, String reason) {
    }
}
