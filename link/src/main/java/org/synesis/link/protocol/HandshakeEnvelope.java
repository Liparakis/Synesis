package org.synesis.link.protocol;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Bounded control-stream envelope carrying one role proof and its transcript.
 *
 * <p>The envelope is transport-neutral. QUIC adapters must add their own stream framing and must not publish a session
 * from an envelope until the proof has been passed to the session authenticator.
 *
 * @since 1.0
 */
public final class HandshakeEnvelope {

    // region Constants

    /**
     * Maximum complete envelope size.
     */
    public static final int MAX_BYTES = 8_192;

    /**
     * The format marker, ASCII {@code SLH1}.
     */
    private static final int MAGIC = 0x534C4831;

    /**
     * The only supported format version.
     */
    private static final int VERSION = 1;

    /**
     * The failure message of an invalid nested field.
     */
    private static final String FIELD_MESSAGE = "invalid bounded envelope field";

    /**
     * Most protocol versions one envelope offers.
     */
    private static final int MAX_VERSIONS = 8;

    /**
     * The largest compatibility number, which the wire carries in two bytes.
     */
    private static final int MAX_COMPATIBILITY = 0xFFFF;

    /**
     * Offset of the compatibility number, after the magic and the format byte.
     */
    private static final int COMPATIBILITY_OFFSET = Integer.BYTES + Byte.BYTES;

    /**
     * Size of the fixed header: magic, format, compatibility, role and version count.
     */
    private static final int HEADER_BYTES = COMPATIBILITY_OFFSET + Short.BYTES + 2 * Byte.BYTES;

    // endregion

    // region Fields

    /**
     * The role of the proof's signer.
     */
    private final HandshakeRole role;

    /**
     * The compatibility number the sender states.
     */
    private final int compatibility;

    /**
     * Offered versions, distinct and highest first.
     */
    private final List<ProtocolVersion> supportedVersions;

    /**
     * The canonical transcript.
     */
    private final HandshakeTranscript transcript;

    /**
     * The signed role proof.
     */
    private final HandshakeProof proof;

    // endregion

    // region Constructors

    /**
     * Creates and bounds an envelope.
     *
     * @param role              proof role
     * @param compatibility     stated compatibility number
     * @param supportedVersions offered versions
     * @param transcript        canonical transcript
     * @param proof             signed role proof
     * @throws IllegalArgumentException when a value breaks a bound
     */
    private HandshakeEnvelope(HandshakeRole role, int compatibility, List<ProtocolVersion> supportedVersions, HandshakeTranscript transcript, HandshakeProof proof) {
        this.role = Objects.requireNonNull(role, "role");
        if (compatibility < 0 || compatibility > MAX_COMPATIBILITY) {
            throw new IllegalArgumentException("compatibility number must fit two bytes");
        }

        this.compatibility = compatibility;
        this.supportedVersions = normalizeVersions(supportedVersions);
        this.transcript = Objects.requireNonNull(transcript, "transcript");
        this.proof = Objects.requireNonNull(proof, "proof");
        if (encodedLength() > MAX_BYTES) {
            throw new IllegalArgumentException("handshake envelope exceeds supported bound");
        }
    }

    // endregion

    // region Factories

    /**
     * Creates a control envelope.
     *
     * @param role       proof role
     * @param transcript canonical transcript
     * @param proof      signed role proof
     * @return immutable envelope
     */
    public static HandshakeEnvelope create(HandshakeRole role, HandshakeTranscript transcript, HandshakeProof proof) {
        return create(role, List.of(transcript.version()), transcript, proof);
    }

    /**
     * Creates an envelope with an explicit supported-version offer.
     *
     * @param role              proof role
     * @param supportedVersions versions offered by this endpoint
     * @param transcript        canonical transcript using the selected version
     * @param proof             signed role proof
     * @return immutable envelope
     */
    public static HandshakeEnvelope create(HandshakeRole role, List<ProtocolVersion> supportedVersions, HandshakeTranscript transcript, HandshakeProof proof) {
        return create(role, LinkCompatibility.CURRENT, supportedVersions, transcript, proof);
    }

    /**
     * Creates an envelope that states a compatibility number other than this build's. Only the handshake's own tests
     * need this.
     *
     * @param role              proof role
     * @param compatibility     the compatibility number to state
     * @param supportedVersions versions offered by this endpoint
     * @param transcript        canonical transcript using the selected version
     * @param proof             signed role proof
     * @return immutable envelope
     */
    public static HandshakeEnvelope create(HandshakeRole role, int compatibility, List<ProtocolVersion> supportedVersions, HandshakeTranscript transcript, HandshakeProof proof) {
        return new HandshakeEnvelope(role, compatibility, supportedVersions, transcript, proof);
    }

    /**
     * Decodes and bounds-checks an envelope.
     *
     * @param encoded complete envelope bytes
     * @return decoded envelope
     * @throws IOException if framing or nested values are invalid
     */
    public static HandshakeEnvelope decode(byte[] encoded) throws IOException {
        Objects.requireNonNull(encoded, "encoded");
        if (encoded.length == 0 || encoded.length > MAX_BYTES) {
            throw new IOException("handshake envelope exceeds supported bound");
        }

        try (var input = new DataInputStream(new ByteArrayInputStream(encoded))) {
            if (input.readInt() != MAGIC || input.readUnsignedByte() != VERSION) {
                throw new IOException("unsupported handshake envelope");
            }

            var compatibility = input.readUnsignedShort();
            var roleCode = input.readUnsignedByte();
            var roles = HandshakeRole.values();
            if (roleCode >= roles.length) {
                throw new IOException("unknown handshake role");
            }

            var versionCount = input.readUnsignedByte();
            if (versionCount == 0 || versionCount > MAX_VERSIONS) {
                throw new IOException("invalid supported-version count");
            }

            var supportedVersions = new ArrayList<ProtocolVersion>(versionCount);
            for (var index = 0; index < versionCount; index++) {
                supportedVersions.add(new ProtocolVersion(input.readUnsignedByte(), input.readUnsignedByte()));
            }
            var transcriptBytes = CodecSupport.readBytes(input, HandshakeTranscript.MAX_BYTES, FIELD_MESSAGE);
            var proofBytes = CodecSupport.readBytes(input, HandshakeProof.MAX_BYTES, FIELD_MESSAGE);
            if (input.available() != 0) {
                throw new IOException("trailing handshake envelope bytes");
            }

            var value = create(roles[roleCode], compatibility, supportedVersions, HandshakeTranscript.decode(transcriptBytes), HandshakeProof.decode(proofBytes));
            CodecSupport.requireCanonical(encoded, value.encoded(), "non-canonical handshake envelope");
            return value;
        } catch (EOFException | IllegalArgumentException exception) {
            throw new IOException("malformed handshake envelope", exception);
        }
    }

    // endregion

    // region Public methods

    /**
     * Checks the fixed envelope magic before selecting the handshake parser.
     *
     * @param encoded bounded stream frame payload
     * @return whether the payload is an SLH1 handshake envelope candidate
     */
    public static boolean looksLike(byte[] encoded) {
        return encoded != null && encoded.length >= Integer.BYTES && ByteBuffer.wrap(encoded).getInt() == MAGIC;
    }

    /**
     * Reads the compatibility number of an envelope without parsing the rest. It sits right after the magic and the
     * format byte, a position no later layout may move.
     *
     * @param encoded bounded stream frame payload
     * @return the stated number, or -1 if the payload is not an envelope or is too short
     */
    public static int peekCompatibility(byte[] encoded) {
        return looksLike(encoded) && encoded.length >= COMPATIBILITY_OFFSET + Short.BYTES ? ByteBuffer.wrap(encoded).getShort(COMPATIBILITY_OFFSET) & 0xFFFF : -1;
    }

    /**
     * Returns canonical envelope bytes.
     *
     * @return fresh encoded bytes
     */
    public byte[] encoded() {
        try {
            var bytes = new ByteArrayOutputStream(encodedLength());
            try (var output = new DataOutputStream(bytes)) {
                output.writeInt(MAGIC);
                output.writeByte(VERSION);
                output.writeShort(compatibility);
                output.writeByte(role.ordinal());
                output.writeByte(supportedVersions.size());
                for (var version : supportedVersions) {
                    output.writeByte(version.major());
                    output.writeByte(version.minor());
                }
                CodecSupport.writeBytes(output, transcript.encoded());
                CodecSupport.writeBytes(output, proof.encoded());
            }
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new AssertionError("byte array output cannot fail", impossible);
        }
    }

    /**
     * Returns the envelope role.
     *
     * @return role
     */
    public HandshakeRole role() {
        return role;
    }

    /**
     * Returns the compatibility number the sender states.
     *
     * @return compatibility number
     */
    public int compatibility() {
        return compatibility;
    }

    /**
     * Returns the offered protocol versions in canonical order.
     *
     * @return immutable supported-version list
     */
    public List<ProtocolVersion> supportedVersions() {
        return supportedVersions;
    }

    /**
     * Returns the decoded transcript.
     *
     * @return transcript
     */
    public HandshakeTranscript transcript() {
        return transcript;
    }

    /**
     * Returns the decoded proof.
     *
     * @return proof
     */
    public HandshakeProof proof() {
        return proof;
    }

    // endregion

    // region Private helpers

    /**
     * Removes duplicate versions and orders them highest first.
     *
     * @param versions offered versions
     * @return the canonical list
     * @throws IllegalArgumentException when it is empty or longer than {@value #MAX_VERSIONS}
     */
    private static List<ProtocolVersion> normalizeVersions(List<ProtocolVersion> versions) {
        Objects.requireNonNull(versions, "supported versions");
        var normalized = versions.stream().distinct().sorted(Collections.reverseOrder()).toList();
        if (normalized.isEmpty() || normalized.size() > MAX_VERSIONS) {
            throw new IllegalArgumentException("supported-version list exceeds bounds");
        }

        return normalized;
    }

    /**
     * Returns the length of {@link #encoded()}: header, two bytes per version, and the two length-prefixed fields.
     *
     * @return the encoded length
     */
    private int encodedLength() {
        return HEADER_BYTES + 2 * supportedVersions.size() + Short.BYTES + transcript.encoded().length + Short.BYTES + proof.encoded().length;
    }

    // endregion
}
