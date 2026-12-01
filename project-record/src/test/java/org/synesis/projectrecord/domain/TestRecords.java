package org.synesis.projectrecord.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.synesis.link.identity.NodeIdentity;

/**
 * Builds signed constraint revisions for tests in any package, since the record factory is package-private.
 */
public final class TestRecords {

    // region Constants

    /**
     * Fixed provenance time, so records with the same content encode identically.
     */
    public static final Instant TIME = Instant.parse("2026-01-01T00:00:00Z");

    // endregion

    // region Helpers

    /**
     * Not instantiable; all methods are static.
     */
    private TestRecords() {
    }

    /**
     * Creates one signed, active BLOCK constraint revision owned by the signer.
     *
     * @param signer    owner and signer
     * @param projectId project namespace
     * @param recordId  decision identity
     * @param revision  revision number
     * @param previous  predecessor digest, or null for revision one
     * @param title     title, which also makes revisions with the same number differ
     * @return signed revision
     * @throws Exception if signing fails
     */
    public static DecisionRecord revision(NodeIdentity signer, UUID projectId, UUID recordId, long revision, byte[] previous, String title) throws Exception {
        return DecisionRecord.createConstraint(projectId, recordId, revision, previous, signer.nodeId(), signer.nodeId(), DecisionStatus.PROPOSED, TIME, TIME, title, "rationale",
                List.of(new DecisionEvidence("test", "reference", new byte[DecisionRecord.DIGEST_BYTES])),
                new DecisionRecord.ConstraintPayload(ProjectConstraint.Effect.BLOCK, ProjectConstraint.ConstraintStatus.ACTIVE, List.of("src/**"), List.of()), signer);
    }

    // endregion
}
