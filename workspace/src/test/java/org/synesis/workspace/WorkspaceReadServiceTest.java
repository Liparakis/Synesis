package org.synesis.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.synesis.workspace.agent.AgentResponse;
import org.synesis.workspace.agent.AgentStatus;
import org.synesis.workspace.application.agent.session.AgentSessionService;
import org.synesis.workspace.application.agent.session.SessionResolutionRequest;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.workspace.read.ReadRequest;
import org.synesis.workspace.application.workspace.read.WorkspaceReadService;
import org.synesis.workspace.test.ProviderTestSupport;

/**
 * Exercises read-only workspace inspection and path-boundary behavior.
 */
class WorkspaceReadServiceTest {

    // region Fields

    /**
     * The control checkout of the project under test.
     */
    private Path controlRoot;

    // endregion

    // region Setup

    /**
     * Creates a Git project with a text file and a binary file, initialises Synesis in it and installs the Codex
     * provider.
     */
    @BeforeEach
    void setUp() throws Exception {
        controlRoot = Files.createTempDirectory("synesis-read-test-");
        git(controlRoot, "init");
        git(controlRoot, "config", "user.name", "Test User");
        git(controlRoot, "config", "user.email", "test@example.com");

        Files.createDirectories(controlRoot.resolve("src"));
        Files.writeString(controlRoot.resolve("src/Product.java"), "line1\nline2\nline3\nline4\nline5\n");
        var binaryBytes = new byte[]{0x48, 0x65, 0x6C, 0x6C, 0x6F, 0x00, 0x57, 0x6F, 0x72, 0x6C, 0x64};
        Files.write(controlRoot.resolve("src/image.bin"), binaryBytes);

        git(controlRoot, "add", ".");
        git(controlRoot, "commit", "-m", "Initial commit");

        ProjectLocation location = new ProjectApplicationService().init(controlRoot).location();
        ProviderTestSupport.install(location, "codex");
    }

    // endregion

    // region Tests

    /**
     * Proves that a read returns the content of the lane worktree and never the control checkout, which stays
     * unchanged.
     */
    @Test
    void testReadsAssignedWorktreeOnlyAndNeverReadsControlCheckout() throws Exception {
        var sessionService = new AgentSessionService();
        var req = new SessionResolutionRequest(controlRoot, "codex", "conn-read-1", null, false);
        sessionService.ensureSession(req);

        var ctx = sessionService.resolveSessionContext(req);
        Path worktreePath = ctx.worktreePath();
        assertNotNull(worktreePath);

        // Modify file in worktree
        Files.writeString(worktreePath.resolve("src/Product.java"), "worktree_line1\nworktree_line2\n");

        var readService = new WorkspaceReadService();
        var readReq = new ReadRequest(controlRoot, "codex", "conn-read-1", "src/Product.java", 1, 10, 65536);

        AgentResponse response = readService.readFile(readReq);
        assertEquals(AgentStatus.COMPLETED, response.status());

        String json = response.toJson();
        assertTrue(json.contains("worktree_line1"));
        assertTrue(json.contains("contentHash"));
        assertFalse(json.contains("line3")); // Original control content was not read

        // Verify control checkout is unchanged
        String controlContent = Files.readString(controlRoot.resolve("src/Product.java"));
        assertTrue(controlContent.contains("line1\nline2\nline3"));
    }

    /**
     * Proves that a valid path that does not exist yet is reported as absent and creatable, with an empty content
     * hash.
     */
    @Test
    void reportsValidMissingClaimedFileAsCreateable() {
        var sessionService = new AgentSessionService();
        var req = new SessionResolutionRequest(controlRoot, "codex", "conn-read-missing", null, false);
        sessionService.ensureSession(req);

        AgentResponse response = new WorkspaceReadService().readFile(new ReadRequest(controlRoot, "codex", "conn-read-missing", "src/NewTracker.py", 1, 10, 65536));

        assertEquals(AgentStatus.COMPLETED, response.status());
        assertTrue(response.toJson().contains("\"exists\":false"));
        assertTrue(response.toJson().contains("\"createAllowed\":true"));
        assertTrue(response.toJson().contains("\"contentHash\":\"\""));
    }

    /**
     * Proves that an absolute path and a path with {@code ..} are both blocked as invalid.
     */
    @Test
    void testRejectsAbsolutePathsAndPathTraversal() {
        var sessionService = new AgentSessionService();
        var req = new SessionResolutionRequest(controlRoot, "codex", "conn-read-2", null, false);
        sessionService.ensureSession(req);

        var readService = new WorkspaceReadService();

        // Absolute path
        String absPath = controlRoot.resolve("src/Product.java").toAbsolutePath().toString();
        AgentResponse absResp = readService.readFile(new ReadRequest(controlRoot, "codex", "conn-read-2", absPath, 1, 10, 65536));
        assertEquals(AgentStatus.BLOCKED, absResp.status());
        assertTrue(absResp.toJson().contains("invalid_path"));

        // Traversal
        AgentResponse travResp = readService.readFile(new ReadRequest(controlRoot, "codex", "conn-read-2", "../src/Product.java", 1, 10, 65536));
        assertEquals(AgentStatus.BLOCKED, travResp.status());
        assertTrue(travResp.toJson().contains("invalid_path"));
    }

    /**
     * Proves that the project's private state, the Git directory and the provider configuration are blocked as
     * invalid paths.
     */
    @Test
    void testRejectsProtectedInternalState() {
        var sessionService = new AgentSessionService();
        var req = new SessionResolutionRequest(controlRoot, "codex", "conn-read-3", null, false);
        sessionService.ensureSession(req);

        var readService = new WorkspaceReadService();

        String[] protectedPaths = {".synesis/project.json", ".synesis/local/profile", ".git/HEAD", ".codex/mcp.json"};

        for (String p : protectedPaths) {
            AgentResponse resp = readService.readFile(new ReadRequest(controlRoot, "codex", "conn-read-3", p, 1, 10, 65536));
            assertEquals(AgentStatus.BLOCKED, resp.status(), "Path should be blocked: " + p);
            assertTrue(resp.toJson().contains("invalid_path"));
        }
    }

    /**
     * Proves that a file containing a NUL byte is refused as an invalid path.
     */
    @Test
    void testRejectsBinaryFiles() {
        var sessionService = new AgentSessionService();
        var req = new SessionResolutionRequest(controlRoot, "codex", "conn-read-4", null, false);
        sessionService.ensureSession(req);

        var readService = new WorkspaceReadService();
        AgentResponse resp = readService.readFile(new ReadRequest(controlRoot, "codex", "conn-read-4", "src/image.bin", 1, 10, 65536));

        assertEquals(AgentStatus.BLOCKED, resp.status());
        assertTrue(resp.toJson().contains("invalid_path"));
    }

    /**
     * Proves that a line range is honoured, that a byte limit truncates, and that a read that fits is not marked
     * truncated.
     */
    @Test
    void testSupportsLineRangesAndEnforcesMaxBytesAndTruncation() {
        var sessionService = new AgentSessionService();
        var req = new SessionResolutionRequest(controlRoot, "codex", "conn-read-5", null, false);
        sessionService.ensureSession(req);

        var readService = new WorkspaceReadService();

        // Line range 2..3
        AgentResponse rangeResp = readService.readFile(new ReadRequest(controlRoot, "codex", "conn-read-5", "src/Product.java", 2, 3, 65536));
        assertEquals(AgentStatus.COMPLETED, rangeResp.status());
        String rangeJson = rangeResp.toJson();
        assertTrue(rangeJson.contains("line2\\nline3"));
        assertTrue(rangeJson.contains("\"truncated\":true"));

        // MaxBytes bounding
        AgentResponse byteResp = readService.readFile(new ReadRequest(controlRoot, "codex", "conn-read-5", "src/Product.java", 1, 10, 8));
        assertEquals(AgentStatus.COMPLETED, byteResp.status());
        String byteJson = byteResp.toJson();
        assertTrue(byteJson.contains("\"truncated\":true"));

        // Full read (not truncated)
        AgentResponse fullResp = readService.readFile(new ReadRequest(controlRoot, "codex", "conn-read-5", "src/Product.java", 1, 100, 65536));
        assertEquals(AgentStatus.COMPLETED, fullResp.status());
        assertFalse(fullResp.toJson().contains("\"truncated\":true"));
    }

    /**
     * Proves that a read response contains no session id, worktree path or control root path.
     */
    @Test
    void testLeaksNoInternalIdsOrAbsolutePaths() {
        var sessionService = new AgentSessionService();
        var req = new SessionResolutionRequest(controlRoot, "codex", "conn-read-6", null, false);
        sessionService.ensureSession(req);

        var readService = new WorkspaceReadService();
        AgentResponse resp = readService.readFile(new ReadRequest(controlRoot, "codex", "conn-read-6", "src/Product.java", 1, 10, 65536));

        String json = resp.toJson();
        assertFalse(json.contains("sessionId"));
        assertFalse(json.contains("worktreePath"));
        assertFalse(json.contains(controlRoot.toString()));
    }

    // endregion

    // region Helpers

    /**
     * Runs a required Git command in {@code root}.
     */
    private static void git(Path root, String... arguments) throws Exception {
        org.synesis.workspace.test.TestGit.run(root, arguments);
    }

    // endregion
}
