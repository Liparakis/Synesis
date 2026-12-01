package org.synesis.coordination.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.synesis.coordination.domain.command.CoordinationCommand;
import org.synesis.coordination.domain.identity.TaskId;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.domain.task.CoordinationTask;
import org.synesis.coordination.domain.task.TaskClaim;
import org.synesis.coordination.exception.CoordinationSecurityException;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.link.identity.NodeIdentity;

/**
 * A service shares the project log with writers that append through their own freshly opened stores, as
 * {@link ProjectAppends} does, so it must decide and report on the durable log and not on what it appended itself.
 */
class CoordinationServiceSharedLogTest {

    // region Fields

    /**
     * Project folder of the shared log.
     */
    private final Path root = tempRoot();

    /**
     * Project ID of the log.
     */
    private final UUID project = UUID.randomUUID();

    /**
     * ID of the task the commands create and claim.
     */
    private final UUID taskId = UUID.randomUUID();

    /**
     * Node that creates the task.
     */
    private final NodeIdentity requester;

    /**
     * Node that claims the task.
     */
    private final NodeIdentity owner;

    /**
     * Node that signs the appended events.
     */
    private final NodeIdentity coordinator;

    // endregion

    // region Tests

    /**
     * Submitting a command another writer already appended returns that event instead of appending again.
     */
    @Test
    void commandAppliedByAnotherWriterIsRecognizedAsDuplicate() throws Exception {
        var service = new CoordinationService(new PredictionEventStore(root, project), coordinator);
        CoordinationCommand create = createTask();
        PredictionEvent applied = appendThroughAnotherStore(create);

        PredictionEvent again = service.submit(create);

        assertEquals(applied.eventId(), again.eventId());
        assertEquals(1L, service.headSequence());
        assertEquals(1, new PredictionEventStore(root, project).events().size());
    }

    /**
     * A different command reusing an applied command ID is refused as reused and the head does not move.
     */
    @Test
    void anotherCommandUnderAnAppliedCommandIdentityIsRefused() throws Exception {
        var service = new CoordinationService(new PredictionEventStore(root, project), coordinator);
        CoordinationCommand create = createTask();
        service.submit(create);
        var other = new CoordinationTask(taskId, project, "other", "workspace.other", owner.nodeId(), "sup-b", "worker-b");
        var reused = CoordinationCommand.create(create.identity().value(), project, taskId, PredictionEventType.TASK_CREATED, owner.nodeId(),
                other.encoded(), owner);

        CoordinationSecurityException refused = assertThrows(CoordinationSecurityException.class, () -> service.submit(reused));

        assertEquals("COMMAND_ID_REUSED", refused.getMessage());
        assertEquals(1L, service.headSequence());
    }

    /**
     * State appended by another writer shows in the head, the replay and the projection, and a later claim builds on it.
     */
    @Test
    void stateAppendedByAnotherWriterIsVisibleToDecisionsAndReads() throws Exception {
        var service = new CoordinationService(new PredictionEventStore(root, project), coordinator);
        appendThroughAnotherStore(createTask());

        assertEquals(1L, service.headSequence());
        assertEquals(1L, service.replayAfter(0).size());
        assertTrue(service.coordinationProjection().task(new TaskId(taskId)).isPresent());

        PredictionEvent claimed = service.submit(claimTask());

        assertEquals(2L, claimed.sequence());
        assertEquals(owner.nodeId(),
                service.coordinationProjection().task(new TaskId(taskId)).orElseThrow().ownerNodeId());
    }

    // endregion

    // region Helpers

    /**
     * Creates the test with its three node identities.
     */
    CoordinationServiceSharedLogTest() throws GeneralSecurityException {
        requester = NodeIdentity.generate();
        owner = NodeIdentity.generate();
        coordinator = NodeIdentity.generate();
    }

    /**
     * Creates the temporary project folder.
     */
    private static Path tempRoot() {
        try {
            return Files.createTempDirectory("synesis-shared-log-");
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    /**
     * Builds the signed command that creates the task.
     */
    private CoordinationCommand createTask() throws Exception {
        var task = new CoordinationTask(taskId, project, "shared", "workspace.shared", requester.nodeId(),
                "sup-a", "worker-a");
        return CoordinationCommand.create(UUID.randomUUID(), project, taskId, PredictionEventType.TASK_CREATED,
                requester.nodeId(), task.encoded(), requester);
    }

    /**
     * Builds the signed command that claims the task.
     */
    private CoordinationCommand claimTask() throws Exception {
        var claim = new TaskClaim(taskId, owner.nodeId(), "sup-b", "worker-b");
        return CoordinationCommand.create(UUID.randomUUID(), project, taskId, PredictionEventType.TASK_CLAIMED,
                owner.nodeId(), claim.encoded(), owner);
    }

    /**
     * Appends a command through a freshly opened store, as another writer would.
     */
    private PredictionEvent appendThroughAnotherStore(CoordinationCommand command) throws Exception {
        return new PredictionEventStore(root, project).append(command.predictionId(), command.type(),
                coordinator.nodeId(), command.encoded(), coordinator);
    }

    // endregion
}
