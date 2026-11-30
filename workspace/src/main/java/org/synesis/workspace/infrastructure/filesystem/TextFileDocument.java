package org.synesis.workspace.infrastructure.filesystem;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.synesis.workspace.infrastructure.digest.Sha256;

/**
 * Loss-aware UTF-8 text document separating raw storage from provider-facing text.
 *
 * <p>Revisions are derived from the original bytes. Logical content always uses LF separators, while successful
 * writes restore the document's original newline and BOM policy. Mixed newline files are readable but are
 * conservatively not writable, because no single style would restore them.
 */
public final class TextFileDocument {

    // region Constants

    /**
     * The UTF-8 byte order mark.
     */
    private static final byte[] UTF8_BOM = {(byte) 0xef, (byte) 0xbb, (byte) 0xbf};

    // endregion

    // region Fields

    /**
     * The exact bytes read from storage, from which the revision is derived.
     */
    private final byte[] rawBytes;

    /**
     * The decoded text with LF separators and no BOM.
     */
    private final String logicalText;

    /**
     * The newline style of the raw bytes, restored on write.
     */
    private final LineEndingStyle lineEndingStyle;

    /**
     * Whether the raw bytes started with a BOM, restored on write.
     */
    private final boolean utf8Bom;

    // endregion

    // region Constructors

    /**
     * Captures a decoded document.
     *
     * @param rawBytes        the exact stored bytes, copied
     * @param logicalText     the LF-normalized text
     * @param lineEndingStyle the stored newline style
     * @param utf8Bom         whether the stored bytes carried a BOM
     */
    private TextFileDocument(byte[] rawBytes, String logicalText, LineEndingStyle lineEndingStyle, boolean utf8Bom) {
        this.rawBytes = rawBytes.clone();
        this.logicalText = logicalText;
        this.lineEndingStyle = lineEndingStyle;
        this.utf8Bom = utf8Bom;
    }

    // endregion

    // region Public methods

    /**
     * Decodes a raw UTF-8 file into its logical provider representation.
     *
     * @param bytes exact bytes read from storage
     * @return decoded document
     * @throws IOException when the bytes are missing or not valid UTF-8 text
     */
    public static TextFileDocument decode(byte[] bytes) throws IOException {
        if (bytes == null) {
            throw new IOException("text bytes are missing");
        }

        var bom = bytes.length >= UTF8_BOM.length && Arrays.equals(UTF8_BOM, 0, UTF8_BOM.length, bytes, 0, UTF8_BOM.length);
        var physical = decodeUtf8(bytes, bom ? UTF8_BOM.length : 0);
        var logical = physical.replace("\r\n", "\n").replace('\r', '\n');
        return new TextFileDocument(bytes, logical, detectStyle(physical), bom);
    }

    /**
     * Returns normalized provider-facing text using LF separators and no BOM character.
     *
     * @return logical text
     */
    public String logicalText() {
        return logicalText;
    }

    /**
     * Returns the physical line-ending style detected in the raw document.
     *
     * @return detected style
     */
    public LineEndingStyle lineEndingStyle() {
        return lineEndingStyle;
    }

    /**
     * Returns the SHA-256 revision of the exact raw bytes.
     *
     * @return lowercase hexadecimal revision
     */
    public String revision() {
        return Sha256.hex(rawBytes);
    }

    /**
     * Encodes logical text using the original physical storage policy.
     *
     * @param newLogicalText normalized logical replacement text
     * @return bytes suitable for persistence
     * @throws IOException when the text is missing or a mixed-line-ending document would be rewritten
     */
    public byte[] encode(String newLogicalText) throws IOException {
        if (newLogicalText == null) {
            throw new IOException("logical text is missing");
        }

        var physical = switch (lineEndingStyle) {
            case CRLF -> newLogicalText.replace("\n", "\r\n");
            case CR -> newLogicalText.replace('\n', '\r');
            case LF, NONE -> newLogicalText;
            case MIXED -> throw new IOException("mixed_line_endings_require_review");
        };
        var body = physical.getBytes(StandardCharsets.UTF_8);
        if (!utf8Bom) {
            return body;
        }

        var encoded = Arrays.copyOf(UTF8_BOM, UTF8_BOM.length + body.length);
        System.arraycopy(body, 0, encoded, UTF8_BOM.length, body.length);
        return encoded;
    }

    // endregion

    // region Decoding

    /**
     * Decodes UTF-8 strictly, refusing malformed input instead of replacing it.
     *
     * @param bytes  the stored bytes
     * @param offset where the text starts, after any BOM
     * @return the decoded text
     * @throws IOException when the bytes are not valid UTF-8
     */
    private static String decodeUtf8(byte[] bytes, int offset) throws IOException {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset))
                    .toString();
        } catch (CharacterCodingException ex) {
            throw new IOException("unsupported_or_invalid_utf8_text", ex);
        }
    }

    /**
     * Finds which newline separators a text uses.
     *
     * @param physical the decoded text with its original separators
     * @return the single style used, {@link LineEndingStyle#NONE} without separators, or
     *         {@link LineEndingStyle#MIXED} when more than one kind appears
     */
    private static LineEndingStyle detectStyle(String physical) {
        var lf = false;
        var crlf = false;
        var cr = false;
        for (var i = 0; i < physical.length(); i++) {
            var c = physical.charAt(i);
            if (c == '\r') {
                if (i + 1 < physical.length() && physical.charAt(i + 1) == '\n') {
                    crlf = true;
                    i++;
                } else {
                    cr = true;
                }
            } else if (c == '\n') {
                lf = true;
            }
        }

        var kinds = (lf ? 1 : 0) + (crlf ? 1 : 0) + (cr ? 1 : 0);
        if (kinds > 1) {
            return LineEndingStyle.MIXED;
        }

        return crlf ? LineEndingStyle.CRLF : lf ? LineEndingStyle.LF : cr ? LineEndingStyle.CR : LineEndingStyle.NONE;
    }

    // endregion

    // region Types

    /**
     * Supported physical newline styles.
     */
    public enum LineEndingStyle {

        /**
         * No newline separators are present.
         */
        NONE,

        /**
         * LF separators are present.
         */
        LF,

        /**
         * CRLF separators are present.
         */
        CRLF,

        /**
         * CR separators are present.
         */
        CR,

        /**
         * More than one physical separator style is present.
         */
        MIXED
    }

    // endregion
}
