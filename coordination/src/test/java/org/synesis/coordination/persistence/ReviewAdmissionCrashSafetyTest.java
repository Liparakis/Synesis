package org.synesis.coordination.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import org.synesis.coordination.domain.collaboration.CoordinationRequest;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.ReviewPolicy;
import org.synesis.coordination.domain.collaboration.WorkGroup;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.domain.task.SnapshotProvenance;
import org.synesis.coordination.domain.task.TaskSnapshotPayload;
import org.synesis.link.identity.NodeIdentity;

/**
 * Verifies a review candidate stays reserved across the accepted-response/grant crash window.
 */
final class ReviewAdmissionCrashSafetyTest {

    // region Constants

    /**
     * The base commit of the producer, the reviewer and the snapshot.
     */
    private static final String BASE_COMMIT = "base-commit";

    /**
     * The path the producer owns and the reviewers review.
     */
    private static final String BOARD_PATH = "src/board.py";

    // endregion

    // region Tests

    /**
     * After a crash between the accepted response and its grant, the candidate stays reserved against a competing
     * review, and replaying the response issues exactly one grant.
     */
    @Test
    void acceptedResponseReservesSnapshotUntilGrantReplay(@TempDir Path temp) throws Exception {
        Scenario scenario = prepare(temp.resolve("review-admission"));
        PredictionEventStore.setTestFaultInjector(boundary -> {
            if (boundary == PredictionEventStore.AppendBoundary.AFTER_PROJECTION) {
                throw new IOException("SIMULATED_PROCESS_LOSS_AFTER_ACCEPTED_RESPONSE");
            }
        });
        try {
            IOException crash = assertThrows(IOException.class,
                    () -> scenario.service().respond(scenario.producer().participant(),
                            scenario.request().requestId(),
                            CoordinationRequest.Status.ACCEPTED,
                            "candidate selected"));
            assertEquals("SIMULATED_PROCESS_LOSS_AFTER_ACCEPTED_RESPONSE", crash.getMessage());
        } finally {
            PredictionEventStore.clearTestFaultInjector();
        }

        var restarted = new PredictionEventStore(scenario.root(), scenario.project());
        assertEquals(CoordinationRequest.Status.ACCEPTED,
                restarted.collaborationProjection().requests().getFirst().status());
        assertTrue(restarted.workGroupProjection().grants().isEmpty());
        var recovered = new WorkIntentService(restarted, scenario.identity());

        IOException competingReview = assertThrows(IOException.class,
                () -> recovered.request(scenario.secondReviewer().participant(),
                        scenario.producer().intentId(),
                        CoordinationRequest.Kind.REVIEW,
                        "attempt to take the already accepted candidate",
                        scenario.snapshotId()));
        assertEquals("REVIEW_CANDIDATE_ALREADY_ASSIGNED", competingReview.getMessage());
        assertEquals(1,
                new PredictionEventStore(scenario.root(), scenario.project()).collaborationProjection().requests()
                        .size());

        recovered.respond(scenario.producer().participant(),
                scenario.request().requestId(),
                CoordinationRequest.Status.ACCEPTED,
                "replay accepted response");

        var converged = new PredictionEventStore(scenario.root(), scenario.project());
        assertEquals(1, converged.workGroupProjection().grants().size());
        assertEquals(scenario.snapshotId(), converged.workGroupProjection().grants().getFirst().snapshotId());
        assertEquals(1,
                converged.events().stream().filter(event -> event.type() == PredictionEventType.COORDINATION_RESPONDED)
                        .count());
    }

    // endregion

    // region Helpers

    /**
     * Builds a project with a producer lane that has published a snapshot, two reviewer lanes and a review request for
     * the first reviewer.
     */
    private static Scenario prepare(Path root) throws Exception {
        var projectId = UUID.randomUUID();
        var groupId = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        var store = new PredictionEventStore(root, projectId);
        new WorkGroupService(store, identity).create(new WorkGroup(groupId,
                projectId,
                "Build a board",
                "A published candidate receives independent review",
                1,
                WorkGroup.Status.ACTIVE,
                ReviewPolicy.mandatoryIndependent()));
        var producerId = UUID.randomUUID();
        var producer = new WorkIntent(producerId,
                projectId,
                "producer",
                "codex",
                UUID.randomUUID(),
                "Build a board",
                "Publish the board",
                BASE_COMMIT,
                List.of(ResourceSelector.pathExact(BOARD_PATH)),
                1,
                groupId,
                WorkIntent.defaultAuthorityLineage(producerId),
                WorkIntent.Status.ANNOUNCED,
                WorkIntent.Role.PRODUCER,
                List.of());
        WorkIntent reviewer = reviewer(projectId, groupId, "reviewer");
        WorkIntent secondReviewer = reviewer(projectId, groupId, "second-reviewer");
        var service = new WorkIntentService(store, identity);
        assertTrue(service.announce(producer).acquired());
        assertTrue(service.announce(reviewer).acquired());
        assertTrue(service.announce(secondReviewer).acquired());

        var snapshotId = "snap_review_admission_crash";
        var sessionId = "producer-session";
        var provenance = new SnapshotProvenance(groupId,
                producer.intentId(),
                producer.authorityLineageId(),
                producer.participant(),
                sessionId,
                producer.version(),
                List.of(),
                List.of(),
                List.of("PATH_EXACT:src/board.py"),
                "refs/synesis/snapshots/" + snapshotId,
                "integrity-" + snapshotId,
                "manifest-" + snapshotId);
        var snapshot = new TaskSnapshotPayload(producer.taskId(),
                snapshotId,
                identity.nodeId(),
                "supervisor",
                "worker",
                sessionId,
                BASE_COMMIT,
                "commit-" + snapshotId,
                List.of(BOARD_PATH),
                List.of(),
                "Board candidate",
                provenance,
                true);
        store.append(producer.taskId(),
                PredictionEventType.TASK_SNAPSHOT_CREATED,
                identity.nodeId(),
                snapshot.encode(),
                identity);
        CoordinationRequest request = service.request(reviewer.participant(),
                producer.intentId(),
                CoordinationRequest.Kind.REVIEW,
                "Review the immutable board candidate",
                snapshotId);
        return new Scenario(root, projectId, identity, service, producer, secondReviewer, request, snapshotId);
    }

    /**
     * Builds an announced reviewer lane for a participant.
     */
    private static WorkIntent reviewer(UUID projectId, UUID groupId, String participant) {
        var intentId = UUID.randomUUID();
        return new WorkIntent(intentId,
                projectId,
                participant,
                "codex",
                UUID.randomUUID(),
                "Review a board",
                "Review the published board candidate",
                BASE_COMMIT,
                List.of(ResourceSelector.pathExact("review/" + participant + ".md")),
                1,
                groupId,
                WorkIntent.defaultAuthorityLineage(intentId),
                WorkIntent.Status.ANNOUNCED,
                WorkIntent.Role.REVIEWER,
                List.of(ResourceSelector.pathExact(BOARD_PATH)));
    }

    // endregion

    // region Types

    /**
     * The project state a test starts from: the folder, the identity, the service, the lanes, the request and the
     * snapshot.
     */
    private record Scenario(Path root, UUID project, NodeIdentity identity, WorkIntentService service,
                            WorkIntent producer, WorkIntent secondReviewer, CoordinationRequest request,
                            String snapshotId) {}

    // endregion
}
