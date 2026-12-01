package org.synesis.coordination.collaboration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.ProjectionValidation;
import org.synesis.coordination.application.WorkGroupService;
import org.synesis.coordination.domain.collaboration.LaneGrant;
import org.synesis.coordination.domain.collaboration.WorkGroup;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.link.identity.NodeIdentity;

/**
 * Verifies targeted, epoch-fenced continuation grant behavior.
 */
final class WorkGroupServiceTest {

    // region Constants

    /**
     * The participant a lane grant is issued to.
     */
    private static final String TARGET_AGENT = "agt-target";

    /**
     * The participant a review grant is issued to.
     */
    private static final String REVIEWER_AGENT = "agt-reviewer";

    // endregion

    // region Tests

    /**
     * A single-use grant is consumed once by its target, cannot be consumed again or under another ID, and the group
     * closes as completed.
     */
    @Test
    void singleUseGrantIsTargetedAndCannotReplay(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        var groupId = UUID.randomUUID();
        var intentId = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        var service = new WorkGroupService(new PredictionEventStore(temp, project), identity);
        service.create(new WorkGroup(groupId, project, "parallel", "tests", 1, WorkGroup.Status.ACTIVE));
        var grantId = UUID.randomUUID();
        service.issue(new LaneGrant(grantId, groupId, intentId, TARGET_AGENT, 3, true));
        service.consume(grantId, TARGET_AGENT, intentId, 3);
        assertThrows(Exception.class, () -> service.consume(grantId, TARGET_AGENT, intentId, 3));
        assertThrows(Exception.class, () -> service.consume(UUID.randomUUID(), TARGET_AGENT, intentId, 3));
        assertEquals(1, new PredictionEventStore(temp, project).workGroupProjection().groups().size());
        service.close(groupId, WorkGroup.Status.COMPLETED, 1);
        assertEquals(WorkGroup.Status.COMPLETED,
                new PredictionEventStore(temp, project).workGroupProjection().group(groupId).orElseThrow().status());
    }

    /**
     * A revoked grant cannot be consumed.
     */
    @Test
    void revokedGrantCannotBeConsumed(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        var groupId = UUID.randomUUID();
        var intentId = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        var service = new WorkGroupService(new PredictionEventStore(temp, project), identity);
        service.create(new WorkGroup(groupId, project, "delegation", "revoke", 1, WorkGroup.Status.ACTIVE));
        var grantId = UUID.randomUUID();
        service.issue(new LaneGrant(grantId, groupId, intentId, TARGET_AGENT, 4, true));
        service.revoke(grantId);
        assertThrows(Exception.class, () -> service.consume(grantId, TARGET_AGENT, intentId, 4));
    }

    /** A grant consumed on one computer and revoked on another is finished: it obliges nobody, as a revoked one never taken does not. */
    @Test
    void aConsumedGrantThatWasRevokedIsNoLongerUnresolved(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        var groupId = UUID.randomUUID();
        var intentId = UUID.randomUUID();
        var service = new WorkGroupService(new PredictionEventStore(temp, project), NodeIdentity.generate());
        service.create(new WorkGroup(groupId, project, "review", "revoked after use", 1, WorkGroup.Status.ACTIVE));
        var grantId = UUID.randomUUID();
        service.issue(new LaneGrant(grantId, groupId, intentId, REVIEWER_AGENT, 1, true));
        service.consume(grantId, REVIEWER_AGENT, intentId, 1);
        var consumed = new PredictionEventStore(temp, project).workGroupProjection();
        assertEquals(true, consumed.grantUnresolved(new org.synesis.coordination.domain.identity.LaneGrantId(grantId)));
        service.revoke(grantId);
        assertEquals(false, new PredictionEventStore(temp, project).workGroupProjection().grantUnresolved(new org.synesis.coordination.domain.identity.LaneGrantId(grantId)));
    }

    /**
     * A grant cannot be consumed by a participant other than the one it targets.
     */
    @Test
    void grantCannotBeConsumedByWrongReviewer(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        var groupId = UUID.randomUUID();
        var intentId = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        var service = new WorkGroupService(new PredictionEventStore(temp, project), identity);
        service.create(new WorkGroup(groupId, project, "review", "decision", 1, WorkGroup.Status.ACTIVE));
        var grantId = UUID.randomUUID();
        service.issue(new LaneGrant(grantId, groupId, intentId, REVIEWER_AGENT, 1, true));
        assertThrows(Exception.class, () -> service.consume(grantId, "agt-other", intentId, 1));
        service.consume(grantId, REVIEWER_AGENT, intentId, 1);
    }

    /**
     * Validating each work group event on a copy gives the same result as applying it and leaves the projection
     * untouched.
     */
    @Test
    void workGroupValidationMatchesApplyOnACopyAndLeavesTheProjectionUntouched(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        var groupId = UUID.randomUUID();
        var intentId = UUID.randomUUID();
        var grantId = UUID.randomUUID();
        var service = new WorkGroupService(new PredictionEventStore(temp, project),
                NodeIdentity.generate());
        service.create(new WorkGroup(groupId, project, "parallel", "tests", 1, WorkGroup.Status.ACTIVE));
        service.issue(new LaneGrant(grantId, groupId, intentId, TARGET_AGENT, 3, true));
        service.consume(grantId, TARGET_AGENT, intentId, 3);
        service.close(groupId, WorkGroup.Status.COMPLETED, 1);

        ProjectionValidation.assertValidateMatchesApplyOnCopy(new PredictionEventStore(temp, project).events());
    }

    // endregion
}
