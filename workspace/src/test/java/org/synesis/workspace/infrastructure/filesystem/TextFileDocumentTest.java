package org.synesis.workspace.infrastructure.filesystem;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * Tests the raw-byte and logical-text normalization contract.
 */
class TextFileDocumentTest {

    /**
     * Proves that CRLF text decodes to LF logical text, that an edit encodes back with CRLF, and that the revision is
     * a 64-character digest.
     */
    @Test
    void crlfRoundTripUsesCopiedLogicalTextAndPreservesBytesPolicy() throws Exception {
        byte[] raw = "one\r\ntwo\r\nthree".getBytes(StandardCharsets.UTF_8);
        var document = TextFileDocument.decode(raw);

        assertEquals("one\ntwo\nthree", document.logicalText());
        assertEquals(TextFileDocument.LineEndingStyle.CRLF, document.lineEndingStyle());
        byte[] changed = document.encode(document.logicalText()
                .replace("two", "TWO"));
        assertEquals("one\r\nTWO\r\nthree", new String(changed, StandardCharsets.UTF_8));
        assertEquals(64,
                document.revision()
                        .length());
    }

    /**
     * Proves that an LF file with a byte order mark and no final newline decodes and encodes back to the same bytes.
     */
    @Test
    void lfNoFinalNewlineAndBomArePreserved() throws Exception {
        var raw = new byte[]{(byte) 0xef, (byte) 0xbb, (byte) 0xbf,
                'a', '\n', 'b'};
        var document = TextFileDocument.decode(raw);

        assertEquals("a\nb", document.logicalText());
        assertEquals(TextFileDocument.LineEndingStyle.LF, document.lineEndingStyle());
        assertArrayEquals(raw, document.encode(document.logicalText()));
    }

    /**
     * Proves that a file with no line ending keeps having none after an edit.
     */
    @Test
    void noNewlineDocumentRemainsWithoutFinalNewline() throws Exception {
        byte[] raw = "plain".getBytes(StandardCharsets.UTF_8);
        var document = TextFileDocument.decode(raw);

        assertEquals(TextFileDocument.LineEndingStyle.NONE, document.lineEndingStyle());
        assertArrayEquals("changed".getBytes(StandardCharsets.UTF_8), document.encode("changed"));
    }

    /**
     * Proves that a file with mixed line endings can be read but cannot be encoded after an edit.
     */
    @Test
    void mixedLineEndingsAreReadableButMutationRequiresReview() throws Exception {
        var document = TextFileDocument.decode(
                "a\r\nb\nc".getBytes(StandardCharsets.UTF_8));

        assertEquals("a\nb\nc", document.logicalText());
        assertEquals(TextFileDocument.LineEndingStyle.MIXED, document.lineEndingStyle());
        assertThrows(java.io.IOException.class, () -> document.encode(document.logicalText()));
    }
}
