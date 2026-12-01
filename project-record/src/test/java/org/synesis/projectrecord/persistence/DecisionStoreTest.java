package org.synesis.projectrecord.persistence;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.projectrecord.domain.DecisionRecord;
import org.synesis.projectrecord.domain.TestRecords;

/**
 * Verifies immutable heads, append results, corruption detection, and fail-closed recovery.
 */
final class DecisionStoreTest {

    // region Constants

    /**
     * Project every test record belongs to.
     */
    private static final UUID PROJECT = UUID.fromString("33333333-3333-3333-3333-333333333333");

    /**
     * Decision identity most tests append to.
     */
    private static final UUID RECORD = UUID.fromString("44444444-4444-4444-4444-444444444444");

    /**
     * Snapshot bound large enough for every test.
     */
    private static final int HEADS = 10;

    // endregion

    // region Fields

    /**
     * Fresh store directory for each test.
     */
    @TempDir
    Path root;

    /**
     * Signer of the chains {@link #storeWithRevisions(int)} builds.
     */
    private NodeIdentity signer;

    // endregion

    // region Tests

    /**
     * A duplicate, a stale base and a divergent revision each leave the head where it was.
     */
    @Test
    void duplicateStaleAndConflictNeverOverwriteHead() throws Exception {
        var signer = NodeIdentity.generate();
        var store = new DecisionStore(root, PROJECT);
        var first = record(signer, 1, null, "one");
        assertEquals(DecisionStore.SaveResult.APPLIED, store.save(first, null));
        var firstHead = store.readHead(RECORD);
        assertEquals(DecisionStore.SaveResult.DUPLICATE, store.save(first, null));

        var second = record(signer, 2, first.digest(), "two");
        assertEquals(DecisionStore.SaveResult.STALE_BASE, store.save(second, null));
        assertEquals(DecisionStore.SaveResult.APPLIED, store.save(second, firstHead));
        var divergent = record(signer, 3, first.digest(), "divergent");
        assertEquals(DecisionStore.SaveResult.CONFLICT, store.save(divergent, store.readHead(RECORD)));
        assertEquals(2, DecisionStore.readVerifiedHeads(root, PROJECT, HEADS).getFirst().revision());
    }

    /**
     * A record cannot change owner by appending, neither through save nor through a file placed on disk.
     */
    @Test
    void revisionSignedByAnotherOwnerCannotExtendTheChain() throws Exception {
        var owner = NodeIdentity.generate();
        var store = new DecisionStore(root, PROJECT);
        var first = record(owner, 1, null, "one");
        assertEquals(DecisionStore.SaveResult.APPLIED, store.save(first, null));

        var takeover = record(NodeIdentity.generate(), 2, first.digest(), "takeover");
        assertEquals(DecisionStore.SaveResult.CONFLICT, store.save(takeover, store.readHead(RECORD)));
        assertEquals(1, DecisionStore.readVerifiedHeads(root, PROJECT, HEADS).getFirst().revision());

        // A takeover written straight to disk is refused when the store is opened
        Files.write(revisionFile(2), takeover.encoded());
        assertEquals("broken revision chain", assertThrows(IOException.class, () -> new DecisionStore(root, PROJECT)).getMessage());
    }

    /**
     * A lost head is rebuilt on open, while a corrupt revision fails the open.
     */
    @Test
    void corruptionIsRejectedAndMissingHeadRecoversOnRestart() throws Exception {
        var signer = NodeIdentity.generate();
        var first = record(signer, 1, null, "one");
        assertEquals(DecisionStore.SaveResult.APPLIED, new DecisionStore(root, PROJECT).save(first, null));
        Files.delete(headFile());
        var restarted = new DecisionStore(root, PROJECT);
        assertEquals(first.digestHex(), DecisionStore.readVerifiedHeads(root, PROJECT, HEADS).getFirst().digestHex());

        flipLastByte(revisionFile(1));
        assertThrows(IOException.class, () -> new DecisionStore(root, PROJECT));
    }

    /**
     * Lost revision files fail every read path rather than silently rolling the head back, and the head is left as it was.
     */
    @Test
    void headAheadOfItsRevisionsFailsClosedInsteadOfMovingBackwards() throws Exception {
        var store = storeWithRevisions(5);
        Files.delete(revisionFile(5));
        Files.delete(revisionFile(4));
        var head = Files.readAllBytes(headFile());

        var expected = "decision head does not match its revisions: head revision 5, newest revision 3";
        assertEquals(expected, assertThrows(IOException.class, () -> new DecisionStore(root, PROJECT)).getMessage());
        assertEquals(expected, assertThrows(IOException.class, () -> DecisionStore.readVerifiedHeads(root, PROJECT, HEADS)).getMessage());
        assertArrayEquals(head, Files.readAllBytes(headFile()));
    }

    /**
     * A head whose digest is not its revision's is corruption, not something to repair.
     */
    @Test
    void headWithAForeignDigestFailsClosed() throws Exception {
        storeWithRevisions(2);
        var head = Files.readAllBytes(headFile());
        head[head.length - 1] ^= 1;
        Files.write(headFile(), head);

        assertEquals("decision head does not match its revisions: head revision 2, newest revision 2",
                assertThrows(IOException.class, () -> new DecisionStore(root, PROJECT)).getMessage());
    }

    /**
     * The read-only snapshot sees what recovery would produce without rewriting a lagging or missing head.
     */
    @Test
    void readOnlySnapshotReportsALaggingHeadAtItsNewestRevisionAndWritesNothing() throws Exception {
        storeWithRevisions(3);
        var lagging = new DecisionStore(root.resolve("lagging"), PROJECT);
        var author = NodeIdentity.generate();
        var first = record(author, 1, null, "one");
        var second = record(author, 2, first.digest(), "two");
        assertEquals(DecisionStore.SaveResult.APPLIED, lagging.save(first, null));
        var headAtOne = Files.readAllBytes(root.resolve("lagging").resolve("heads").resolve(RECORD + ".head"));
        assertEquals(DecisionStore.SaveResult.APPLIED, lagging.save(second, lagging.readHead(RECORD)));
        // Simulate a crash between writing revision two and replacing the head
        Files.write(root.resolve("lagging").resolve("heads").resolve(RECORD + ".head"), headAtOne);

        List<DecisionRecord> heads = DecisionStore.readVerifiedHeads(root.resolve("lagging"), PROJECT, HEADS);
        assertEquals(2, heads.getFirst().revision());
        assertArrayEquals(headAtOne, Files.readAllBytes(root.resolve("lagging").resolve("heads").resolve(RECORD + ".head")));

        Files.delete(headFile());
        assertEquals(3, DecisionStore.readVerifiedHeads(root, PROJECT, HEADS).getFirst().revision());
        assertFalse(Files.exists(headFile()));
    }

    /**
     * The read-only snapshot of a profile without a store creates no directories.
     */
    @Test
    void readOnlySnapshotOfAMissingStoreIsEmptyAndCreatesNothing() throws Exception {
        var missing = root.resolve("missing");
        assertTrue(DecisionStore.readVerifiedHeads(missing, PROJECT, HEADS).isEmpty());
        assertFalse(Files.exists(missing));
    }

    /**
     * A revision with a bad signature is refused and nothing is written.
     */
    @Test
    void invalidSignatureCandidateIsNotPersisted() throws Exception {
        var store = new DecisionStore(root, PROJECT);
        var bytes = record(NodeIdentity.generate(), 1, null, "one").encoded();
        bytes[bytes.length - 1] ^= 1;
        var tampered = DecisionRecord.decode(bytes);
        assertFalse(tampered.verify());
        assertEquals(DecisionStore.SaveResult.CORRUPT, store.save(tampered, null));
        assertNull(store.readHead(RECORD));
    }

    /**
     * A stored revision whose signature no longer verifies fails the open with a precise message.
     */
    @Test
    void recoveryRejectsRevisionWithCorruptedSignature() throws Exception {
        new DecisionStore(root, PROJECT).save(record(NodeIdentity.generate(), 1, null, "one"), null);
        flipLastByte(revisionFile(1));
        assertEquals("invalid revision signature", assertThrows(IOException.class, () -> new DecisionStore(root, PROJECT)).getMessage());
    }

    /**
     * The store refuses to grow a chain past the length it would read back.
     */
    @Test
    void storeRefusesRevisionsItCouldNotReadBack() throws Exception {
        var store = storeWithRevisions(DecisionStore.MAX_REVISIONS_PER_RECORD);
        var tip = DecisionStore.readVerifiedHeads(root, PROJECT, HEADS).getFirst();
        var beyond = record(NodeIdentity.generate(), DecisionStore.MAX_REVISIONS_PER_RECORD + 1, tip.digest(), "beyond");
        var sameOwnerBeyond = TestRecords.revision(signer, PROJECT, RECORD, DecisionStore.MAX_REVISIONS_PER_RECORD + 1, tip.digest(), "beyond");

        assertEquals(DecisionStore.SaveResult.CONFLICT, store.save(beyond, store.readHead(RECORD)));
        assertEquals(DecisionStore.SaveResult.REVISION_LIMIT, store.save(sameOwnerBeyond, store.readHead(RECORD)));
        assertEquals(1, DecisionStore.readVerifiedHeads(root, PROJECT, HEADS).size());
        assertEquals(DecisionStore.MAX_REVISIONS_PER_RECORD, store.readHead(RECORD).revision());
    }

    // endregion

    // region Helpers

    /**
     * Opens a store in {@link #root} and appends a chain of revisions signed by {@link #signer}.
     *
     * @param count number of revisions
     * @return the open store
     * @throws Exception if signing or saving fails
     */
    private DecisionStore storeWithRevisions(int count) throws Exception {
        signer = NodeIdentity.generate();
        var store = new DecisionStore(root, PROJECT);
        DecisionRecord previous = null;
        for (var revision = 1; revision <= count; revision++) {
            var next = record(signer, revision, previous == null ? null : previous.digest(), "r" + revision);
            assertEquals(DecisionStore.SaveResult.APPLIED, store.save(next, store.readHead(RECORD)));
            previous = next;
        }
        return store;
    }

    /**
     * Creates one revision of {@link #RECORD}.
     *
     * @param signer   owner and signer
     * @param revision revision number
     * @param previous predecessor digest, or null for revision one
     * @param title    distinguishing title
     * @return signed revision
     * @throws Exception if signing fails
     */
    private static DecisionRecord record(NodeIdentity signer, long revision, byte[] previous, String title) throws Exception {
        return TestRecords.revision(signer, PROJECT, RECORD, revision, previous, title);
    }

    /**
     * Locates a revision file of {@link #RECORD} in {@link #root}.
     *
     * @param revision revision number
     * @return revision file
     */
    private Path revisionFile(long revision) {
        return root.resolve("decisions").resolve(RECORD.toString()).resolve(revision + ".sdr");
    }

    /**
     * Locates the head file of {@link #RECORD} in {@link #root}.
     *
     * @return head file
     */
    private Path headFile() {
        return root.resolve("heads").resolve(RECORD + ".head");
    }

    /**
     * Flips the last byte of a file, which for a revision corrupts its signature.
     *
     * @param file file to corrupt
     * @throws IOException if the file cannot be rewritten
     */
    private static void flipLastByte(Path file) throws IOException {
        var bytes = Files.readAllBytes(file);
        bytes[bytes.length - 1] ^= 1;
        Files.write(file, bytes);
    }

    // endregion
}
