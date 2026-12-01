package org.synesis.workspace.lifecycle.command;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.synesis.workspace.infrastructure.json.ProviderJson;

/**
 * A digest over a durable object must not depend on the iteration order of its maps, because
 * {@code Map.of} iterates in a different order in every JVM run.
 */
class CommandCanonicalFormTest {

    // region Constants

    /**
     * Anchor id of the durable objects under test.
     */
    private static final String ANCHOR_ID = "anchor-1";

    /**
     * Typed request id of the durable objects under test.
     */
    private static final String REQUEST_ID = "n:1";

    // endregion

    // region Tests

    /**
     * Proves the request key and the request and semantic digests equal fixed hex values derived from key-sorted JSON.
     */
    @Test
    void requestKeyAndDigestsArePinnedToTheirKeySortedJson() {
        String requestDigest =
                ProjectCommandCanonicalizer.requestDigest(List.of("echo", "ok"), ".", 10);

        assertEquals(
                "01ae1f44fe93719f8af8eb3974f3453e4e741aa84d0dbb60c4e23b620c61a9a4",
                ProjectCommandCanonicalizer.requestKey(ANCHOR_ID, REQUEST_ID));
        assertEquals("4269fe56fe779cc6dcb319ea1d75900c301429d82488ba68c5b06f37ed88da7d", requestDigest);
        assertEquals(
                "91d85db15b502f066a3ec47cf3a2200ae4c265d4ccd66e9370c9630c28a740d3",
                ProjectCommandCanonicalizer.requestDigest(List.of("echo", "ok"), null, null));
        assertEquals(
                "5d3f9edaae149dc9ccc2c2370d6b401d28dce7a38673df3d9da57d6d15c3bb76",
                ProjectCommandCanonicalizer.semanticDigest(requestDigest, "codex", "connection", "scope-1"));
    }

    /**
     * Proves two maps with the same entries in different top-level order have the same canonical digest.
     */
    @Test
    void digestIgnoresTopLevelKeyOrder() {
        Map<String, Object> first = ordered("anchorId", ANCHOR_ID, "requestId", REQUEST_ID);
        Map<String, Object> second = ordered("requestId", REQUEST_ID, "anchorId", ANCHOR_ID);

        assertEquals(
                CommandDurableFormat.canonicalDigest(first), CommandDurableFormat.canonicalDigest(second));
    }

    /**
     * Proves two maps whose nested maps differ only in key order have the same canonical digest.
     */
    @Test
    void digestIgnoresNestedKeyOrder() {
        Map<String, Object> first = ordered("response", "x");
        first.put("nested", ordered("a", "1", "b", "2"));
        Map<String, Object> second = ordered("response", "x");
        second.put("nested", ordered("b", "2", "a", "1"));

        assertEquals(
                CommandDurableFormat.canonicalDigest(first), CommandDurableFormat.canonicalDigest(second));
    }

    /**
     * Proves a sealed record still verifies after its nested keys are reordered, as a file may hold them.
     */
    @Test
    void integrityVerifiesWhateverOrderTheFileHoldsNestedKeysIn() throws Exception {
        Map<String, Object> source = ordered("anchorId", ANCHOR_ID);
        source.put("processIdentity", ordered("pid", "1", "commandLine", "java"));
        Map<String, Object> durable = CommandDurableFormat.withIntegrity(source);
        Map<String, Object> reordered = new LinkedHashMap<>(durable);
        reordered.put("processIdentity", ordered("commandLine", "java", "pid", "1"));

        CommandDurableFormat.verify(reordered);
    }

    /**
     * Proves a record sealed by the earlier encoding, which sorted only top-level keys, still verifies and is sealed again with the current canonicalization version.
     */
    @Test
    void recordOfTheEarlierEncodingStillVerifiesAndIsSealedAgainInTheCurrentOne() throws Exception {
        // Written by a build that sorted only the top-level keys: processIdentity is in file order
        Map<String, Object> earlier =
                CommandDurableFormat.stringKeyed(
                        (Map<?, ?>)
                                ProviderJson.parse(
                                        """
                    {"anchorId":"anchor-1","canonicalizationVersion":1,"createdAtEpochMillis":1700000000000,"integrityAlgorithm":"SHA-256","integrityDigest":"992ac6178f0babc3e6eb2980773c4f145331582f972b560d4f21c7ffb16a4ab3","minimumReaderSchemaVersion":1,"objectRevision":1,"processIdentity":{"pid":4242,"commandLine":"java"},"schemaVersion":2,"scopeLocator":"scope-1","writerVersion":"0.1.0-SNAPSHOT"}"""),
                        "KEY_INVALID");

        CommandDurableFormat.verify(earlier);

        Map<String, Object> sealedAgain = CommandDurableFormat.withIntegrity(earlier);
        assertEquals(
                CommandDurableFormat.CANONICALIZATION_VERSION, sealedAgain.get("canonicalizationVersion"));
        CommandDurableFormat.verify(sealedAgain);
    }

    // endregion

    // region Helpers

    /**
     * Builds an insertion-ordered map from alternating keys and values.
     */
    private static Map<String, Object> ordered(String... keysAndValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int index = 0; index < keysAndValues.length; index += 2) {
            map.put(keysAndValues[index], keysAndValues[index + 1]);
        }
        return map;
    }

    // endregion
}
