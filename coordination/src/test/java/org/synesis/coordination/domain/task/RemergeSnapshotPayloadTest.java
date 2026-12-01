package org.synesis.coordination.domain.task;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.synesis.coordination.exception.CoordinationArgumentException;

/**
 * Wire record of a re-merge snapshot (ADR-0098 step 5, designer items 13 to 15).
 */
final class RemergeSnapshotPayloadTest {

    // region Constants

    /**
     * ID of the snapshot a re-merge produces.
     */
    private static final String REMERGE_SNAPSHOT = "snap_remerge";

    // endregion

    // region Tests

    /**
     * A re-merge payload decodes equal to the original, re-encodes to the same bytes and starts with its magic number.
     */
    @Test
    void roundTripsThroughItsEncoding() throws Exception {
        RemergeSnapshotPayload original = payload();
        byte[] encoded = original.encode();

        var decoded = RemergeSnapshotPayload.decode(encoded);

        assertEquals(original, decoded);
        assertEquals(REMERGE_SNAPSHOT, decoded.snapshot().snapshotId());
        assertArrayEquals(encoded, decoded.encode());
        assertEquals(0x53524D31, ByteBuffer.wrap(encoded).getInt());
    }

    /**
     * A blank, empty, null or over-128-character text field is refused, while exactly 128 characters is accepted.
     */
    @Test
    void blankNullOrOverlongTextFieldsAreRefused() {
        TaskSnapshotPayload snapshot = inner(REMERGE_SNAPSHOT);
        var tooLong = "x".repeat(129);
        var maximal = "x".repeat(128);

        assertThrows(CoordinationArgumentException.class,
                () -> new RemergeSnapshotPayload(" ", "o", "h", "h", "r", snapshot));
        assertThrows(CoordinationArgumentException.class,
                () -> new RemergeSnapshotPayload("id", "", "h", "h", "r", snapshot));
        assertThrows(CoordinationArgumentException.class,
                () -> new RemergeSnapshotPayload("id", "o", null, "h", "r", snapshot));
        assertThrows(CoordinationArgumentException.class,
                () -> new RemergeSnapshotPayload("id", "o", "h", tooLong, "r", snapshot));
        assertThrows(CoordinationArgumentException.class,
                () -> new RemergeSnapshotPayload("id", "o", "h", "h", tooLong, snapshot));
        assertEquals(maximal, new RemergeSnapshotPayload(maximal, "o", "h", "h", "r", snapshot).remergeId());
    }

    /**
     * A re-merge whose inner snapshot has the same ID as the original is refused.
     */
    @Test
    void theInnerSnapshotMustBeNewRelativeToTheOriginal() {
        TaskSnapshotPayload snapshot = inner("snap_same");

        assertThrows(CoordinationArgumentException.class,
                () -> new RemergeSnapshotPayload("id", "snap_same", "h", "h", "r", snapshot));
    }

    /**
     * Trailing bytes, a flipped magic bit, truncation and empty input are all malformed.
     */
    @Test
    void trailingBytesBadMagicAndTruncationAreMalformed() {
        byte[] encoded = payload().encode();

        byte[] trailing = Arrays.copyOf(encoded, encoded.length + 1);
        assertThrows(IOException.class, () -> RemergeSnapshotPayload.decode(trailing));

        byte[] badMagic = encoded.clone();
        badMagic[0] ^= 0x01;
        assertThrows(IOException.class, () -> RemergeSnapshotPayload.decode(badMagic));

        byte[] truncated = Arrays.copyOf(encoded, encoded.length - 3);
        assertThrows(IOException.class, () -> RemergeSnapshotPayload.decode(truncated));
        assertThrows(IOException.class, () -> RemergeSnapshotPayload.decode(new byte[0]));
    }

    // endregion

    // region Helpers

    /**
     * Builds the inner task snapshot payload for a snapshot ID.
     */
    private static TaskSnapshotPayload inner(String snapshotId) {
        var provenance = new SnapshotProvenance(UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                "agt-owner",
                "session-owner",
                1,
                List.of(),
                List.of(),
                List.of("PATH:src/a.py"),
                "refs/synesis/snapshots/" + snapshotId,
                "integrity",
                "artifacts");
        return new TaskSnapshotPayload(UUID.randomUUID(),
                snapshotId,
                "node",
                "supervisor",
                "worker",
                "session-owner",
                "base",
                "commit-" + snapshotId,
                List.of("src/a.py"),
                List.of(),
                "remerged",
                provenance,
                true);
    }

    /**
     * Builds a re-merge payload around a new inner snapshot.
     */
    private static RemergeSnapshotPayload payload() {
        return new RemergeSnapshotPayload("remerge-1", "snap_original", "other-head", "own-head", "result",
                inner(REMERGE_SNAPSHOT));
    }

    // endregion
}
