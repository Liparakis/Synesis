package org.synesis.workspace.application.agent.completion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.workspace.agent.AgentNextAction;
import org.synesis.workspace.agent.AgentResponse;
import org.synesis.workspace.agent.AgentStatus;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.agent.session.AgentSessionService;
import org.synesis.workspace.application.agent.session.SessionResolutionRequest;
import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.test.ProviderTestSupport;
import org.synesis.workspace.test.TestGit;

/**
 * Proves that concurrent and repeated {@code cancel_lane} calls for one lane record its cancellation once.
 */
class AgentTaskCancellationProposalFixTest {

    // region Constants

    /**
     * The provider of the lane.
     */
    private static final String PROVIDER = "codex";

    /**
     * The lane's connection.
     */
    private static final String CONNECTION = "conn-cancel-race";

    /**
     * How many cancels race each other.
     */
    private static final int CONTENDERS = 4;

    // endregion

    // region Tests

    /**
     * Racing cancels each succeed or are told to retry, and the task and the lane are each cancelled exactly once,
     * also after one more cancel.
     *
     * @param tempDir the test's folder
     * @throws Exception when the fixture cannot be created
     */
    @Test
    void concurrentCancelsAppendTheCancellationOnce(@TempDir Path tempDir) throws Exception {
        var location = announcedLane(tempDir.resolve("cancel-race"));
        var request = new AgentTaskCancellationService.CancelTaskRequest(location.root(), PROVIDER, CONNECTION, "No longer needed.");
        var start = new CountDownLatch(1);
        var results = new ArrayList<Future<AgentResponse>>();
        try (var pool = Executors.newFixedThreadPool(CONTENDERS)) {
            for (var i = 0; i < CONTENDERS; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return new AgentTaskCancellationService().cancelTask(request);
                }));
            }
            start.countDown();
            for (var result : results) {
                var response = result.get();
                assertTrue(response.status() == AgentStatus.COMPLETED || response.nextAction() == AgentNextAction.RETRY, String.valueOf(response));
            }
        }

        assertEquals(AgentStatus.COMPLETED, new AgentTaskCancellationService().cancelTask(request).status());
        assertEquals(1, count(location, PredictionEventType.TASK_CANCELLED));
        assertEquals(1, count(location, PredictionEventType.TASK_CANCELLATION_REQUESTED));
        assertEquals(1, count(location, PredictionEventType.PARTICIPANT_CANCELLED));
    }

    // endregion

    // region Fixture

    /**
     * Creates a project with one admitted session that has announced a lane.
     *
     * @param projectRoot where the project goes
     * @return the project
     * @throws Exception when the fixture cannot be created
     */
    private static ProjectLocation announcedLane(Path projectRoot) throws Exception {
        Files.createDirectories(projectRoot);
        TestGit.run(projectRoot, "init");
        TestGit.run(projectRoot, "config", "user.name", "Test User");
        TestGit.run(projectRoot, "config", "user.email", "test@example.com");
        Files.writeString(projectRoot.resolve("README.md"), "# Test Repo\n");
        TestGit.run(projectRoot, "add", ".");
        TestGit.run(projectRoot, "commit", "-m", "Initial commit");
        var projectService = new ProjectApplicationService();
        ProviderTestSupport.install(projectService.init(projectRoot).location(), PROVIDER);
        var location = projectService.locate(projectRoot);
        var bindings = new ProviderSessionBindingService();
        var binding = bindings.ensure(location, PROVIDER, CONNECTION).binding();
        bindings.verifyWorkspaceTrust(location, PROVIDER, binding.sessionId(), Path.of(binding.worktreePath()));
        assertEquals(AgentStatus.READY, new AgentSessionService().ensureSession(new SessionResolutionRequest(projectRoot, PROVIDER, CONNECTION, null, false)).status());
        assertTrue(new WorkspaceCollaborationService().announce(projectRoot, PROVIDER, CONNECTION, "cancel race", "release", List.of(ResourceSelector.pathExact("src/race.py"))).acquired());
        return location;
    }

    /**
     * Counts the log entries of one type.
     *
     * @param location the project
     * @param type     the entry type
     * @return how many there are
     * @throws Exception when the log cannot be read
     */
    private static long count(ProjectLocation location, PredictionEventType type) throws Exception {
        return location.openCoordinationStore().events().stream().filter(event -> event.type() == type).count();
    }

    // endregion
}
