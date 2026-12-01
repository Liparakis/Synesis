package org.synesis.coordination.domain.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.synesis.coordination.WireGolden.id;

import java.nio.ByteBuffer;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.synesis.coordination.exception.CoordinationArgumentException;
import org.synesis.coordination.exception.CoordinationException;

/**
 * Bounds of the task payloads that a hostile or damaged event could otherwise exceed.
 */
class TaskPayloadBoundsTest {

    // region Constants

    /**
     * A text one character over the 64 KiB payload limit.
     */
    private static final String TOO_LONG = "x".repeat(64 * 1024 + 1);

    /**
     * Byte offset of the changed-path count in an encoded task snapshot payload.
     */
    private static final int CHANGED_PATH_COUNT_OFFSET = 4 + 4 + 16 + 7 * (4 + 1);

    // endregion

    // region Tests

    /**
     * A snapshot whose changed-path count is overwritten with the maximum integer is refused with the list bound message
     * before any list is allocated.
     */
    @Test
    void changedPathCountIsBoundedBeforeAnythingIsAllocated() {
        byte[] encoded = snapshot(List.of("p"), "s").encode();
        ByteBuffer.wrap(encoded).putInt(CHANGED_PATH_COUNT_OFFSET, Integer.MAX_VALUE);

        CoordinationException rejected = assertThrows(CoordinationException.class,
                () -> TaskSnapshotPayload.decode(encoded));

        assertEquals("list bound", rejected.getMessage());
    }

    /**
     * A snapshot with more changed paths than the decoder accepts is refused at construction.
     */
    @Test
    void snapshotListLargerThanItsDecoderAcceptsIsAnArgumentError() {
        assertThrows(CoordinationArgumentException.class,
                () -> snapshot(java.util.Collections.nCopies(129, "p"), "s"));
    }

    /**
     * A snapshot summary or a completion-prepared reason over 64 KiB is refused at construction.
     */
    @Test
    void oversizedTextIsAnArgumentErrorAtConstruction() {
        assertThrows(CoordinationArgumentException.class, () -> snapshot(List.of("p"), TOO_LONG));
        assertThrows(CoordinationArgumentException.class,
                () -> new CompletionPreparedPayload(id(1), "c", id(2), 1, "b", "r", TOO_LONG, List.of()));
    }

    // endregion

    // region Helpers

    /**
     * Builds the snapshot provenance every snapshot in this test carries.
     */
    private static SnapshotProvenance provenance() {
        return new SnapshotProvenance(id(2), id(3), id(4), "p", "b", 1, List.of(), List.of(), List.of(), "r", "i", "d");
    }

    /**
     * Builds a task snapshot payload with the given changed paths and summary.
     */
    private static TaskSnapshotPayload snapshot(List<String> changedPaths, String summary) {
        return new TaskSnapshotPayload(id(1),
                "a",
                "a",
                "a",
                "a",
                "a",
                "a",
                "a",
                changedPaths,
                List.of(),
                summary,
                provenance(),
                false);
    }

    // endregion
}
