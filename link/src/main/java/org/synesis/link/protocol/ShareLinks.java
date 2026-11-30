package org.synesis.link.protocol;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Base64;

/**
 * Package-private parser for {@code synesis://<host>/<PREFIX>-<base64url>} share links.
 *
 * <p>The link label names the record in every failure message, so each record keeps its own text. Every failure is an
 * {@link IOException}, and the length is checked before anything is parsed.
 */
final class ShareLinks {

    // region Constants

    /**
     * The only accepted URI scheme.
     */
    private static final String SCHEME = "synesis";

    // endregion

    // region Constructors

    /**
     * Not instantiable: the class holds static operations.
     */
    private ShareLinks() {
    }

    // endregion

    // region Parsing

    /**
     * Parses a link whose wrong-prefix path fails with the generic format message.
     *
     * @param link     the link text
     * @param host     the required URI host
     * @param prefix   the required path prefix after the slash
     * @param maxChars the longest accepted link
     * @param label    the record name used in failure messages
     * @param decoder  decodes the payload
     * @param <T>      the decoded record type
     * @return the decoded record
     * @throws IOException when the link is oversized, malformed, or its payload does not decode
     */
    static <T> T parse(String link, String host, String prefix, int maxChars, String label, Decoder<T> decoder) throws IOException {
        return parse(link, host, prefix, maxChars, label, "invalid " + label + " link format", decoder);
    }

    /**
     * Parses a link whose wrong-prefix path fails with {@code wrongPrefixMessage} instead of the generic format
     * message.
     *
     * @param link               the link text
     * @param host               the required URI host
     * @param prefix             the required path prefix after the slash
     * @param maxChars           the longest accepted link
     * @param label              the record name used in failure messages
     * @param wrongPrefixMessage the message for a path with another prefix
     * @param decoder            decodes the payload
     * @param <T>                the decoded record type
     * @return the decoded record
     * @throws IOException when the link is oversized, malformed, or its payload does not decode
     */
    static <T> T parse(String link, String host, String prefix, int maxChars, String label, String wrongPrefixMessage, Decoder<T> decoder) throws IOException {
        if (link.length() > maxChars) {
            throw new IOException(label + " link is oversized");
        }

        try {
            var uri = new URI(link);
            if (!SCHEME.equals(uri.getScheme()) || !host.equals(uri.getHost()) || uri.getQuery() != null || uri.getFragment() != null) {
                throw new IOException("invalid " + label + " URI");
            }

            var path = uri.getPath();
            var pathPrefix = "/" + prefix;
            if (path == null || path.length() <= pathPrefix.length()) {
                throw new IOException("invalid " + label + " link format");
            }

            if (!path.startsWith(pathPrefix)) {
                throw new IOException(wrongPrefixMessage);
            }

            return decoder.decode(Base64.getUrlDecoder().decode(path.substring(pathPrefix.length())));
        } catch (IllegalArgumentException | URISyntaxException exception) {
            throw new IOException("invalid " + label + " link", exception);
        }
    }

    // endregion

    /**
     * Decodes the base64url payload of an already-validated link.
     *
     * @param <T> the decoded record type
     */
    @FunctionalInterface
    interface Decoder<T> {

        /**
         * Decodes the payload.
         *
         * @param encoded the payload bytes
         * @return the record
         * @throws IOException when the payload is invalid
         */
        T decode(byte[] encoded) throws IOException;
    }
}
