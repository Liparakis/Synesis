package org.synesis.coordination.domain.prediction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.synesis.coordination.domain.collaboration.CollaborationCodec;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.link.identity.NodeIdentity;

/**
 * Verifies stable event wire codes across the SYN-020 event insertion.
 */
class PredictionEventWireCompatibilityTest {

    /**
     * The dependency-invalidated wire code stays 42, the intent codes are 43 and 44, and a dependency event still
     * decodes to its type.
     */
    @Test
    void dependencyCodeRemainsHistoricalAndCollaborationCodesAreDistinct() throws Exception {
        assertEquals(42, PredictionEventType.DEPENDENCY_INVALIDATED.wireCode());
        assertEquals(43, PredictionEventType.WORK_INTENT_ANNOUNCED.wireCode());
        assertEquals(44, PredictionEventType.WORK_INTENT_RELEASED.wireCode());

        var project = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        var dependency = PredictionEvent.create(project,
                UUID.randomUUID(),
                1,
                PredictionEventType.DEPENDENCY_INVALIDATED,
                identity.nodeId(),
                new byte[0],
                new byte[32],
                identity,
                1L);
        assertEquals(PredictionEventType.DEPENDENCY_INVALIDATED, PredictionEvent.decode(dependency.encoded()).type());
    }

    /**
     * An announced intent event decodes back to the announced type after encoding.
     */
    @Test
    void currentIntentFormatRemainsAnIntentAfterDurableReplay() throws Exception {
        var project = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        var intent = new WorkIntent(UUID.randomUUID(),
                project,
                "agt-owner",
                "codex",
                UUID.randomUUID(),
                "implement",
                "tests",
                "base",
                List.of(ResourceSelector.pathExact("src/a.py")),
                1,
                UUID.randomUUID(),
                UUID.randomUUID(),
                WorkIntent.Status.ANNOUNCED);
        var event = PredictionEvent.create(project,
                intent.intentId(),
                1,
                PredictionEventType.WORK_INTENT_ANNOUNCED,
                identity.nodeId(),
                CollaborationCodec.encodeIntent(intent),
                new byte[32],
                identity,
                1L);

        assertEquals(PredictionEventType.WORK_INTENT_ANNOUNCED, PredictionEvent.decode(event.encoded()).type());
    }

    /**
     * Intent formats 1 to 6 are refused as unsupported.
     */
    @Test
    void removedIntentFormatsAreRejectedAsUnknown() {
        for (int version = 1; version <= 6; version++) {
            int removedVersion = version;
            IOException failure = assertThrows(IOException.class,
                    () -> CollaborationCodec.decodeIntent(new byte[]{0x53, 0x49, 0x4e, (byte) ('0' + removedVersion)}));
            assertEquals("unsupported intent format", failure.getMessage());
        }
    }

    /**
     * An intent's known dependencies and ID survive encoding and decoding.
     */
    @Test
    void knownDependenciesSurviveIntentEncodingAndReplay() throws Exception {
        var project = UUID.randomUUID();
        var intent = new WorkIntent(UUID.randomUUID(),
                project,
                "agt-requester",
                "codex",
                UUID.randomUUID(),
                "build service",
                "service tests",
                "base",
                List.of(ResourceSelector.pathExact("src/service")),
                1,
                UUID.randomUUID(),
                UUID.randomUUID(),
                WorkIntent.Status.ANNOUNCED,
                WorkIntent.Role.PRODUCER,
                List.of(),
                List.of("domain.persistence"));

        WorkIntent replayed = CollaborationCodec.decodeIntent(CollaborationCodec.encodeIntent(intent));

        assertEquals(List.of("domain.persistence"), replayed.knownDependencies());
        assertEquals(intent.intentId(), replayed.intentId());
    }
}
