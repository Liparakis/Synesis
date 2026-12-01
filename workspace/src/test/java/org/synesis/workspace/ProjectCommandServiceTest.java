package org.synesis.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.synesis.workspace.agent.AgentResponse;
import org.synesis.workspace.agent.AgentStatus;
import org.synesis.workspace.application.agent.session.AgentSessionService;
import org.synesis.workspace.application.agent.session.SessionResolutionRequest;
import org.synesis.workspace.application.project.ProjectCommandService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.test.PortableTestCommand;
import org.synesis.workspace.test.ProviderTestSupport;
import org.synesis.workspace.test.TestGit;

/**
 * Verifies direct argv execution remains lane-bound and provider-neutral.
 */
class ProjectCommandServiceTest {

    // region Fields

    /**
     * The control checkout of the project under test.
     */
    private Path controlRoot;

    // endregion

    // region Setup

    /**
     * Creates a Git project with one committed source file, initialises Synesis in it and installs the Codex
     * provider.
     */
    @BeforeEach
    void setUp() throws Exception {
        controlRoot = Files.createTempDirectory("synesis-cmd-test-");
        git(controlRoot, "init");
        git(controlRoot, "config", "user.name", "Test User");
        git(controlRoot, "config", "user.email", "test@example.com");
        Files.createDirectories(controlRoot.resolve("src"));
        Files.writeString(controlRoot.resolve("src/Product.java"), "public class Product {}\n");
        git(controlRoot, "add", ".");
        git(controlRoot, "commit", "-m", "Initial commit");
        ProjectLocation location = new ProjectApplicationService().init(controlRoot).location();
        ProviderTestSupport.install(location, "codex");
    }

    // endregion

    // region Tests

    /**
     * Proves that a direct Git command runs in the assigned worktree, reports bounded output counters and does not
     * leak the control root path.
     */
    @Test
    void executesDirectGitArgvInAssignedWorktree() {
        ensureSession("conn-cmd-1");
        AgentResponse response = new ProjectCommandService().runCommand(new ProjectCommandService.CommandRequest(controlRoot, "codex", "conn-cmd-1", List.of("git", "status", "--porcelain")));
        assertEquals(AgentStatus.COMPLETED, response.status(), response.toJson());
        String json = response.toJson();
        assertTrue(json.contains("\"outcome\":\"completed\""));
        assertTrue(json.contains("stdoutBytesRead"));
        assertTrue(json.contains("stdoutBytesRetained"));
        assertTrue(json.contains("stdoutTruncated"));
        assertFalse(json.contains(controlRoot.toString()));
    }

    /**
     * Proves that an executable that does not exist blocks the request with the not-found diagnostic.
     */
    @Test
    void missingExecutableReturnsConcreteDiagnostic() {
        ensureSession("conn-cmd-2");
        AgentResponse response = new ProjectCommandService().runCommand(new ProjectCommandService.CommandRequest(controlRoot, "codex", "conn-cmd-2", List.of("synesis-command-that-does-not-exist")));
        assertEquals(AgentStatus.BLOCKED, response.status(), response.toJson());
        assertTrue(response.toJson().contains("command_executable_not_found"), response.toJson());
    }

    /**
     * Proves that an argument containing a space reaches the process as one argument, with no shell involved.
     */
    @Test
    void preservesArgumentBoundariesWithoutImplicitShell() {
        ensureSession("conn-cmd-3");
        AgentResponse response = new ProjectCommandService().runCommand(new ProjectCommandService.CommandRequest(controlRoot, "codex", "conn-cmd-3", PortableTestCommand.stdout("hello world")));
        assertEquals(AgentStatus.COMPLETED, response.status(), response.toJson());
        assertTrue(response.toJson().contains("hello world"), response.toJson());
    }

    /**
     * Proves that a change made in the lane worktree does not appear in the control checkout.
     */
    @Test
    void commandCannotMutateControlCheckout() throws Exception {
        ensureSession("conn-cmd-4");
        var location = new ProjectApplicationService().locate(controlRoot);
        var binding = new ProviderSessionBindingService().list(location, "codex").getLast();
        var lane = Path.of(binding.worktreePath());
        Files.writeString(lane.resolve("src/Product.java"), "public class Product { int v = 2; }\n");

        AgentResponse response = new ProjectCommandService().runCommand(new ProjectCommandService.CommandRequest(controlRoot, "codex", "conn-cmd-4", List.of("git", "status", "--porcelain")));
        assertEquals(AgentStatus.COMPLETED, response.status(), response.toJson());
        assertEquals("public class Product {}\n", Files.readString(controlRoot.resolve("src/Product.java")));
    }

    // endregion

    // region Helpers

    /**
     * Runs a required Git command in {@code root}.
     */
    private static void git(Path root, String... arguments) throws Exception {
        TestGit.run(root, arguments);
    }

    /**
     * Opens the Codex agent session for {@code connection} and asserts it is ready.
     */
    private void ensureSession(String connection) {
        AgentResponse response = new AgentSessionService().ensureSession(new SessionResolutionRequest(controlRoot, "codex", connection, null, false));
        assertEquals(AgentStatus.READY, response.status(), response.toJson());
    }

    // endregion
}
