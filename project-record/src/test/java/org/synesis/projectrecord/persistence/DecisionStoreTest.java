package org.synesis.projectrecord.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.projectrecord.domain.DecisionEvidence;
import org.synesis.projectrecord.domain.DecisionRecord;
import org.synesis.projectrecord.domain.DecisionStatus;

/**
 * Verifies immutable heads, append results, corruption detection, and recovery.
 */
final class DecisionStoreTest {

    private static final UUID PROJECT = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final UUID RECORD = UUID.fromString("44444444-4444-4444-4444-444444444444");
    private static final Instant TIME = Instant.parse("2026-01-01T00:00:00Z");

    private static DecisionRecord record(NodeIdentity signer, long revision, byte[] previous,
            String title)
            throws Exception {
        return record(signer, RECORD, revision, previous, title);
    }

    private static DecisionRecord record(NodeIdentity signer, UUID recordId, long revision,
            byte[] previous, String title)
            throws Exception {
        return DecisionRecord.create(PROJECT, recordId, revision, previous, signer.nodeId(),
                signer.nodeId(),
                DecisionStatus.PROPOSED, TIME, TIME, title, "rationale", List.of(
                        new DecisionEvidence("test", "reference", new byte[32])), signer);
    }

    @Test
    void duplicateStaleAndConflictNeverOverwriteHead() throws Exception {
        Path root = Files.createTempDirectory("decision-store-");
        NodeIdentity signer = NodeIdentity.generate();
        DecisionStore store = new DecisionStore(root, PROJECT);
        DecisionRecord first = record(signer, 1, null, "one");
        assertEquals(DecisionStore.SaveResult.APPLIED, store.save(first, null));
        DecisionStore.Head firstHead = store.headState(RECORD)
                .orElseThrow();
        assertEquals(DecisionStore.SaveResult.DUPLICATE, store.save(first, null));

        DecisionRecord second = record(signer, 2, first.digest(), "two");
        assertEquals(DecisionStore.SaveResult.STALE_BASE, store.save(second, null));
        assertEquals(DecisionStore.SaveResult.APPLIED, store.save(second, firstHead));
        DecisionRecord divergent = record(signer, 3, first.digest(), "divergent");
        assertEquals(DecisionStore.SaveResult.CONFLICT,
                store.save(divergent,
                        store.headState(RECORD)
                                .orElseThrow()));
        assertEquals(2,
                store.head(RECORD)
                        .orElseThrow()
                        .revision());
    }

    @Test
    void corruptionIsRejectedAndMissingHeadRecoversOnRestart() throws Exception {
        Path root = Files.createTempDirectory("decision-recovery-");
        NodeIdentity signer = NodeIdentity.generate();
        DecisionStore store = new DecisionStore(root, PROJECT);
        DecisionRecord first = record(signer, 1, null, "one");
        assertEquals(DecisionStore.SaveResult.APPLIED, store.save(first, null));
        Path head = root.resolve("heads")
                .resolve(RECORD + ".head");
        Files.delete(head);
        DecisionStore restarted = new DecisionStore(root, PROJECT);
        assertEquals(first.digestHex(),
                restarted.head(RECORD)
                        .orElseThrow()
                        .digestHex());

        Path revision = root.resolve("decisions")
                .resolve(RECORD.toString())
                .resolve("1.sdr");
        byte[] corrupted = Files.readAllBytes(revision);
        corrupted[corrupted.length - 1] ^= 1;
        Files.write(revision, corrupted);
        assertThrows(java.io.IOException.class, () -> new DecisionStore(root, PROJECT));
    }

    @Test
    void invalidSignatureCandidateIsNotPersisted() throws Exception {
        Path root = Files.createTempDirectory("decision-corrupt-");
        NodeIdentity signer = NodeIdentity.generate();
        DecisionStore store = new DecisionStore(root, PROJECT);
        DecisionRecord record = record(signer, 1, null, "one");
        byte[] bytes = record.encoded();
        bytes[bytes.length - 1] ^= 1;
        DecisionRecord tampered = DecisionRecord.decode(bytes);
        assertFalse(tampered.verify());
        assertEquals(DecisionStore.SaveResult.CORRUPT, store.save(tampered, null));
        assertTrue(store.head(RECORD)
                .isEmpty());
    }

    @Test
    void recoveryRejectsRevisionWithCorruptedSignature() throws Exception {
        Path root = Files.createTempDirectory("decision-recover-signature-");
        NodeIdentity signer = NodeIdentity.generate();
        new DecisionStore(root, PROJECT).save(record(signer, 1, null, "one"), null);
        flipLastByte(revisionFile(root, RECORD));
        java.io.IOException failure = assertThrows(java.io.IOException.class,
                () -> new DecisionStore(root, PROJECT));
        assertEquals("invalid revision signature", failure.getMessage());
    }

    @Test
    void quarantineRejectsBadSignatureAndForeignProject() throws Exception {
        NodeIdentity signer = NodeIdentity.generate();
        DecisionStore store = new DecisionStore(Files.createTempDirectory("decision-quarantine-"),
                PROJECT);
        byte[] bytes = record(signer, 1, null, "one").encoded();
        bytes[bytes.length - 1] ^= 1;
        DecisionRecord tampered = DecisionRecord.decode(bytes);
        assertEquals("invalid remote signature",
                assertThrows(java.io.IOException.class, () -> store.quarantine(tampered)).getMessage());
        DecisionStore other = new DecisionStore(Files.createTempDirectory("decision-other-"),
                UUID.randomUUID());
        assertEquals("project mismatch",
                assertThrows(java.io.IOException.class,
                        () -> other.quarantine(record(signer, 1, null, "one"))).getMessage());
    }

    @Test
    void corruptRecordCountSeesOnlyTheCorruptedRecord() throws Exception {
        Path root = Files.createTempDirectory("decision-audit-");
        NodeIdentity signer = NodeIdentity.generate();
        DecisionStore store = new DecisionStore(root, PROJECT);
        UUID healthy = UUID.fromString("55555555-5555-5555-5555-555555555555");
        assertEquals(DecisionStore.SaveResult.APPLIED,
                store.save(record(signer, healthy, 1, null, "healthy"), null));
        assertEquals(DecisionStore.SaveResult.APPLIED, store.save(record(signer, 1, null, "one"), null));
        assertEquals(0, store.corruptRecordCount());

        flipLastByte(revisionFile(root, RECORD));
        assertEquals(1, store.corruptRecordCount());
    }

    @Test
    void storeRefusesRevisionsItCouldNotReadBack() throws Exception {
        Path root = Files.createTempDirectory("decision-limit-");
        NodeIdentity signer = NodeIdentity.generate();
        DecisionStore store = new DecisionStore(root, PROJECT);
        DecisionRecord previous = null;
        for (int revision = 1; revision <= DecisionStore.MAX_REVISIONS_PER_RECORD; revision++) {
            DecisionRecord next = record(signer, revision, previous == null ? null : previous.digest(),
                    "r" + revision);
            assertEquals(DecisionStore.SaveResult.APPLIED,
                    store.save(next, previous == null ? null : store.headState(RECORD).orElseThrow()));
            previous = next;
        }
        DecisionRecord beyond = record(signer, DecisionStore.MAX_REVISIONS_PER_RECORD + 1,
                previous.digest(), "beyond");
        assertEquals(DecisionStore.SaveResult.REVISION_LIMIT,
                store.save(beyond, store.headState(RECORD).orElseThrow()));
        assertEquals(DecisionStore.SaveResult.REVISION_LIMIT, store.applyRemote(beyond));
        assertEquals(1, store.verifiedHeads(10).size());
        assertEquals(DecisionStore.MAX_REVISIONS_PER_RECORD, store.head(RECORD).orElseThrow().revision());
        assertFalse(Files.exists(root.resolve("conflicts").resolve(RECORD.toString())));
    }

    private static Path revisionFile(Path root, UUID recordId) {
        return root.resolve("decisions")
                .resolve(recordId.toString())
                .resolve("1.sdr");
    }

    private static void flipLastByte(Path file) throws java.io.IOException {
        byte[] bytes = Files.readAllBytes(file);
        bytes[bytes.length - 1] ^= 1;
        Files.write(file, bytes);
    }
}
