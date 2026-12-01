package org.synesis.projectrecord.persistence;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.projectrecord.domain.DecisionRecord;
import org.synesis.projectrecord.domain.DecisionRecordWireTest;

/**
 * Pins the on-disk layout and head-pointer bytes written by {@link DecisionStore}.
 */
final class DecisionStoreWireTest {

    // region Constants

    /**
     * Record identity of the shared wire vector.
     */
    private static final UUID RECORD = UUID.fromString("22222222-2222-2222-2222-222222222222");

    /**
     * Exact head bytes for revision one of the vector: magic, version, revision, digest.
     */
    private static final String HEAD_REVISION_ONE = "5344483101" + "0000000000000001" + DecisionRecordWireTest.DECISION_DIGEST;

    // endregion

    // region Fields

    /**
     * Fresh store directory for each test.
     */
    @TempDir
    Path root;

    // endregion

    // region Tests

    /**
     * Saving one record writes exactly one revision file and one head, with pinned bytes.
     *
     * @throws Exception if the store fails
     */
    @Test
    void savingOneRecordWritesTheExactHeadFileAndLayout() throws Exception {
        storeWithVector();

        assertEquals(List.of("decisions", "decisions/" + RECORD, "decisions/" + RECORD + "/1.sdr", "heads", "heads/" + RECORD + ".head"), relativePaths(root));
        assertArrayEquals(bytes(HEAD_REVISION_ONE), Files.readAllBytes(root.resolve("heads").resolve(RECORD + ".head")));
        assertArrayEquals(bytes(DecisionRecordWireTest.DECISION), Files.readAllBytes(root.resolve("decisions").resolve(RECORD.toString()).resolve("1.sdr")));
    }

    /**
     * Reopening a consistent store leaves the head bytes alone.
     *
     * @throws Exception if the store fails
     */
    @Test
    void reopeningRewritesNothingWhenTheHeadMatches() throws Exception {
        storeWithVector();
        new DecisionStore(root, DecisionRecordWireTest.PROJECT);

        assertArrayEquals(bytes(HEAD_REVISION_ONE), Files.readAllBytes(root.resolve("heads").resolve(RECORD + ".head")));
    }

    /**
     * A head of any wrong length fails the open as an I/O error rather than a runtime exception.
     *
     * @throws Exception if the store fails unexpectedly
     */
    @Test
    void headFileWithTrailingBytesOrAnyTruncationFailsTheStoreOpenAsIoException() throws Exception {
        storeWithVector();
        var head = root.resolve("heads").resolve(RECORD + ".head");
        var valid = bytes(HEAD_REVISION_ONE);

        Files.write(head, Arrays.copyOf(valid, valid.length + 1));
        assertThrows(IOException.class, () -> new DecisionStore(root, DecisionRecordWireTest.PROJECT));
        for (var length = 0; length < valid.length; length++) {
            Files.write(head, Arrays.copyOf(valid, length));
            assertThrows(IOException.class, () -> new DecisionStore(root, DecisionRecordWireTest.PROJECT));
        }
    }

    // endregion

    // region Helpers

    /**
     * Saves the shared decision vector into {@link #root}.
     *
     * @throws Exception if the store fails
     */
    private void storeWithVector() throws Exception {
        var store = new DecisionStore(root, DecisionRecordWireTest.PROJECT);
        assertEquals(DecisionStore.SaveResult.APPLIED, store.save(DecisionRecord.decode(bytes(DecisionRecordWireTest.DECISION)), null));
    }

    /**
     * Decodes a hex vector.
     *
     * @param hex lowercase hex
     * @return bytes
     */
    private static byte[] bytes(String hex) {
        return HexFormat.of().parseHex(hex);
    }

    /**
     * Lists every path below a directory, slash-separated and sorted.
     *
     * @param root directory to walk
     * @return relative paths
     * @throws IOException if the walk fails
     */
    private static List<String> relativePaths(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(path -> !path.equals(root)).map(path -> root.relativize(path).toString().replace('\\', '/')).sorted().toList();
        }
    }

    // endregion
}
