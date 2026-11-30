package org.synesis.link.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Verifies that every share-link parser rejects a malformed link with its own message.
 */
final class ShareLinksTest {

    // region Nested types

    /**
     * Parser, a test-only interface.
     */
    private interface Parser {

        /**
         * Parses the link.
         */
        void parse(String link) throws IOException;
    }

    /**
     * Format, a test-only record.
     *
     * @param name               the name
     * @param parser             the parser
     * @param host               the host
     * @param prefix             the prefix
     * @param maxChars           the max chars
     * @param label              the label
     * @param wrongPrefixMessage the wrong prefix message
     */
    private record Format(String name, Parser parser, String host, String prefix, int maxChars, String label, String wrongPrefixMessage) {

    }

    // endregion

    // region Constants

    /**
     * The formats.
     */
    private static final List<Format> FORMATS = List.of(new Format("SLB3",
            CompactBootstrapInvitation::fromShareLink,
            "join",
            "SLB3-",
            CompactBootstrapInvitation.MAX_LINK_CHARS,
            "compact invitation",
            "unsupported compact invitation link format"));

    // endregion

    // region Tests

    /**
     * Proves that it rejects wrong scheme host and query.
     */
    @Test
    void rejectsWrongSchemeHostAndQuery() {
        for (Format format : FORMATS) {
            String uri = "invalid " + format.label() + " URI";
            assertRejected(format, "http://" + format.host() + "/" + format.prefix() + "AAAA", uri);
            assertRejected(format, "synesis://other/" + format.prefix() + "AAAA", uri);
            assertRejected(format, "synesis://" + format.host() + "/" + format.prefix() + "AAAA?x=1", uri);
            assertRejected(format, "synesis://" + format.host() + "/" + format.prefix() + "AAAA#x", uri);
        }
    }

    /**
     * Proves that it rejects missing or wrong prefix with its own message.
     */
    @Test
    void rejectsMissingOrWrongPrefixWithItsOwnMessage() {
        for (Format format : FORMATS) {
            String shape = "invalid " + format.label() + " link format";
            assertRejected(format, "synesis://" + format.host(), shape);
            assertRejected(format, "synesis://" + format.host() + "/" + format.prefix(), shape);
            assertRejected(format, "synesis://" + format.host() + "/XXXX-AAAA", format.wrongPrefixMessage());
        }
    }

    /**
     * Proves that it rejects oversized and bad base 64 links.
     */
    @Test
    void rejectsOversizedAndBadBase64Links() {
        for (Format format : FORMATS) {
            assertRejected(format, "synesis://" + format.host() + "/" + format.prefix() + "A".repeat(format.maxChars()), format.label() + " link is oversized");
            assertRejected(format, "synesis://" + format.host() + "/" + format.prefix() + "***", "invalid " + format.label() + " link");
            assertRejected(format, "synesis://" + format.host() + "/" + format.prefix() + "A", "invalid " + format.label() + " link");
        }
    }

    // endregion

    // region Helpers

    /**
     * Asserts the rejected.
     */
    private static void assertRejected(Format format, String link, String message) {
        IOException failure = assertThrows(IOException.class, () -> format.parser().parse(link), format.name() + " " + link);
        assertEquals(message, failure.getMessage(), format.name() + " " + link);
    }

    // endregion
}
