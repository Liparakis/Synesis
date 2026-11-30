package org.synesis.coordination.persistence;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.synesis.coordination.domain.identity.WireFormat;
import org.synesis.coordination.exception.CoordinationException;

/**
 * Wire form of {@link ReplicationMessage}, version 1: {@code "SRL1"}, a version byte, a kind byte and the fields
 * of that kind, big-endian. A pull names the log it wants since compatibility 8 (ADR-0098 step 4). Every length is checked before allocation and no byte may be left over. The layout
 * is in {@code docs/protocol/WIRE_FORMAT.md}.
 */
public final class ReplicationCodec {

    // region Constants

    /**
     * Magic number of a replication message, {@code SRL1}.
     */
    private static final int MAGIC = 0x53524C31;

    /**
     * Version of the message format that follows the magic number.
     */
    private static final int VERSION = 1;

    /**
     * Kind byte of {@link ReplicationMessage.Propose}.
     */
    private static final int PROPOSE = 1;

    /**
     * Kind byte of {@link ReplicationMessage.Pull}.
     */
    private static final int PULL = 2;

    /**
     * Kind byte of {@link ReplicationMessage.Notice}.
     */
    private static final int NOTICE = 3;

    /**
     * Kind byte of {@link ReplicationMessage.Heads}.
     */
    private static final int HEADS = 4;

    /**
     * Kind byte of {@link ReplicationMessage.ClaimSeen}.
     */
    private static final int CLAIM_SEEN = 5;

    /**
     * Kind byte of {@link ReplicationMessage.ClaimIntent}.
     */
    private static final int CLAIM_INTENT = 6;

    /**
     * Kind of a proposal outcome: accepted at a sequence.
     */
    private static final int ACCEPTED = 16;

    /**
     * Kind of a proposal outcome: the leader's head moved on.
     */
    private static final int HEAD_MOVED = 17;

    /**
     * Kind of a proposal outcome: refused with a code.
     */
    private static final int REFUSED = 18;

    /**
     * Kind of a proposal outcome: the leader could not be reached.
     */
    private static final int UNREACHABLE = 19;

    /**
     * Kind of a proposal outcome: the leader did not answer.
     */
    private static final int NO_ANSWER = 20;

    /**
     * Kind byte of {@link ReplicationMessage.Entries}.
     */
    private static final int ENTRIES = 21;

    /**
     * Kind byte of {@link ReplicationMessage.Noticed}.
     */
    private static final int NOTICED = 22;

    /**
     * Kind byte of {@link ReplicationMessage.HeadList}.
     */
    private static final int HEAD_LIST = 23;

    /**
     * Kind byte of {@link ReplicationMessage.ClaimAnswer}.
     */
    private static final int CLAIM_ANSWER = 24;

    // region Constructors

    /**
     * Holds only static codecs.
     */
    private ReplicationCodec() {
    }

    // region Public methods

    /**
     * Tells whether a payload is addressed to this protocol.
     *
     * @param payload candidate payload
     * @return true when it starts with the magic number
     */
    public static boolean looksLike(byte[] payload) {
        return payload != null && payload.length >= Integer.BYTES
                && (((payload[0] & 0xff) << 24) | ((payload[1] & 0xff) << 16) | ((payload[2] & 0xff) << 8)
                | (payload[3] & 0xff)) == MAGIC;
    }

    /**
     * Encodes a message.
     *
     * @param message the message
     * @return the bytes, at most {@link ReplicationMessage#MAX_BYTES}
     * @throws IllegalArgumentException when a field is out of its bound
     */
    public static byte[] encode(ReplicationMessage message) {
        byte[] encoded = WireFormat.encode(MAGIC, out -> {
            out.writeByte(VERSION);
            switch (message) {
                case ReplicationMessage.Propose propose -> {
                    out.writeByte(PROPOSE);
                    WireFormat.writeUuid(out, propose.project());
                    writeEntry(out, propose.event());
                }
                case ReplicationMessage.Pull pull -> {
                    out.writeByte(PULL);
                    WireFormat.writeUuid(out, pull.project());
                    writeNode(out, pull.log());
                    out.writeLong(pull.after());
                    out.writeInt(pull.maxEntries());
                    out.writeInt(pull.maxBytes());
                }
                case ReplicationMessage.Notice notice -> {
                    out.writeByte(NOTICE);
                    WireFormat.writeUuid(out, notice.project());
                    out.writeLong(notice.head());
                }
                case ReplicationMessage.Outcome outcome -> writeOutcome(out, outcome.outcome());
                case ReplicationMessage.Entries entries -> {
                    out.writeByte(ENTRIES);
                    out.writeShort(entries.entries().size());
                    for (byte[] entry : entries.entries()) {
                        writeEntry(out, entry);
                    }
                }
                case ReplicationMessage.Noticed noticed -> out.writeByte(NOTICED);
                case ReplicationMessage.Heads heads -> {
                    out.writeByte(HEADS);
                    WireFormat.writeUuid(out, heads.project());
                }
                case ReplicationMessage.ClaimSeen seen -> {
                    out.writeByte(CLAIM_SEEN);
                    WireFormat.writeUuid(out, seen.project());
                    writeEntry(out, seen.entry());
                }
                case ReplicationMessage.ClaimIntent intent -> {
                    out.writeByte(CLAIM_INTENT);
                    WireFormat.writeUuid(out, intent.project());
                    writeEntry(out, intent.intent());
                }
                case ReplicationMessage.ClaimAnswer answer -> {
                    byte[] code = answer.code().getBytes(StandardCharsets.UTF_8);
                    if (code.length > ReplicationMessage.MAX_CODE_BYTES) {
                        throw new IllegalArgumentException("claim answer code out of bounds");
                    }

                    out.writeByte(CLAIM_ANSWER);
                    out.writeByte(code.length);
                    out.write(code);
                }
                case ReplicationMessage.HeadList list -> {
                    if (list.heads().size() > ReplicationMessage.MAX_LOGS) {
                        throw new IllegalArgumentException("too many logs");
                    }

                    out.writeByte(HEAD_LIST);
                    out.writeShort(list.heads().size());
                    for (var head : new java.util.TreeMap<>(list.heads()).entrySet()) {
                        writeNode(out, head.getKey());
                        out.writeLong(head.getValue());
                    }
                }
            }
        });
        if (encoded.length > ReplicationMessage.MAX_BYTES) {
            throw new IllegalArgumentException("replication message exceeds bound");
        }

        return encoded;
    }

    /**
     * Decodes and strictly validates one message.
     *
     * @param bytes the encoded message
     * @return the message
     * @throws CoordinationException {@code REPLICATION_MESSAGE_INVALID} for a wrong magic, version or kind, a
     *                               length out of bounds, truncation, or a byte left over
     */
    public static ReplicationMessage decode(byte[] bytes) throws CoordinationException {
        if (bytes == null || bytes.length < 6 || bytes.length > ReplicationMessage.MAX_BYTES) {
            throw invalid(null);
        }

        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readInt() != MAGIC || in.readUnsignedByte() != VERSION) {
                throw invalid(null);
            }

            ReplicationMessage message = switch (in.readUnsignedByte()) {
                case PROPOSE -> new ReplicationMessage.Propose(WireFormat.readUuid(in), readEntry(in));
                case PULL -> new ReplicationMessage.Pull(WireFormat.readUuid(in), readNode(in), nonNegative(in.readLong()),
                        bounded(in.readInt(), 1, ReplicationMessage.MAX_ENTRIES),
                        bounded(in.readInt(), 1, ReplicationMessage.MAX_BYTES));
                case NOTICE -> new ReplicationMessage.Notice(WireFormat.readUuid(in), nonNegative(in.readLong()));
                case ACCEPTED -> outcome(new ProposalOutcome.Accepted(nonNegative(in.readLong())));
                case HEAD_MOVED -> outcome(new ProposalOutcome.HeadMoved(nonNegative(in.readLong())));
                case REFUSED -> outcome(new ProposalOutcome.Refused(readCode(in)));
                case UNREACHABLE -> outcome(new ProposalOutcome.Unreachable());
                case NO_ANSWER -> outcome(new ProposalOutcome.NoAnswer());
                case ENTRIES -> readEntries(in);
                case NOTICED -> new ReplicationMessage.Noticed();
                case HEADS -> new ReplicationMessage.Heads(WireFormat.readUuid(in));
                case CLAIM_SEEN -> new ReplicationMessage.ClaimSeen(WireFormat.readUuid(in), readEntry(in));
                case CLAIM_INTENT -> new ReplicationMessage.ClaimIntent(WireFormat.readUuid(in), readEntry(in));
                case CLAIM_ANSWER -> readClaimAnswer(in);
                case HEAD_LIST -> readHeads(in);
                default -> throw invalid(null);
            };
            if (in.available() != 0) {
                throw invalid(null);
            }

            return message;
        } catch (CoordinationException invalid) {
            throw invalid;
        } catch (IOException truncated) {
            throw invalid(truncated);
        }
    }

    // region Private helpers

    /**
     * Wraps a proposal outcome as a message.
     *
     * @param outcome the outcome
     * @return the message
     */
    private static ReplicationMessage outcome(ProposalOutcome outcome) {
        return new ReplicationMessage.Outcome(outcome);
    }

    /**
     * Writes a proposal outcome as its kind and fields.
     *
     * @param out     destination
     * @param outcome the outcome
     * @throws IOException when writing fails
     * @throws IllegalArgumentException when a refusal code is empty or too long
     */
    private static void writeOutcome(DataOutputStream out, ProposalOutcome outcome) throws IOException {
        switch (outcome) {
            case ProposalOutcome.Accepted accepted -> {
                out.writeByte(ACCEPTED);
                out.writeLong(accepted.sequence());
            }
            case ProposalOutcome.HeadMoved moved -> {
                out.writeByte(HEAD_MOVED);
                out.writeLong(moved.leaderHead());
            }
            case ProposalOutcome.Refused refused -> {
                var code = refused.code().getBytes(StandardCharsets.UTF_8);
                if (code.length == 0 || code.length > ReplicationMessage.MAX_CODE_BYTES) {
                    throw new IllegalArgumentException("refusal code out of bounds");
                }

                out.writeByte(REFUSED);
                out.writeByte(code.length);
                out.write(code);
            }
            case ProposalOutcome.Unreachable unreachable -> out.writeByte(UNREACHABLE);
            case ProposalOutcome.NoAnswer noAnswer -> out.writeByte(NO_ANSWER);
        }
    }

    /**
     * Writes one entry as its length and bytes.
     *
     * @param out   destination
     * @param entry the encoded entry
     * @throws IOException when writing fails
     * @throws IllegalArgumentException when the entry is empty or too long
     */
    private static void writeEntry(DataOutputStream out, byte[] entry) throws IOException {
        if (entry.length == 0 || entry.length > ReplicationMessage.MAX_ENTRY_BYTES) {
            throw new IllegalArgumentException("replicated entry out of bounds");
        }

        out.writeInt(entry.length);
        out.write(entry);
    }

    /**
     * Returns the one failure every malformed message gives.
     *
     * @param cause what was malformed, or null
     * @return {@code REPLICATION_MESSAGE_INVALID}
     */
    private static CoordinationException invalid(Throwable cause) {
        return cause == null ? new CoordinationException("REPLICATION_MESSAGE_INVALID")
                : new CoordinationException("REPLICATION_MESSAGE_INVALID", cause);
    }

    /**
     * Requires a number not to be negative.
     *
     * @param value the number
     * @return the number
     * @throws CoordinationException when it is negative
     */
    private static long nonNegative(long value) throws CoordinationException {
        if (value < 0) {
            throw invalid(null);
        }

        return value;
    }

    /**
     * Requires a length or count within bounds.
     *
     * @param value   the number
     * @param minimum the least allowed
     * @param maximum the most allowed
     * @return the number
     * @throws CoordinationException when it is out of bounds
     */
    private static int bounded(int value, int minimum, int maximum) throws CoordinationException {
        if (value < minimum || value > maximum) {
            throw invalid(null);
        }

        return value;
    }

    /**
     * Reads one entry written by {@link #writeEntry}.
     *
     * @param in source
     * @return the encoded entry
     * @throws IOException when it is out of bounds or truncated
     */
    private static byte[] readEntry(DataInputStream in) throws IOException {
        return exactly(in, bounded(in.readInt(), 1, ReplicationMessage.MAX_ENTRY_BYTES));
    }

    /**
     * Reads a refusal code.
     *
     * @param in source
     * @return the code
     * @throws IOException when it is out of bounds or truncated
     */
    private static String readCode(DataInputStream in) throws IOException {
        return readShortText(in, 1, ReplicationMessage.MAX_CODE_BYTES);
    }

    /**
     * Writes a node ID as its one-byte length and UTF-8 bytes.
     *
     * @param out  destination
     * @param node the node ID
     * @throws IOException when writing fails
     * @throws IllegalArgumentException when it is empty or too long
     */
    private static void writeNode(DataOutputStream out, String node) throws IOException {
        var bytes = node.getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0 || bytes.length > ReplicationMessage.MAX_NODE_BYTES) {
            throw new IllegalArgumentException("node ID out of bounds");
        }

        out.writeByte(bytes.length);
        out.write(bytes);
    }

    /**
     * Reads a node ID written by {@link #writeNode}.
     *
     * @param in source
     * @return the node ID
     * @throws IOException when it is out of bounds or truncated
     */
    private static String readNode(DataInputStream in) throws IOException {
        return readShortText(in, 1, ReplicationMessage.MAX_NODE_BYTES);
    }

    /**
     * Reads the answer to a claim question; an empty code means the claim stands.
     *
     * @param in source
     * @return the answer
     * @throws IOException when it is out of bounds or truncated
     */
    private static ReplicationMessage.ClaimAnswer readClaimAnswer(DataInputStream in) throws IOException {
        return new ReplicationMessage.ClaimAnswer(readShortText(in, 0, ReplicationMessage.MAX_CODE_BYTES));
    }

    /**
     * Reads UTF-8 text with a one-byte length.
     *
     * @param in      source
     * @param minimum the shortest allowed length
     * @param maximum the longest allowed length
     * @return the text
     * @throws IOException when the length is out of bounds or the text truncated
     */
    private static String readShortText(DataInputStream in, int minimum, int maximum) throws IOException {
        return new String(exactly(in, bounded(in.readUnsignedByte(), minimum, maximum)), StandardCharsets.UTF_8);
    }

    /**
     * Reads exactly a number of bytes.
     *
     * @param in     source
     * @param length how many
     * @return the bytes
     * @throws IOException when the input ends first
     */
    private static byte[] exactly(DataInputStream in, int length) throws IOException {
        var bytes = in.readNBytes(length);
        if (bytes.length != length) {
            throw invalid(null);
        }

        return bytes;
    }

    /**
     * Reads every log's head, refusing a log named twice.
     *
     * @param in source
     * @return the heads
     * @throws IOException when malformed
     */
    private static ReplicationMessage.HeadList readHeads(DataInputStream in) throws IOException {
        var count = bounded(in.readUnsignedShort(), 0, ReplicationMessage.MAX_LOGS);
        var heads = new LinkedHashMap<String, Long>();
        for (var index = 0; index < count; index++) {
            var node = readNode(in);
            if (heads.put(node, nonNegative(in.readLong())) != null) {
                throw invalid(null);
            }
        }
        return new ReplicationMessage.HeadList(heads);
    }

    /**
     * Reads a list of entries.
     *
     * @param in source
     * @return the entries
     * @throws IOException when malformed
     */
    private static ReplicationMessage.Entries readEntries(DataInputStream in) throws IOException {
        var count = bounded(in.readUnsignedShort(), 0, ReplicationMessage.MAX_ENTRIES);
        var entries = new ArrayList<byte[]>(count);
        for (var index = 0; index < count; index++) {
            entries.add(readEntry(in));
        }
        return new ReplicationMessage.Entries(List.copyOf(entries));
    }
}
