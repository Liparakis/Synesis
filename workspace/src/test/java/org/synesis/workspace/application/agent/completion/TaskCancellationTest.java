package org.synesis.workspace.application.agent.completion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;

import org.synesis.coordination.domain.collaboration.ResourceSelector;

import org.synesis.workspace.agent.AgentResponse;
import org.synesis.workspace.agent.AgentStatus;
import org.synesis.workspace.application.agent.session.AgentSessionService;
import org.synesis.workspace.application.agent.session.SessionResolutionRequest;
import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.test.ProviderTestSupport;

/**
 * Exercises task cancellation authorization and durable outcome handling.
 */
class TaskCancellationTest {

    // region Tests

    /**
     * Cancelling a task completes it, releases the participant's lane, keeps the project directory, and a repeated
     * cancellation is idempotent.
     */
    @Test
    void cancelsTaskAndPreservesWorktree(@TempDir Path tempDir) throws Exception {
        Path projectRoot = tempDir.resolve("cancel-project");
        Files.createDirectories(projectRoot);
        git(projectRoot, "init");
        git(projectRoot, "config", "user.name", "Test User");
        git(projectRoot, "config", "user.email", "test@example.com");
        Files.writeString(projectRoot.resolve("README.md"), "# Test Repo\n");
        git(projectRoot, "add", ".");
        git(projectRoot, "commit", "-m", "Initial commit");
        var projectService = new ProjectApplicationService();
        ProjectLocation initialized = projectService.init(projectRoot).location();
        ProviderTestSupport.install(initialized, "codex");

        var bindingService = new ProviderSessionBindingService();
        var location = projectService.locate(projectRoot);
        bindingService.ensure(location, "codex", "conn-cancel");
        var bindings = bindingService.list(location, "codex");
        if (!bindings.isEmpty() && bindings.getLast().worktreePath() != null) {
            bindingService.verifyWorkspaceTrust(location, "codex", bindings.getLast().sessionId(), Path.of(bindings.getLast().worktreePath()));
        }

        var sessionService = new AgentSessionService();
        var resReq = new SessionResolutionRequest(projectRoot, "codex", "conn-cancel", null, false);
        AgentResponse sessionResp = sessionService.ensureSession(resReq);
        assertEquals(AgentStatus.READY, sessionResp.status());
        var collaboration = new WorkspaceCollaborationService();
        assertTrue(collaboration.announce(projectRoot, "codex", "conn-cancel", "cancel lane", "release", List.of(ResourceSelector.pathExact("src/cancelled.py"))).acquired());

        var cancelService = new AgentTaskCancellationService();
        var cancelReq = new AgentTaskCancellationService.CancelTaskRequest(projectRoot, "codex", "conn-cancel", "Task is no longer required.");

        AgentResponse cancelResp = cancelService.cancelTask(cancelReq);
        assertEquals(AgentStatus.COMPLETED, cancelResp.status());
        assertNotNull(cancelResp.result());
        assertTrue(collaboration.status(projectRoot).intents().stream().noneMatch(intent -> intent.participant().equals(WorkspaceCollaborationService.participantHandle("conn-cancel"))));

        // Repeated cancellation must be idempotent
        AgentResponse repeatResp = cancelService.cancelTask(cancelReq);
        assertEquals(AgentStatus.COMPLETED, repeatResp.status());

        // Verify project root directory exists and remains intact
        assertTrue(Files.exists(projectRoot));
    }

    // endregion

    // region Helpers

    /**
     * Runs a Git command in the given repository through the shared test helper.
     */
    private static void git(Path root, String... arguments) throws Exception {
        org.synesis.workspace.test.TestGit.run(root, arguments);
    }

    // endregion
}
