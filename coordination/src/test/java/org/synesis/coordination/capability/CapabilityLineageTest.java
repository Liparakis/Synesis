package org.synesis.coordination.capability;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.synesis.coordination.domain.capability.CapabilityContract;
import org.synesis.coordination.domain.capability.CapabilityLifecycleState;
import org.synesis.coordination.domain.capability.CapabilityRequestHandle;
import org.synesis.coordination.domain.capability.CapabilityRequestPayload;
import org.synesis.coordination.domain.collaboration.CollaborationCodec;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.domain.integration.ImplementationEventPayload;
import org.synesis.coordination.domain.task.SnapshotProvenance;
import org.synesis.coordination.domain.task.TaskSnapshotPayload;

/**
 * Verifies that capability dependencies retain durable authority lineage.
 */
final class CapabilityLineageTest {

    // region Constants

    /**
     * A capability request handle used across the payloads of one test.
     */
    private static final String REQUEST_HANDLE = "req_123456789012";

    // endregion

    // region Tests

    /**
     * An intent's authority lineage ID survives encoding and decoding.
     */
    @Test
    void intentCodecRetainsLineageAcrossReplay() throws Exception {
        var intentId = UUID.randomUUID();
        var lineage = UUID.randomUUID();
        var intent = new WorkIntent(intentId,
                UUID.randomUUID(),
                "agt-owner",
                "codex",
                UUID.randomUUID(),
                "implement",
                "tests",
                "base",
                List.of(ResourceSelector.pathExact("src/a.py")),
                1,
                UUID.randomUUID(),
                lineage,
                WorkIntent.Status.ANNOUNCED);

        assertEquals(lineage,
                CollaborationCodec.decodeIntent(CollaborationCodec.encodeIntent(intent)).authorityLineageId());
    }

    /**
     * A capability request payload and an implementation payload both keep their lineage ID across encoding and
     * decoding.
     */
    @Test
    @SuppressWarnings("ExtractMethodRecommender")
    void capabilityRequestAndPublisherPayloadsRetainLineage() throws Exception {
        var lineage = UUID.randomUUID();
        var handle = CapabilityRequestHandle.parse(REQUEST_HANDLE);
        var contract = new CapabilityContract("Task", "TaskTracker", List.of("CRUD"), List.of("test"));
        var request = new CapabilityRequestPayload(handle,
                "task_tracker",
                "node-a",
                "sup-a",
                "worker-a",
                "node-b",
                "sup-b",
                "worker-b",
                lineage,
                contract,
                CapabilityLifecycleState.ACCEPTED,
                null,
                0);
        assertEquals(lineage, CapabilityRequestPayload.decode(request.encode()).authorityLineageId());

        var publication = new ImplementationEventPayload(handle,
                lineage,
                1,
                "base",
                "commit",
                List.of("src/task_tracker.py"),
                "published",
                "",
                "",
                List.of(),
                "");
        assertEquals(lineage, ImplementationEventPayload.decode(publication.encode()).authorityLineageId());
    }

    /**
     * A task snapshot's provenance keeps its authority lineage ID across encoding and decoding.
     */
    @Test
    void snapshotProvenanceRetainsLineageForSuccessorResolution() throws Exception {
        var lineage = UUID.randomUUID();
        var provenance = new SnapshotProvenance(UUID.randomUUID(),
                UUID.randomUUID(),
                lineage,
                "agt-owner",
                "binding",
                2,
                List.of(REQUEST_HANDLE),
                List.of(),
                List.of("PATH_EXACT:src/a.py"),
                "refs/synesis/snapshots/snap_1",
                "integrity",
                "artifacts");
        var payload = new TaskSnapshotPayload(UUID.randomUUID(),
                "snap_1",
                "node",
                "sup",
                "worker",
                "binding",
                "base",
                "commit",
                List.of("src/a.py"),
                List.of(REQUEST_HANDLE),
                "summary",
                provenance,
                false);

        assertEquals(lineage, TaskSnapshotPayload.decode(payload.encode()).provenance().authorityLineageId());
    }

    // endregion
}
