package org.synesis.coordination.persistence;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.synesis.coordination.domain.identity.WireFormat;
import org.synesis.coordination.exception.CoordinationException;

/**
 * Wire form of {@link CodeTransferMessage}, version 1: {@code "SCX1"}, a version byte, a kind byte and the fields
 * of that kind, big-endian. Every length is checked before allocation, every field against its bound (by the
 * message's own constructor), and no byte may be left over. The layout is in {@code docs/protocol/WIRE_FORMAT.md}.
 */
public final class CodeTransferCodec {

    // region Constants

    /**
     * Magic number of a code transfer message, {@code SCX1}.
     */
    private static final int MAGIC = 0x53435831;

    /**
     * Version of the message format that follows the magic number.
     */
    private static final int VERSION = 1;

    /**
     * Kind byte of {@link CodeTransferMessage.Want}.
     */
    private static final int WANT = 1;

    /**
     * Kind byte of {@link CodeTransferMessage.Chunk}.
     */
    private static final int CHUNK = 2;

    /**
     * Kind byte of {@link CodeTransferMessage.Fetch}.
     */
    private static final int FETCH = 3;

    /**
     * Kind byte of {@link CodeTransferMessage.Piece}.
     */
    private static final int PIECE = 16;

    /**
     * Kind byte of {@link CodeTransferMessage.ChunkData}.
     */
    private static final int CHUNK_DATA = 17;

    /**
     * Kind byte of {@link CodeTransferMessage.Unavailable}.
     */
    private static final int UNAVAILABLE = 18;

    /**
     * Kind byte of {@link CodeTransferMessage.Fetched}.
     */
    private static final int FETCHED = 19;

    /**
     * Length of a chunk's SHA-256 digest.
     */
    private static final int SHA256_BYTES = 32;

    /**
     * A full lowercase Git object ID, SHA-1 or SHA-256.
     */
    private static final Pattern COMMIT_ID = Pattern.compile("[0-9a-f]{40}|[0-9a-f]{64}");

    /**
     * A piece's identifier: 64 lowercase hexadecimal digits.
     */
    private static final Pattern PIECE_ID = Pattern.compile("[0-9a-f]{64}");

    /**
     * A branch name that cannot be read as a Git option or a path that climbs out.
     */
    private static final Pattern BRANCH = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/-]{0,254}");

    // region Constructors

    /**
     * Holds only static codecs.
     */
    private CodeTransferCodec() {
    }

    // region Public methods

    /**
     * Tells whether text is a full commit ID: 40 (SHA-1) or 64 (SHA-256) lowercase hexadecimal digits.
     *
     * @param value candidate text
     * @return true for a full commit ID
     */
    public static boolean isCommitId(String value) {
        return value != null && COMMIT_ID.matcher(value).matches();
    }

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
     * @return the bytes, at most {@link CodeTransferMessage#MAX_BYTES}, which every message within its bounds fits
     */
    public static byte[] encode(CodeTransferMessage message) {
        return WireFormat.encode(MAGIC, out -> {
            out.writeByte(VERSION);
            switch (message) {
                case CodeTransferMessage.Want want -> {
                    out.writeByte(WANT);
                    WireFormat.writeUuid(out, want.project());
                    writeText(out, want.wanted());
                    out.writeShort(want.have().size());
                    for (var have : want.have()) {
                        writeText(out, have);
                    }
                }
                case CodeTransferMessage.Chunk chunk -> {
                    out.writeByte(CHUNK);
                    WireFormat.writeUuid(out, chunk.project());
                    writeText(out, chunk.pieceId());
                    out.writeInt(chunk.index());
                }
                case CodeTransferMessage.Fetch fetch -> {
                    out.writeByte(FETCH);
                    WireFormat.writeUuid(out, fetch.project());
                    writeText(out, fetch.wanted());
                }
                case CodeTransferMessage.Fetched fetched -> {
                    out.writeByte(FETCHED);
                    writeText(out, fetched.commit());
                }
                case CodeTransferMessage.Piece piece -> {
                    out.writeByte(PIECE);
                    writeText(out, piece.pieceId());
                    out.writeLong(piece.totalBytes());
                    out.writeInt(piece.chunkCount());
                    writeText(out, piece.tip());
                    writeText(out, piece.target());
                    writeText(out, piece.branch());
                }
                case CodeTransferMessage.ChunkData data -> {
                    out.writeByte(CHUNK_DATA);
                    out.writeInt(data.index());
                    out.writeInt(data.bytes().length);
                    out.write(data.bytes());
                    out.write(data.sha256());
                }
                case CodeTransferMessage.Unavailable unavailable -> {
                    out.writeByte(UNAVAILABLE);
                    writeText(out, unavailable.code());
                }
            }
        });
    }

    /**
     * Decodes and strictly validates one message.
     *
     * @param bytes the encoded message
     * @return the message
     * @throws CoordinationException {@code CODE_TRANSFER_MESSAGE_INVALID} for a wrong magic, version or kind, a
     *                               field out of its bound, truncation, or a byte left over
     */
    public static CodeTransferMessage decode(byte[] bytes) throws CoordinationException {
        if (bytes == null || bytes.length < 6 || bytes.length > CodeTransferMessage.MAX_BYTES) {
            throw invalid(null);
        }

        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readInt() != MAGIC || in.readUnsignedByte() != VERSION) {
                throw invalid(null);
            }

            CodeTransferMessage message = switch (in.readUnsignedByte()) {
                case WANT -> new CodeTransferMessage.Want(WireFormat.readUuid(in), readText(in), readHaves(in));
                case CHUNK -> new CodeTransferMessage.Chunk(WireFormat.readUuid(in), readText(in), in.readInt());
                case PIECE -> new CodeTransferMessage.Piece(readText(in), in.readLong(), in.readInt(), readText(in),
                        readText(in), readText(in));
                case CHUNK_DATA -> new CodeTransferMessage.ChunkData(in.readInt(), readChunk(in),
                        exactly(in, SHA256_BYTES));
                case UNAVAILABLE -> new CodeTransferMessage.Unavailable(readText(in));
                case FETCH -> new CodeTransferMessage.Fetch(WireFormat.readUuid(in), readText(in));
                case FETCHED -> new CodeTransferMessage.Fetched(readText(in));
                default -> throw invalid(null);
            };
            if (in.available() != 0) {
                throw invalid(null);
            }

            return message;
        } catch (CoordinationException invalid) {
            throw invalid;
        } catch (IOException | IllegalArgumentException malformed) {
            throw invalid(malformed);
        }
    }

    /**
     * Tells whether text can be the short name of a branch a peer reports: none (empty), or a name of letters,
     * digits, {@code . _ / -} that starts with a letter or digit and that Git's ref-name rules admit as far as a
     * pattern can tell. A receiver still asks Git ({@code check-ref-format}) before it creates the branch.
     *
     * @param value candidate text
     * @return true when it is empty or such a name
     */
    public static boolean isBranchName(String value) {
        return value != null && (value.isEmpty() || BRANCH.matcher(value).matches() && !value.contains("..")
                && !value.contains("//") && !value.endsWith("/") && !value.endsWith(".") && !value.endsWith(".lock"));
    }

    // region Package methods

    /** Refuses a field outside its bound; each message's constructor calls it. */
    static void require(boolean withinBounds) {
        if (!withinBounds) {
            throw new IllegalArgumentException("code transfer message field out of bounds");
        }
    }

    /**
     * Tells whether a text is a piece identifier.
     *
     * @param value the text, or null
     * @return true for 64 lowercase hexadecimal digits
     */
    static boolean isPieceId(String value) {
        return value != null && PIECE_ID.matcher(value).matches();
    }

    /**
     * Tells whether a text is present and 1 to {@code maxBytes} bytes long in UTF-8.
     *
     * @param value    the text, or null
     * @param maxBytes the longest allowed
     * @return whether it fits
     */
    static boolean fits(String value, int maxBytes) {
        if (value == null) {
            return false;
        }

        int length = value.getBytes(StandardCharsets.UTF_8).length;
        return length >= 1 && length <= maxBytes;
    }

    // region Private helpers

    /**
     * Writes text as its one-byte length and UTF-8 bytes; callers have checked it fits.
     *
     * @param out   destination
     * @param value the text
     * @throws IOException when writing fails
     */
    private static void writeText(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeByte(bytes.length);
        out.write(bytes);
    }

    /**
     * Reads text written by {@link #writeText}.
     *
     * @param in source
     * @return the text
     * @throws IOException when it is truncated
     */
    private static String readText(DataInputStream in) throws IOException {
        return new String(exactly(in, in.readUnsignedByte()), StandardCharsets.UTF_8);
    }

    /**
     * Reads the commits a requester already has.
     *
     * @param in source
     * @return the commits
     * @throws IOException when there are too many or one is truncated
     */
    private static List<String> readHaves(DataInputStream in) throws IOException {
        var count = in.readUnsignedShort();
        if (count > CodeTransferMessage.MAX_HAVES) {
            throw invalid(null);
        }

        var haves = new ArrayList<String>(count);
        for (int index = 0; index < count; index++) {
            haves.add(readText(in));
        }
        return List.copyOf(haves);
    }

    /**
     * Reads one chunk's bytes.
     *
     * @param in source
     * @return the bytes
     * @throws IOException when the length is out of bounds or the bytes truncated
     */
    private static byte[] readChunk(DataInputStream in) throws IOException {
        var length = in.readInt();
        if (length < 1 || length > CodeTransferMessage.CHUNK_BYTES) {
            throw invalid(null);
        }

        return exactly(in, length);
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
        byte[] bytes = in.readNBytes(length);
        if (bytes.length != length) {
            throw invalid(null);
        }

        return bytes;
    }

    /**
     * Returns the one failure every malformed message gives.
     *
     * @param cause what was malformed, or null
     * @return {@code CODE_TRANSFER_MESSAGE_INVALID}
     */
    private static CoordinationException invalid(Throwable cause) {
        return cause == null ? new CoordinationException("CODE_TRANSFER_MESSAGE_INVALID")
                : new CoordinationException("CODE_TRANSFER_MESSAGE_INVALID", cause);
    }
}
