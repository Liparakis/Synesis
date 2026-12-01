package org.synesis.coordination.domain.collaboration;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.synesis.coordination.domain.capability.CapabilityActorScope;

/**
 * Proves the continuation reader takes back every actor scope the writer can produce.
 */
final class CollaborationCodecProposalFixTest {

    /**
     * A scope with no supervisor or worker is written with empty fields, so reading it back must not refuse them.
     *
     * @throws Exception when the codec fails
     */
    @Test
    void continuationWithEmptySupervisorAndWorkerRoundTrips() throws Exception {
        var source = new CapabilityActorScope("source-node", null, null, "source-session");
        var target = new CapabilityActorScope("target-node", "", "", "target-session");
        var intent = new WorkIntent(UUID.randomUUID(), UUID.randomUUID(), "agt_successor", "codex", UUID.randomUUID(), "task", "acceptance", "base",
                List.of(ResourceSelector.pathExact("task_store.py")), 2, UUID.randomUUID(), UUID.randomUUID(), WorkIntent.Status.ANNOUNCED,
                WorkIntent.Role.PRODUCER, List.of(), List.of());
        var continuation = new LaneContinuation(UUID.randomUUID(), UUID.randomUUID(), intent, "agt_predecessor", "agt_successor", 1, "snapshot#hash", source, target);

        var decoded = CollaborationCodec.decodeContinuation(CollaborationCodec.encodeContinuation(continuation));

        assertEquals(continuation, decoded);
        assertEquals("", decoded.sourceActorScope().supervisorId());
        assertEquals("", decoded.targetActorScope().workerId());
    }
}
