package org.synesis.mcp.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;

import org.synesis.workspace.application.agent.session.AgentSessionService;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.infrastructure.json.ProviderJson;

/**
 * Verifies the authoritative ten-tool MCP catalog and its identities.
 */
class McpToolCatalogTest {

    // region Tests

    /**
     * Proves that tools/list advertises eleven tools including cancel_lane with an input schema, and that calling
     * cancel_lane on a started session reports the lane as cancelled or completed.
     */
    @Test
    @SuppressWarnings("unchecked")
    void verifiesTenMcpToolsRegisteredAndCancelLaneSchema(@TempDir Path tempDir) throws Exception {
        Path projectRoot = tempDir.resolve("mcp-project");
        Files.createDirectories(projectRoot);
        git(projectRoot, "init");
        git(projectRoot, "config", "user.name", "Test User");
        git(projectRoot, "config", "user.email", "test@example.com");
        Files.writeString(projectRoot.resolve("README.md"), "# Test Repo\n");
        git(projectRoot, "add", ".");
        git(projectRoot, "commit", "-m", "Initial commit");
        new ProjectApplicationService().init(projectRoot);
        new org.synesis.workspace.application.provider.ProviderManualService().install("codex");
        new org.synesis.workspace.application.provider.ProviderManualService().install("claude");
        new org.synesis.workspace.application.provider.ProviderManualService().install("claude");

        var projectService = new ProjectApplicationService();
        var bindingService = new ProviderSessionBindingService();
        var location = projectService.locate(projectRoot);
        bindingService.ensure(location, "codex", "conn-mcp-11");
        var bindings = bindingService.list(location, "codex");
        if (!bindings.isEmpty() && bindings.getLast()
                .worktreePath() != null) {
            bindingService.verifyWorkspaceTrust(location,
                    "codex",
                    bindings.getLast()
                            .sessionId(),
                    Path.of(bindings.getLast()
                            .worktreePath()));
        }

        var sessionService = new AgentSessionService();
        var handler = new McpProtocolHandler(sessionService, projectRoot, "codex",
                "conn-mcp-11");

        // 1. Initialize
        String initReq =
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"rootUri\":\""
                        + projectRoot.toUri() + "\"}}";
        String initResp = handler.handleMessage(initReq);
        assertNotNull(initResp);

        // 2. tools/list
        String listReq = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}";
        String listResp = handler.handleMessage(listReq);
        assertNotNull(listResp);

        var respMap = (Map<String, Object>) ProviderJson.parse(listResp);
        var result = (Map<String, Object>) respMap.get("result");
        var tools = (List<Map<String, Object>>) result.get("tools");

        // Must equal exactly 11 tools
        assertEquals(11, tools.size());

        Map<String, Object> cancelTool = tools.stream()
                .filter(t -> "cancel_lane".equals(t.get("name")))
                .findFirst()
                .orElseThrow();
        assertEquals("cancel_lane", cancelTool.get("name"));
        assertNotNull(cancelTool.get("inputSchema"));

        // 3. Ensure session first
        String ensureReq = "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"ensure_session\",\"arguments\":{}}}";
        handler.handleMessage(ensureReq);

        // 4. Call cancel_lane
        String cancelCallReq = "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"cancel_lane\",\"arguments\":{\"reason\":\"Task no longer needed.\"}}}";
        String cancelCallResp = handler.handleMessage(cancelCallReq);
        assertNotNull(cancelCallResp);
        assertTrue(cancelCallResp.contains("cancelled") || cancelCallResp.contains("COMPLETED"));
    }

    // endregion

    // region Helpers

    /**
     * Runs a Git command in the given directory and fails when it exits non-zero.
     */
    private static void git(Path root, String... arguments) throws Exception {
        String[] command = new String[arguments.length + 3];
        command[0] = "git";
        command[1] = "-C";
        command[2] = root.toString();
        System.arraycopy(arguments, 0, command, 3, arguments.length);
        Process process = new ProcessBuilder(command).redirectErrorStream(true)
                .start();
        if (process.waitFor() != 0) {
            throw new IllegalStateException("git failed");
        }
    }

    // endregion
}
