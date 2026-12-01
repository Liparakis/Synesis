package org.synesis.coordination.collaboration;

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
import org.synesis.coordination.application.WorkGroupService;
import org.synesis.coordination.application.WorkIntentService;
import org.synesis.coordination.domain.collaboration.CollaborationCodec;
import org.synesis.coordination.domain.collaboration.LaneGrant;
import org.synesis.coordination.domain.collaboration.NoChangeCompletion;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.WorkGroup;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.link.identity.NodeIdentity;

/**
 * Verifies the explicit, durable no-change completion transition.
 */
final class NoChangeCompletionTest {

    // region Constants

    /**
     * The path a lane in most tests claims.
     */
    private static final String VERIFICATION_PATH = "verification.py";

    /**
     * The path claimed by the first of two sibling lanes.
     */
    private static final String A_PATH = "verification-a.py";

    /**
     * The path claimed by the second of two sibling lanes.
     */
    private static final String B_PATH = "verification-b.py";

    /**
     * The participant that holds a review grant.
     */
    private static final String REVIEWER_AGENT = "agt-reviewer";

    // endregion

    // region Tests

    /**
     * Completing the last lane without a change releases its claim and completes the group, with one release and one
     * status event.
     */
    @Test
    void lastNoChangeIntentReleasesClaimsAndCompletesGroup(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        WorkIntent intent = intent(project, "agt-verifier", VERIFICATION_PATH, UUID.randomUUID());
        var service = new WorkIntentService(new PredictionEventStore(temp, project), identity);
        assertTrue(service.announce(intent).acquired());

        NoChangeCompletion completion = completion(temp, project, intent);
        assertEquals(completion, service.completeNoChange(completion));

        var replayed = new PredictionEventStore(temp, project);
        assertTrue(replayed.collaborationProjection().activeIntents().isEmpty());
        assertEquals(WorkGroup.Status.COMPLETED,
                replayed.workGroupProjection().group(intent.workGroupId()).orElseThrow().status());
        assertEquals(VERIFICATION_PATH, intent.selectors().getFirst().value());
        assertEquals(1,
                replayed.events().stream().filter(event -> event.type() == PredictionEventType.WORK_INTENT_RELEASED)
                        .count());
        assertEquals(1,
                replayed.events().stream()
                        .filter(event -> event.type() == PredictionEventType.WORK_GROUP_STATUS_CHANGED).count());
        assertFalse(service.owns(intent.participant(), intent.selectors().getFirst()));
    }

    /**
     * s7a-run2: another reviewer was admitted first, so this reviewer's lane waits for a producer that is not coming and, open,
     * keeps its group ACTIVE for ever; each computer's run waited on the other's open lane until the run timed out.
     */
    @Test
    void aReviewerLaneNothingInItsGroupCanUseIsReleasedAndTheGroupCloses(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        var group = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        var service = new WorkIntentService(new PredictionEventStore(temp, project), identity);
        new WorkGroupService(new PredictionEventStore(temp, project), identity).create(new WorkGroup(group, project, "goal", "acceptance", 1, WorkGroup.Status.ACTIVE));
        WorkIntent producer = intent(project, "agt-producer", VERIFICATION_PATH, group);
        var reviewerId = UUID.randomUUID();
        var reviewer = new WorkIntent(reviewerId, project, "agt-late-reviewer", "codex", UUID.randomUUID(), "Review", "Reviewed", "base-commit",
                List.of(ResourceSelector.pathExact("reviews/verification.md")), 1, group, WorkIntent.defaultAuthorityLineage(reviewerId),
                WorkIntent.Status.ANNOUNCED, WorkIntent.Role.REVIEWER, List.of(ResourceSelector.pathExact(VERIFICATION_PATH)));
        assertTrue(service.announce(producer).acquired());
        assertTrue(service.announce(reviewer).acquired());
        assertEquals(0, service.releaseStrandedReviewerLanes(), "the producer is still working: the reviewer may yet be given its snapshot");

        service.completeNoChange(completion(temp, project, producer));

        var held = new PredictionEventStore(temp, project);
        assertEquals(WorkGroup.Status.ACTIVE, held.workGroupProjection().group(group).orElseThrow().status(), "the reviewer lane holds the group open");
        assertEquals(1, service.releaseStrandedReviewerLanes());
        var after = new PredictionEventStore(temp, project);
        assertTrue(after.collaborationProjection().activeIntents().isEmpty());
        assertEquals(WorkGroup.Status.COMPLETED, after.workGroupProjection().group(group).orElseThrow().status());
        assertEquals(0, service.releaseStrandedReviewerLanes(), "nothing is released twice");
    }

    /**
     * Detaching a lane ends its activity but leaves the group active with no status event.
     */
    @Test
    void providerDetachDoesNotSilentlyCompleteTheGroup(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        WorkIntent intent = intent(project, "agt-exited", VERIFICATION_PATH, UUID.randomUUID());
        var service = new WorkIntentService(new PredictionEventStore(temp, project), identity);
        assertTrue(service.announce(intent).acquired());

        service.detach(intent.participant());

        var replayed = new PredictionEventStore(temp, project);
        assertEquals(WorkGroup.Status.ACTIVE,
                replayed.workGroupProjection().group(intent.workGroupId()).orElseThrow().status());
        assertTrue(replayed.collaborationProjection().activeIntents().isEmpty());
        assertEquals(0,
                replayed.events().stream()
                        .filter(event -> event.type() == PredictionEventType.WORK_GROUP_STATUS_CHANGED).count());
    }

    /**
     * Repeating a no-change completion returns the same result and writes no further events.
     */
    @Test
    void completionIsIdempotentAndDoesNotDuplicateTerminalEvents(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        WorkIntent intent = intent(project, "agt-retry", VERIFICATION_PATH, UUID.randomUUID());
        var service = new WorkIntentService(new PredictionEventStore(temp, project), identity);
        assertTrue(service.announce(intent).acquired());

        NoChangeCompletion completion = completion(temp, project, intent);
        service.completeNoChange(completion);
        int eventsAfterFirst = new PredictionEventStore(temp, project).events().size();
        assertEquals(completion, service.completeNoChange(completion));

        var replayed = new PredictionEventStore(temp, project);
        assertEquals(eventsAfterFirst, replayed.events().size());
        assertEquals(1,
                replayed.events().stream().filter(event -> event.type() == PredictionEventType.WORK_INTENT_RELEASED)
                        .count());
        assertEquals(1,
                replayed.events().stream()
                        .filter(event -> event.type() == PredictionEventType.WORK_GROUP_STATUS_CHANGED).count());
    }

    /**
     * A group that no lane joined is not open work, while an announced lane is.
     */
    @Test
    void workGroupThatNeverReceivedALaneIsNotOpenWork(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        var group = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        WorkIntent only = intent(project, "agt-only", A_PATH, group);
        var service = new WorkIntentService(new PredictionEventStore(temp, project), identity);
        assertTrue(service.announce(only).acquired());
        new WorkGroupService(new PredictionEventStore(temp, project), identity)
                .create(new WorkGroup(UUID.randomUUID(), project, "Created ahead of its lanes", "Never used", 1, WorkGroup.Status.ACTIVE));
        assertTrue(WorkIntentService.hasOpenWork(new PredictionEventStore(temp, project)), "the announced lane is open");

        service.completeNoChange(completion(temp, project, only));

        var replayed = new PredictionEventStore(temp, project);
        assertEquals(2, replayed.workGroupProjection().groups().size());
        assertTrue(WorkIntentService.hasHadWork(replayed));
        assertFalse(WorkIntentService.hasOpenWork(replayed), "the group nobody joined holds no work");
    }

    /**
     * Cancelling the only lane of a group cancels the group.
     */
    @Test
    void cancellingTheOnlyLaneOfAGroupCancelsTheGroup(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        var group = UUID.randomUUID();
        WorkIntent only = intent(project, "agt-only", "docs/usage.md", group);
        var service = new WorkIntentService(new PredictionEventStore(temp, project),
                NodeIdentity.generate());
        assertTrue(service.announce(only).acquired());

        service.cancel("agt-only");

        var replayed = new PredictionEventStore(temp, project);
        assertEquals(WorkGroup.Status.CANCELLED, replayed.workGroupProjection().group(group).orElseThrow().status());
    }

    /**
     * Cancelling one lane leaves the group active for its sibling.
     */
    @Test
    void cancellingOneLaneLeavesTheGroupOpenForItsSibling(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        var group = UUID.randomUUID();
        WorkIntent first = intent(project, "agt-first", A_PATH, group);
        WorkIntent second = intent(project, "agt-second", B_PATH, group);
        var service = new WorkIntentService(new PredictionEventStore(temp, project),
                NodeIdentity.generate());
        assertTrue(service.announce(first).acquired());
        assertTrue(service.announce(second).acquired());

        service.cancel("agt-first");

        var replayed = new PredictionEventStore(temp, project);
        assertEquals(WorkGroup.Status.ACTIVE, replayed.workGroupProjection().group(group).orElseThrow().status());
        assertTrue(replayed.collaborationProjection().intent(second.intentId()).isPresent());
    }

    /**
     * Cancelling the last open lane completes a group whose other lane already finished.
     */
    @Test
    void cancellingTheLastOpenLaneCompletesAGroupWhoseOtherLaneFinished(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        var group = UUID.randomUUID();
        WorkIntent finished = intent(project, "agt-finished", A_PATH, group);
        WorkIntent cancelled = intent(project, "agt-cancelled", B_PATH, group);
        var service = new WorkIntentService(new PredictionEventStore(temp, project),
                NodeIdentity.generate());
        assertTrue(service.announce(finished).acquired());
        assertTrue(service.announce(cancelled).acquired());
        service.completeNoChange(completion(temp, project, finished));

        service.cancel("agt-cancelled");

        var replayed = new PredictionEventStore(temp, project);
        assertEquals(WorkGroup.Status.COMPLETED, replayed.workGroupProjection().group(group).orElseThrow().status());
    }

    /**
     * A group stays active until its second lane completes too.
     */
    @Test
    void siblingIntentKeepsGroupActiveUntilItAlsoCompletes(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        var group = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        WorkIntent first = intent(project, "agt-first", A_PATH, group);
        WorkIntent second = intent(project, "agt-second", B_PATH, group);
        var service = new WorkIntentService(new PredictionEventStore(temp, project), identity);
        assertTrue(service.announce(first).acquired());
        assertTrue(service.announce(second).acquired());

        service.completeNoChange(completion(temp, project, first));
        var afterFirst = new PredictionEventStore(temp, project);
        assertEquals(WorkGroup.Status.ACTIVE, afterFirst.workGroupProjection().group(group).orElseThrow().status());
        assertTrue(afterFirst.collaborationProjection().intent(second.intentId()).isPresent());

        service.completeNoChange(completion(temp, project, second));
        var afterSecond = new PredictionEventStore(temp, project);
        assertEquals(WorkGroup.Status.COMPLETED, afterSecond.workGroupProjection().group(group).orElseThrow().status());
    }

    /**
     * A completion with a stale claim epoch, group version or expected revision is rejected and the lane stays.
     */
    @Test
    void staleEpochGroupVersionAndRevisionAreRejected(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        WorkIntent intent = intent(project, "agt-stale", VERIFICATION_PATH, UUID.randomUUID());
        var service = new WorkIntentService(new PredictionEventStore(temp, project), identity);
        assertTrue(service.announce(intent).acquired());

        NoChangeCompletion valid = completion(temp, project, intent);
        assertThrows(IOException.class,
                () -> service.completeNoChange(new NoChangeCompletion(valid.intentId(),
                        valid.workGroupId(),
                        valid.participant(),
                        valid.provider(),
                        valid.bindingIdentity(),
                        valid.authorityLineageId(),
                        valid.claimEpoch() + 1,
                        valid.workGroupVersion(),
                        valid.expectedRevision(),
                        valid.workspaceCommit(),
                        valid.summary())));
        assertThrows(IOException.class,
                () -> service.completeNoChange(new NoChangeCompletion(valid.intentId(),
                        valid.workGroupId(),
                        valid.participant(),
                        valid.provider(),
                        valid.bindingIdentity(),
                        valid.authorityLineageId(),
                        valid.claimEpoch(),
                        valid.workGroupVersion() + 1,
                        valid.expectedRevision(),
                        valid.workspaceCommit(),
                        valid.summary())));
        assertThrows(IOException.class,
                () -> service.completeNoChange(new NoChangeCompletion(valid.intentId(),
                        valid.workGroupId(),
                        valid.participant(),
                        valid.provider(),
                        valid.bindingIdentity(),
                        valid.authorityLineageId(),
                        valid.claimEpoch(),
                        valid.workGroupVersion(),
                        valid.expectedRevision() - 1,
                        valid.workspaceCommit(),
                        valid.summary())));

        var replayed = new PredictionEventStore(temp, project);
        assertTrue(replayed.collaborationProjection().intent(intent.intentId()).isPresent());
    }

    /**
     * A pending review grant blocks a no-change completion with the review obligation message.
     */
    @Test
    void pendingGrantBlocksNoChangeCompletion(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        WorkIntent intent = intent(project, "agt-owner", VERIFICATION_PATH, UUID.randomUUID());
        var service = new WorkIntentService(new PredictionEventStore(temp, project), identity);
        assertTrue(service.announce(intent).acquired());
        new WorkGroupService(new PredictionEventStore(temp, project), identity).issue(new LaneGrant(UUID.randomUUID(),
                intent.workGroupId(),
                intent.intentId(),
                REVIEWER_AGENT,
                intent.version(),
                true));

        IOException failure = assertThrows(IOException.class,
                () -> service.completeNoChange(completion(temp, project, intent)));
        assertEquals("NO_CHANGE_REVIEW_OBLIGATION", failure.getMessage());
        assertTrue(new PredictionEventStore(temp, project).collaborationProjection().intent(intent.intentId())
                .isPresent());
    }

    /**
     * A consumed review grant without a decision blocks a no-change completion.
     */
    @Test
    void consumedUnvalidatedReviewGrantBlocksNoChangeCompletion(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        WorkIntent intent = intent(project, "agt-owner", VERIFICATION_PATH, UUID.randomUUID());
        var service = new WorkIntentService(new PredictionEventStore(temp, project), identity);
        assertTrue(service.announce(intent).acquired());
        var grantId = UUID.randomUUID();
        new WorkGroupService(new PredictionEventStore(temp, project), identity).issue(new LaneGrant(grantId,
                intent.workGroupId(),
                intent.intentId(),
                REVIEWER_AGENT,
                intent.version(),
                true));
        new WorkGroupService(new PredictionEventStore(temp, project), identity).consume(grantId,
                REVIEWER_AGENT,
                intent.intentId(),
                intent.version());

        IOException failure = assertThrows(IOException.class,
                () -> service.completeNoChange(completion(temp, project, intent)));
        assertEquals("NO_CHANGE_REVIEW_OBLIGATION", failure.getMessage());
        assertTrue(new PredictionEventStore(temp, project).collaborationProjection().intent(intent.intentId())
                .isPresent());
    }

    /**
     * Heartbeats written after the completion was prepared do not make it stale and the completion still applies.
     */
    @Test
    void heartbeatsAfterProjectionDoNotStaleTheCompletion(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        var group = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        WorkIntent finishing = intent(project, "agt-finishing", A_PATH, group);
        WorkIntent polling = intent(project, "agt-polling", B_PATH, group);
        var service = new WorkIntentService(new PredictionEventStore(temp, project), identity);
        assertTrue(service.announce(finishing).acquired());
        assertTrue(service.announce(polling).acquired());

        NoChangeCompletion projected = completion(temp, project, finishing);
        oldHeartbeat(temp, project, identity, polling.participant());
        oldHeartbeat(temp, project, identity, finishing.participant());

        var beforeFinish = new PredictionEventStore(temp, project);
        assertEquals(projected.expectedRevision() + 2, beforeFinish.headSequence());
        assertTrue(beforeFinish.unchangedSince(projected.expectedRevision()));
        assertTrue(beforeFinish.unchangedSince(beforeFinish.headSequence()));
        assertFalse(beforeFinish.unchangedSince(beforeFinish.headSequence() + 1));
        assertFalse(beforeFinish.unchangedSince(-1));

        assertEquals(projected, service.completeNoChange(projected));

        // A fresh replay applies the projection's own validation of the recorded revision.
        var replayed = new PredictionEventStore(temp, project);
        assertTrue(replayed.collaborationProjection().intent(finishing.intentId()).isEmpty());
        assertTrue(replayed.collaborationProjection().noChangeCompletion(finishing.intentId()).isPresent());
        assertTrue(replayed.collaborationProjection().intent(polling.intentId()).isPresent());
    }

    /**
     * A state change after the completion was prepared makes it stale and it is rejected.
     */
    @Test
    void stateChangeAfterProjectionStillStalesTheCompletion(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        var group = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        WorkIntent finishing = intent(project, "agt-finishing", A_PATH, group);
        WorkIntent polling = intent(project, "agt-polling", B_PATH, group);
        var service = new WorkIntentService(new PredictionEventStore(temp, project), identity);
        assertTrue(service.announce(finishing).acquired());
        assertTrue(service.announce(polling).acquired());

        NoChangeCompletion projected = completion(temp, project, finishing);
        oldHeartbeat(temp, project, identity, polling.participant());
        assertTrue(service.announce(intent(project, "agt-late", "verification-c.py", group)).acquired());
        oldHeartbeat(temp, project, identity, polling.participant());

        assertFalse(new PredictionEventStore(temp, project).unchangedSince(projected.expectedRevision()));
        assertThrows(IOException.class, () -> service.completeNoChange(projected));
        assertTrue(new PredictionEventStore(temp, project).collaborationProjection().intent(finishing.intentId()).isPresent());
    }

    // endregion

    // region Helpers

    /**
     * Builds an announced verification lane in a group.
     */
    private static WorkIntent intent(UUID project, String participant, String path, UUID group) {
        var intentId = UUID.randomUUID();
        return new WorkIntent(intentId,
                project,
                participant,
                "codex",
                UUID.randomUUID(),
                "Verify the repository",
                "Verification succeeds without mutation",
                "base-commit",
                List.of(ResourceSelector.pathExact(path)),
                1,
                group,
                WorkIntent.defaultAuthorityLineage(intentId),
                WorkIntent.Status.ANNOUNCED);
    }

    /**
     * Builds the no-change completion of a lane from the current state of the store.
     */
    private static NoChangeCompletion completion(Path temp, UUID project, WorkIntent intent) throws Exception {
        var store = new PredictionEventStore(temp, project);
        WorkGroup group = store.workGroupProjection().group(intent.workGroupId()).orElseThrow();
        return new NoChangeCompletion(intent.intentId(),
                intent.workGroupId(),
                intent.participant(),
                intent.provider(),
                "binding-" + intent.participant(),
                intent.authorityLineageId(),
                intent.version(),
                group.version(),
                store.headSequence(),
                intent.baseCommit(),
                "Verification completed successfully; no repository mutation was required");
    }

    /** Appends a heartbeat the way logs written before activity left the log hold them. */
    private static void oldHeartbeat(Path temp, UUID project, NodeIdentity identity, String participant) throws Exception {
        new PredictionEventStore(temp, project).append(UUID.randomUUID(), PredictionEventType.PARTICIPANT_HEARTBEAT,
                identity.nodeId(), CollaborationCodec.encodeHeartbeat(participant), identity);
    }

    // endregion
}
