package org.synesis.projectrecord.domain;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.projectrecord.persistence.DecisionStore;

/**
 * Verifies deterministic bounded SDR2 encoding and Ed25519 authenticity.
 */
final class DecisionRecordTest {

    // region Constants

    /**
     * Project every test record belongs to.
     */
    private static final UUID PROJECT = UUID.fromString("11111111-1111-1111-1111-111111111111");

    /**
     * Decision identity of every test record.
     */
    private static final UUID RECORD = UUID.fromString("22222222-2222-2222-2222-222222222222");

    /**
     * Byte offset of the owner node ID's first UTF-8 byte: magic, version, two UUIDs, type, revision, predecessor flag
     * and the owner's length prefix.
     */
    private static final int OWNER_OFFSET = 4 + 1 + 16 + 16 + 1 + 8 + 1 + 2;

    // endregion

    // region Tests

    /**
     * The same content signed twice encodes, digests and round-trips identically.
     *
     * @throws Exception if signing fails
     */
    @Test
    void encodingDigestAndSignatureAreDeterministic() throws Exception {
        var signer = NodeIdentity.generate();
        var first = TestRecords.revision(signer, PROJECT, RECORD, 1, null, "Use the bounded path");
        var second = TestRecords.revision(signer, PROJECT, RECORD, 1, null, "Use the bounded path");

        assertArrayEquals(first.encoded(), second.encoded());
        assertArrayEquals(first.digest(), second.digest());
        assertTrue(DecisionRecord.decode(first.encoded()).verify());
        assertArrayEquals(first.encoded(), DecisionRecord.decode(first.encoded()).encoded());
    }

    /**
     * Evidence given in any order encodes the same.
     *
     * @throws Exception if signing fails
     */
    @Test
    void evidenceOrderIsCanonicalized() throws Exception {
        var signer = NodeIdentity.generate();
        var alternateDigest = new byte[32];
        alternateDigest[0] = 2;
        var firstEvidence = new DecisionEvidence("b", "two", alternateDigest);
        var secondEvidence = new DecisionEvidence("a", "one", new byte[32]);
        assertArrayEquals(constraint(signer, "title", List.of(firstEvidence, secondEvidence)).encoded(), constraint(signer, "title", List.of(secondEvidence, firstEvidence)).encoded());
    }

    /**
     * A flipped signature byte fails verification, and oversized fields or records are refused.
     *
     * @throws Exception if signing fails
     */
    @Test
    void tamperingAndBoundsAreRejected() throws Exception {
        var signer = NodeIdentity.generate();
        var tampered = TestRecords.revision(signer, PROJECT, RECORD, 1, null, "title").encoded();
        tampered[tampered.length - 1] ^= 1;
        assertFalse(DecisionRecord.decode(tampered).verify());
        assertThrows(IllegalArgumentException.class, () -> constraint(signer, "x".repeat(DecisionRecord.MAX_TITLE_BYTES + 1), List.of(evidence())));
        assertThrows(IOException.class, () -> DecisionRecord.decode(new byte[DecisionRecord.MAX_BYTES + 1]));
    }

    /**
     * Invalid UTF-8 in a text field fails decoding.
     *
     * @throws Exception if signing fails
     */
    @Test
    void malformedUtf8IsRejected() throws Exception {
        var bytes = TestRecords.revision(NodeIdentity.generate(), PROJECT, RECORD, 1, null, "title").encoded();
        bytes[OWNER_OFFSET] = (byte) 0xC3;
        bytes[OWNER_OFFSET + 1] = (byte) 0x73;
        assertThrows(IOException.class, () -> DecisionRecord.decode(bytes));
    }

    /**
     * The scope bound is counted in UTF-8 bytes when a record is created, so the store never holds a record it cannot
     * decode.
     *
     * @param directory store directory
     * @throws Exception if signing or the store fails
     */
    @Test
    void constraintScopeBoundIsEnforcedInBytesAtCreationSoNoUndecodableRecordIsStored(@TempDir Path directory) throws Exception {
        var signer = NodeIdentity.generate();
        var longest = "a".repeat(1_024);
        var record = scoped(signer, List.of(longest));
        assertEquals(List.of(longest), DecisionRecord.decode(record.encoded()).constraintPayload().scopes());
        assertEquals(DecisionStore.SaveResult.APPLIED, new DecisionStore(directory, PROJECT).save(record, null));
        new DecisionStore(directory, PROJECT);

        assertThrows(IllegalArgumentException.class, () -> scoped(signer, List.of(longest + "a")));
        // 513 two-byte characters are 1,026 bytes but only 513 characters
        assertThrows(IllegalArgumentException.class, () -> scoped(signer, List.of("é".repeat(513))));
        assertThrows(IllegalArgumentException.class, () -> scoped(signer, List.of("./")));
    }

    // endregion

    // region Helpers

    /**
     * Creates evidence with a zero digest.
     *
     * @return evidence
     */
    private static DecisionEvidence evidence() {
        return new DecisionEvidence("test", "vector-1", new byte[32]);
    }

    /**
     * Creates a revision-one constraint with the given title and evidence.
     *
     * @param signer   owner and signer
     * @param title    title
     * @param evidence evidence references
     * @return signed record
     * @throws Exception if signing fails
     */
    private static DecisionRecord constraint(NodeIdentity signer, String title, List<DecisionEvidence> evidence) throws Exception {
        return DecisionRecord.createConstraint(PROJECT, RECORD, 1, null, signer.nodeId(), signer.nodeId(), DecisionStatus.PROPOSED, TestRecords.TIME, TestRecords.TIME, title, "rationale",
                evidence, payload(List.of("src/**")), signer);
    }

    /**
     * Creates a revision-one constraint with the given scopes.
     *
     * @param signer owner and signer
     * @param scopes scopes
     * @return signed record
     * @throws Exception if signing fails
     */
    private static DecisionRecord scoped(NodeIdentity signer, List<String> scopes) throws Exception {
        return DecisionRecord.createConstraint(PROJECT, RECORD, 1, null, signer.nodeId(), signer.nodeId(), DecisionStatus.ACCEPTED, TestRecords.TIME, TestRecords.TIME, "t", "r",
                List.of(evidence()), payload(scopes), signer);
    }

    /**
     * Creates an active BLOCK payload.
     *
     * @param scopes scopes
     * @return payload
     */
    private static DecisionRecord.ConstraintPayload payload(List<String> scopes) {
        return new DecisionRecord.ConstraintPayload(ProjectConstraint.Effect.BLOCK, ProjectConstraint.ConstraintStatus.ACTIVE, scopes, List.of());
    }

    // endregion
}
