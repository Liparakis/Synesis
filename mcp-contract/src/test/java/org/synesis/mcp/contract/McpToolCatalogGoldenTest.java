package org.synesis.mcp.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

/**
 * Pins the published tools/list projection and the catalog digests that persisted provider
 * manuals are compared against. A deliberate catalog change must update the golden file and the
 * digests here in the same change.
 */
class McpToolCatalogGoldenTest {

    // region Constants

    /**
     * Classpath name of the pinned tools/list projection.
     */
    static final String GOLDEN_RESOURCE = "tools-list.golden.json";

    /**
     * Pinned wire compatibility digest.
     */
    private static final String WIRE_DIGEST = "52a75eb0fb43b09f07b5ae7ec3617a9f8ed21e3309b8eedebb24d133316e3461";

    /**
     * Pinned catalog content digest.
     */
    private static final String CONTENT_DIGEST = "84c6b9677fc97acc6c108a86614b983c10d36442ceb9922d86e1e23a1d7d591f";

    /**
     * Pinned guidance artifact digest of a fixed rendered manual.
     */
    private static final String GUIDANCE_DIGEST = "2f4b9e216d6afa33812086f2d5c83c715cab778c1a781d9cb9ece3c2ec766e45";

    // endregion

    // region Tests

    /**
     * The generated tools/list is byte-identical to the pinned file.
     *
     * @throws IOException if the golden file cannot be read
     */
    @Test
    void toolsListMatchesTheGoldenProjection() throws IOException {
        String golden;
        try (InputStream in = McpToolCatalogGoldenTest.class.getResourceAsStream(GOLDEN_RESOURCE)) {
            golden = new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
        assertEquals(golden, render());
    }

    /**
     * The catalog digests equal the values persisted provider manuals are compared against.
     */
    @Test
    void digestsMatchThePersistedManualIdentities() {
        assertEquals(WIRE_DIGEST, McpToolCatalog.wireCompatibilityDigest());
        assertEquals(CONTENT_DIGEST, McpToolCatalog.catalogContentDigest());
        assertEquals(GUIDANCE_DIGEST, McpToolCatalog.guidanceArtifactDigest("manual", "codex", "rendered manual".getBytes(StandardCharsets.UTF_8)));
    }

    // endregion

    // region Helpers

    /**
     * Serializes the current tools/list output with map keys sorted recursively and list order kept.
     */
    static String render() {
        var out = new StringBuilder();
        write(McpToolCatalog.toolsList(), 0, out);
        return out.append('\n').toString();
    }

    /**
     * Writes one value as indented JSON with sorted keys.
     *
     * @param value map, list or scalar
     * @param depth indentation depth
     * @param out   output
     */
    private static void write(Object value, int depth, StringBuilder out) {
        if (value instanceof Map<?, ?> map) {
            if (map.isEmpty()) {
                out.append("{}");
                return;
            }
            out.append("{\n");
            int remaining = map.size();
            for (Map.Entry<String, Object> entry : new TreeMap<>(castMap(map)).entrySet()) {
                indent(depth + 1, out);
                quote(entry.getKey(), out);
                out.append(": ");
                write(entry.getValue(), depth + 1, out);
                out.append(--remaining > 0 ? ",\n" : "\n");
            }
            indent(depth, out);
            out.append('}');
        } else if (value instanceof List<?> list) {
            if (list.isEmpty()) {
                out.append("[]");
                return;
            }
            out.append("[\n");
            for (int i = 0; i < list.size(); i++) {
                indent(depth + 1, out);
                write(list.get(i), depth + 1, out);
                out.append(i < list.size() - 1 ? ",\n" : "\n");
            }
            indent(depth, out);
            out.append(']');
        } else if (value instanceof String text) {
            quote(text, out);
        } else {
            out.append(value);
        }
    }

    /**
     * Treats a tools/list map as string-keyed, which every catalog map is.
     *
     * @param map map
     * @return the same map
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Map<?, ?> map) {
        return (Map<String, Object>) map;
    }

    /**
     * Writes two spaces per depth level.
     *
     * @param depth indentation depth
     * @param out   output
     */
    private static void indent(int depth, StringBuilder out) {
        out.append("  ".repeat(depth));
    }

    /**
     * Writes a JSON string literal.
     *
     * @param text string
     * @param out  output
     */
    private static void quote(String text, StringBuilder out) {
        out.append('"');
        for (char c : text.toCharArray()) {
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> out.append(c < 0x20 ? String.format("\\u%04x", (int) c) : String.valueOf(c));
            }
        }
        out.append('"');
    }

    // endregion
}
