package org.synesis.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.synesis.workspace.agent.AgentReason;
import org.synesis.workspace.agent.AgentStatus;
import org.synesis.workspace.application.agent.session.AgentSessionService;
import org.synesis.workspace.application.agent.session.SessionResolutionRequest;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.provider.ProviderApplicationService;
import org.synesis.workspace.application.workspace.WorkspaceReadinessService;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.provider.ProviderIntegration;
import org.synesis.workspace.application.provider.ProviderRegistry;
import org.synesis.workspace.provider.codex.CodexTomlConfiguration;

/**
 * Verifies provider registry and isolated lifecycle behavior.
 */
final class ProviderApplicationServiceTest {

    // region Fields

    /**
     * The {@code user.home} of the JVM before the test, restored afterwards.
     */
    private String previousUserHome;

    // endregion

    // region Setup

    /**
     * Points {@code user.home} at a fresh directory so that installs never touch the developer's real provider files.
     */
    @BeforeEach
    void isolateProviderHome() throws Exception {
        previousUserHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createTempDirectory("provider-test-home-").toString());
    }

    /**
     * Puts the original {@code user.home} back, or clears it if there was none.
     */
    @AfterEach
    void restoreProviderHome() {
        if (previousUserHome == null) {
            System.clearProperty("user.home");
        } else {
            System.setProperty("user.home", previousUserHome);
        }
    }

    // endregion

    // region Tests

    /**
     * Proves that the provider registry lists claude and codex in a fixed order, knows no {@code claude-code} alias,
     * and marks codex experimental.
     */
    @Test
    void registryIsDeterministicAndListsCodexAsExperimental() {
        assertEquals(java.util.List.of("claude", "codex"), ProviderRegistry.providers().stream().map(ProviderIntegration::id).toList());
        assertNull(ProviderRegistry.find("claude-code"));
        assertEquals(org.synesis.workspace.provider.ProviderSupportLevel.EXPERIMENTAL, ProviderRegistry.find("codex").supportLevel());
        assertEquals(org.synesis.workspace.provider.ProviderMcpEvidenceTier.MCP_CONFIRMED_WORKING, ProviderRegistry.find("codex").mcpEvidenceTier());
        assertEquals(org.synesis.workspace.provider.ProviderMcpEvidenceTier.MCP_CONFIRMED_WORKING, ProviderRegistry.find("claude").mcpEvidenceTier());
        assertEquals("REVIEW_REQUIRED", ProviderRegistry.find("codex").trustStatus());
        // Reviewing the project's hooks in Codex is the person's step, reported beside a healthy install (ADR-0099, 2026-10-18).
        assertFalse(ProviderRegistry.find("codex").requiresRealValidation());
        assertTrue(ProviderRegistry.find("codex").trustNote().contains("/hooks"));
    }

    /**
     * Proves that a provider configuration that cannot be parsed is not overwritten by an install.
     */
    @Test
    void malformedConfigurationIsNotOverwritten() throws Exception {
        Path root = Files.createTempDirectory("provider-malformed-");
        Path launcher = Files.createTempFile("synesis-launcher-", ".bat");
        String previous = System.getProperty("synesis.launcher");
        System.setProperty("synesis.launcher", launcher.toString());
        try {
            var location = new ProjectApplicationService().init(root).location();
            Path config = root.resolve(".claude/settings.json");
            Files.createDirectories(config.getParent());
            Files.writeString(config, "{broken");
            var result = new ProviderApplicationService().install(location, "claude");
            assertEquals("INVALID_CONFIG", result.values().get("PROVIDER_INSTALL_RESULT"));
            assertEquals("{broken", Files.readString(config));
        } finally {
            if (previous == null) {
                System.clearProperty("synesis.launcher");
            } else {
                System.setProperty("synesis.launcher", previous);
            }
        }
    }

    /**
     * Proves that the Codex lifecycle writes the project hook in the expected shape and preserves unrelated
     * configuration.
     */
    @Test
    void codexLifecycleUsesProjectHookShapeAndPreservesUnrelatedConfiguration() throws Exception {
        Path root = Files.createTempDirectory("codex-provider-lifecycle-");
        Path launcher = Files.createTempFile("synesis-launcher-", ".bat");
        // An MCP launcher that cannot start keeps the result independent of a synesis-mcp installed on the machine.
        Path mcpLauncher = Files.createTempFile("synesis-mcp-", ".exe");
        String previousMcp = System.getProperty("synesis.mcp.launcher");
        System.setProperty("synesis.mcp.launcher", mcpLauncher.toString());
        String previous = System.getProperty("synesis.launcher");
        System.setProperty("synesis.launcher", launcher.toString());
        try {
            var location = new ProjectApplicationService().init(root).location();
            Path config = root.resolve(".codex/hooks.json");
            Files.createDirectories(config.getParent());
            Files.writeString(config, "{\"unrelated\":{\"value\":true},\"hooks\":{\"Stop\":[]}}\n");
            var service = new ProviderApplicationService();

            var installed = service.install(location, "codex");
            // This test's launcher starts no MCP server; the review Codex asks for no longer degrades the install.
            assertEquals("DEGRADED", installed.values().get("PROVIDER_INSTALL_RESULT"));
            assertTrue(installed.values().get("MCP_HEALTH").startsWith("FAILED"), installed.values().toString());
            assertEquals("REVIEW_REQUIRED", installed.values().get("TRUST_STATUS"));
            assertTrue(installed.values().get("TRUST_NOTE").contains("/hooks in Codex"));
            Map<?, ?> merged = (Map<?, ?>) ProviderJson.parse(Files.readString(config));
            assertEquals(Boolean.TRUE, ((Map<?, ?>) merged.get("unrelated")).get("value"));
            assertFalse(Files.readString(config).contains("versions"));
            Map<?, ?> hooks = (Map<?, ?>) merged.get("hooks");
            assertTrue(hooks.containsKey("Stop"));
            Map<?, ?> preToolUse = (Map<?, ?>) ((java.util.List<?>) hooks.get("PreToolUse")).getFirst();
            Map<?, ?> handler = (Map<?, ?>) ((java.util.List<?>) preToolUse.get("hooks")).getFirst();
            assertTrue(String.valueOf(handler.get("commandWindows")).startsWith("cmd.exe /d /s /c"));
            assertEquals("HEALTHY", service.status(location, "codex").values().get("PROVIDER_STATUS"));
            assertTrue(service.status(location, "codex").values().containsKey("TRUST_NOTE"));
            assertEquals("REVIEW_REQUIRED", service.status(location, "codex").values().get("TRUST_STATUS"));
            assertEquals("UP_TO_DATE", service.status(location, "codex").values().get("MCP_CONFIG_STATUS"));
            assertEquals("SUCCESS", service.uninstall(location, "codex").values().get("PROVIDER_UNINSTALL_RESULT"));
            Map<?, ?> after = (Map<?, ?>) ProviderJson.parse(Files.readString(config));
            assertEquals(Boolean.TRUE, ((Map<?, ?>) after.get("unrelated")).get("value"));
            assertTrue(((Map<?, ?>) after.get("hooks")).containsKey("Stop"));
        } finally {
            restoreProperty("synesis.mcp.launcher", previousMcp);
            if (previous == null) {
                System.clearProperty("synesis.launcher");
            } else {
                System.setProperty("synesis.launcher", previous);
            }
        }
    }

    /**
     * Proves that initialisation writes Codex's global entry only once Codex is connected, and then keeps it on the
     * server launcher.
     */
    @Test
    void initializationWritesCodexsGlobalEntryOnlyOnceCodexIsConnectedAndThenKeepsItOnTheServerLauncher() throws Exception {
        Path root = Files.createTempDirectory("init-mcp-launcher-test-");
        Path mcpLauncher = Files.createTempFile("synesis-mcp-", ".exe");
        Path launcher = Files.createTempFile("synesis-launcher-", ".bat");
        String previousMcp = System.getProperty("synesis.mcp.launcher");
        String previousLauncher = System.getProperty("synesis.launcher");
        System.setProperty("synesis.mcp.launcher", mcpLauncher.toString());
        System.setProperty("synesis.launcher", launcher.toString());
        try {
            var location = new ProjectApplicationService().init(root).location();
            Path userMcp = ProviderRegistry.find("codex").mcpConfigurationPath(root);
            var expected = "command = '" + mcpLauncher.toAbsolutePath().normalize() + "'";

            // ADR-0103 decision 2: initialization changes Codex's configuration only for a project in which Codex is connected.
            assertFalse(Files.exists(userMcp), "no Codex configuration is written before Codex is connected");
            new ProjectApplicationService().init(root);
            assertFalse(Files.exists(userMcp));

            new ProviderApplicationService().install(location, "codex");
            String afterInit = Files.readString(userMcp);
            assertTrue(afterInit.contains(expected), afterInit);

            // Initializing again must leave the same entry in place: whichever of init and
            // provider install ran last used to decide how every Codex session started its server.
            new ProjectApplicationService().init(root);
            assertEquals(afterInit, Files.readString(userMcp));
        } finally {
            restoreProperty("synesis.mcp.launcher", previousMcp);
            restoreProperty("synesis.launcher", previousLauncher);
        }
    }

    /**
     * Proves that an existing Codex entry is left alone by initialisation when Codex is not connected.
     */
    @Test
    void anExistingCodexEntryIsLeftAloneByInitializationWhenCodexIsNotConnected() throws Exception {
        Path root = Files.createTempDirectory("init-existing-codex-entry-");
        Path userMcp = ProviderRegistry.find("codex").mcpConfigurationPath(root);
        Files.createDirectories(userMcp.getParent());
        var mine = "model = \"mine\"\n\n[mcp_servers.synesis]\ncommand = \"/somewhere/else\"\n";
        Files.writeString(userMcp, mine);

        new ProjectApplicationService().init(root);
        new ProjectApplicationService().init(root);

        assertEquals(mine, Files.readString(userMcp));
    }

    /**
     * Proves that the MCP configuration is installed and that unrelated entries are preserved.
     */
    @Test
    void mcpConfigurationInstalledAndPreservesUnrelatedEntries() throws Exception {
        Path root = Files.createTempDirectory("mcp-config-test-");
        Path launcher = Files.createTempFile("synesis-launcher-", ".bat");
        Path mcpLauncher = Files.createTempFile("synesis-mcp-", ".exe");
        String previous = System.getProperty("synesis.launcher");
        String previousMcp = System.getProperty("synesis.mcp.launcher");
        System.setProperty("synesis.launcher", launcher.toString());
        System.setProperty("synesis.mcp.launcher", mcpLauncher.toString());
        try {
            var location = new ProjectApplicationService().init(root).location();
            var provider = org.synesis.workspace.application.provider.ProviderRegistry.find("codex");
            Path userMcp = provider.mcpConfigurationPath(root);
            if (userMcp != null) {
                Files.createDirectories(userMcp.getParent());
                Files.writeString(userMcp, "notify = [\"keep\"]\n\n[[plugin_registry]]\nname = \"keep\"\n\n[mcp_servers.other-server]\ncommand = \"other.cmd\"\n");
            }
            Path legacyProjectMcp = root.resolve(".codex/mcp.json");
            Files.createDirectories(legacyProjectMcp.getParent());
            Files.writeString(legacyProjectMcp, "{\"mcpServers\":{\"synesis\":{\"command\":\"old.cmd\"},\"other\":{\"command\":\"other.cmd\"}}}\n");

            var service = new ProviderApplicationService();
            service.install(location, "codex");

            Assertions.assertNotNull(userMcp);
            assertTrue(Files.exists(userMcp));
            String parsed = Files.readString(userMcp);
            assertTrue(parsed.contains("notify = [\"keep\"]"));
            assertTrue(parsed.contains("[[plugin_registry]]"));
            assertTrue(parsed.contains("name = \"keep\""));
            assertTrue(parsed.contains("[mcp_servers.other-server]"));
            assertTrue(parsed.contains("[mcp_servers.synesis]"));
            assertTrue(parsed.contains("command = '" + mcpLauncher.toAbsolutePath().normalize() + "'"));
            assertTrue(parsed.contains("args = [\"mcp\", \"--provider\", \"codex\"]"));
            assertFalse(parsed.contains("--project"));
            Map<?, ?> legacy = (Map<?, ?>) ProviderJson.parse(Files.readString(legacyProjectMcp));
            assertTrue(((Map<?, ?>) legacy.get("mcpServers")).containsKey("other"));
            assertFalse(((Map<?, ?>) legacy.get("mcpServers")).containsKey("synesis"));
        } finally {
            if (previous == null) {
                System.clearProperty("synesis.launcher");
            } else {
                System.setProperty("synesis.launcher", previous);
            }
            if (previousMcp == null) {
                System.clearProperty("synesis.mcp.launcher");
            } else {
                System.setProperty("synesis.mcp.launcher", previousMcp);
            }
        }
    }

    /**
     * Proves that an array of tables for the managed Synesis MCP entry is refused rather than rewritten.
     */
    @Test
    void refusesArrayOfTablesForTheManagedSynesisMcpEntry() throws Exception {
        Path config = Files.createTempFile("codex-mcp-array-entry-", ".toml");
        Files.writeString(config, "[[mcp_servers.synesis]]\ncommand = \"legacy.cmd\"\n");

        CodexTomlConfiguration.Inspection inspection = CodexTomlConfiguration.inspect(config, null);

        assertEquals(CodexTomlConfiguration.Outcome.UNSUPPORTED_SCHEMA, inspection.outcome());
        assertEquals("[[mcp_servers.synesis]]\ncommand = \"legacy.cmd\"\n", Files.readString(config));
    }

    /**
     * Proves that a fresh Codex install uses one global MCP entry and gives each connection its own project session.
     */
    @Test
    void freshCodexInstallUsesOneGlobalMcpEntryAndIndependentProjectSessions() throws Exception {
        Path root = Files.createTempDirectory("provider-readiness-");
        git(root, "init");
        git(root, "config", "user.name", "Test User");
        git(root, "config", "user.email", "test@example.com");
        Files.writeString(root.resolve("README.md"), "# Readiness\n");
        git(root, "add", ".");
        git(root, "commit", "-m", "Initial commit");

        Path launcher = Files.createTempFile("synesis-launcher-", ".bat");
        Path mcpLauncher = Files.createTempFile("synesis-mcp-", ".exe");
        String previousLauncher = System.getProperty("synesis.launcher");
        String previousMcp = System.getProperty("synesis.mcp.launcher");
        System.setProperty("synesis.launcher", launcher.toString());
        System.setProperty("synesis.mcp.launcher", mcpLauncher.toString());
        try {
            ProjectLocation location = new ProjectApplicationService().init(root).location();
            var service = new ProviderApplicationService();
            service.install(location, "codex");

            Path config = ProviderRegistry.find("codex").mcpConfigurationPath(root);
            String configured = Files.readString(config);
            assertTrue(configured.contains("args = [\"mcp\", \"--provider\", \"codex\"]"));
            assertFalse(configured.contains("--project"));

            Path secondRoot = Files.createTempDirectory("provider-readiness-second-");
            git(secondRoot, "init");
            git(secondRoot, "config", "user.name", "Test User");
            git(secondRoot, "config", "user.email", "test@example.com");
            Files.writeString(secondRoot.resolve("README.md"), "# Second readiness repo\n");
            git(secondRoot, "add", ".");
            git(secondRoot, "commit", "-m", "Initial commit");
            ProjectLocation secondLocation = new ProjectApplicationService().init(secondRoot).location();
            service.install(secondLocation, "codex");
            String secondConfiguration = Files.readString(config);
            assertTrue(secondConfiguration.contains("args = [\"mcp\", \"--provider\", \"codex\"]"));
            assertFalse(secondConfiguration.contains("--project"));
            assertTrue(secondConfiguration.contains("command = '" + mcpLauncher.toAbsolutePath().normalize() + "'"));
            assertEquals("UP_TO_DATE", service.status(secondLocation, "codex").values().get("MCP_CONFIG_STATUS"));

            var sessions = new AgentSessionService();
            var first = new SessionResolutionRequest(root, "codex", "fresh-agent-a", null, false);
            var second = new SessionResolutionRequest(root, "codex", "fresh-agent-b", null, false);
            assertEquals(AgentStatus.READY, sessions.ensureSession(first).status());
            assertEquals(AgentStatus.READY, sessions.ensureSession(first).status());
            assertEquals(AgentStatus.READY, sessions.ensureSession(second).status());
            assertTrue(sessions.resolveSessionContext(first).isIsolatedWorkspace());
            assertTrue(sessions.resolveSessionContext(second).isIsolatedWorkspace());
            assertNotEquals(sessions.resolveSessionContext(first).sessionId(), sessions.resolveSessionContext(second).sessionId());

            var otherProject = new SessionResolutionRequest(secondRoot, "codex", "fresh-agent-c", null, false);
            assertEquals(AgentStatus.READY, sessions.ensureSession(otherProject).status());
            assertTrue(sessions.resolveSessionContext(otherProject).isIsolatedWorkspace());
        } finally {
            restoreProperty("synesis.launcher", previousLauncher);
            restoreProperty("synesis.mcp.launcher", previousMcp);
        }
    }

    /**
     * Proves that a project uninstall keeps the global MCP entry, and that a global uninstall keeps the project
     * hooks.
     */
    @Test
    void projectUninstallKeepsGlobalMcpAndGlobalUninstallPreservesProjectHooks() throws Exception {
        Path root = Files.createTempDirectory("provider-global-uninstall-");
        Path launcher = Files.createTempFile("synesis-launcher-", ".bat");
        Path mcpLauncher = Files.createTempFile("synesis-mcp-", ".exe");
        String previousLauncher = System.getProperty("synesis.launcher");
        String previousMcp = System.getProperty("synesis.mcp.launcher");
        System.setProperty("synesis.launcher", launcher.toString());
        System.setProperty("synesis.mcp.launcher", mcpLauncher.toString());
        try {
            ProjectLocation location = new ProjectApplicationService().init(root).location();
            var service = new ProviderApplicationService();
            Path config = ProviderRegistry.find("codex").mcpConfigurationPath(root);
            Files.createDirectories(config.getParent());
            Files.writeString(config, "notify = [\"keep\"]\n\n[mcp_servers.other-server]\ncommand = \"other.cmd\"\n");
            service.install(location, "codex");
            Path hook = ProviderRegistry.find("codex").configurationPath(root);

            assertEquals("SUCCESS", service.uninstall(location, "codex").values().get("PROVIDER_UNINSTALL_RESULT"));
            assertTrue(Files.readString(config).contains("[mcp_servers.synesis]"));
            assertFalse(Files.exists(hook));

            service.install(location, "codex");
            assertEquals("SUCCESS", service.uninstallGlobalMcpConfiguration("codex").values().get("PROVIDER_UNINSTALL_RESULT"));
            String remainingConfig = Files.readString(config);
            assertFalse(remainingConfig.contains("[mcp_servers.synesis]"));
            assertTrue(remainingConfig.contains("[mcp_servers.other-server]"));
            assertTrue(Files.exists(hook));
        } finally {
            restoreProperty("synesis.launcher", previousLauncher);
            restoreProperty("synesis.mcp.launcher", previousMcp);
        }
    }

    /**
     * Proves that work admission rejects a project whose only MCP configuration comes from initialisation.
     */
    @Test
    void workAdmissionRejectsInitializationOnlyMcpConfiguration() throws Exception {
        Path root = Files.createTempDirectory("provider-admission-");
        git(root, "init");
        git(root, "config", "user.name", "Test User");
        git(root, "config", "user.email", "test@example.com");
        Files.writeString(root.resolve("README.md"), "# Admission\n");
        git(root, "add", ".");
        git(root, "commit", "-m", "Initial commit");

        var projectService = new ProjectApplicationService();
        var location = projectService.init(root).location();
        var service = new ProviderApplicationService();

        var beforeInstall = service.assessWorkAdmission(location, "codex");
        assertFalse(beforeInstall.admitted());
        assertEquals("NOT_INSTALLED", beforeInstall.status());
        assertEquals(AgentStatus.BLOCKED, new AgentSessionService().ensureSession(new SessionResolutionRequest(root, "codex", "uninstalled", null, false)).status());

        Path launcher = Files.createTempFile("synesis-admission-launcher-", ".bat");
        String previous = System.getProperty("synesis.launcher");
        System.setProperty("synesis.launcher", launcher.toString());
        try {
            service.install(location, "codex");
            assertTrue(service.assessWorkAdmission(location, "codex").admitted());
            var installedReadiness = new WorkspaceReadinessService().assess(location, "codex", "missing-connection");
            assertEquals(AgentReason.SESSION_NOT_READY, installedReadiness.response().reason());
            service.uninstall(location, "codex");
            var removedReadiness = new WorkspaceReadinessService().assess(location, "codex", "missing-connection");
            assertEquals(AgentReason.PROVIDER_INTEGRATION_REQUIRED, removedReadiness.response().reason());
        } finally {
            if (previous == null) {
                System.clearProperty("synesis.launcher");
            } else {
                System.setProperty("synesis.launcher", previous);
            }
        }
    }

    /**
     * ADR-0103 decision 9: Synesis writes no rule file for Claude Code. An earlier version's file is
     * removed only when it carries Synesis's marker; a file the user wrote there is theirs.
     * (Behaviour change: the previous test required the install to write {@code .claude/rules/synesis.md}.)
     */
    @Test
    void claudeInstallWritesNoRuleFileAndRemovesOnlyAnEarlierVersionsOwnFile() throws Exception {
        Path root = Files.createTempDirectory("claude-instructions-test-");
        Path launcher = Files.createTempFile("synesis-launcher-", ".bat");
        String previous = System.getProperty("synesis.launcher");
        System.setProperty("synesis.launcher", launcher.toString());
        try {
            var location = new ProjectApplicationService().init(root).location();
            var service = new ProviderApplicationService();
            Path rule = root.resolve(".claude/rules/synesis.md");

            assertEquals("ABSENT", service.install(location, "claude").values().get("PROJECT_INSTRUCTIONS"));
            assertFalse(Files.exists(rule));

            Files.createDirectories(rule.getParent());
            Files.writeString(rule, ProviderIntegration.RETIRED_INSTRUCTIONS_MARKER + "\n# Synesis\n\n@../../AGENTS.md\n");
            assertEquals("REMOVED", service.install(location, "claude").values().get("PROJECT_INSTRUCTIONS"));
            assertFalse(Files.exists(rule));

            Files.writeString(rule, "# My own rules\n");
            assertEquals("CONFLICT", service.install(location, "claude").values().get("PROJECT_INSTRUCTIONS"));
            assertEquals("# My own rules\n", Files.readString(rule));
            assertEquals("SUCCESS", service.uninstall(location, "claude").values().get("PROVIDER_UNINSTALL_RESULT"));
            assertEquals("# My own rules\n", Files.readString(rule));
        } finally {
            restoreProperty("synesis.launcher", previous);
        }
    }

    /**
     * Proves that Codex has no retired instruction file.
     */
    @Test
    void codexHasNoRetiredInstructionFile() throws Exception {
        Path root = Files.createTempDirectory("codex-instructions-test-");
        Path launcher = Files.createTempFile("synesis-launcher-", ".bat");
        String previous = System.getProperty("synesis.launcher");
        System.setProperty("synesis.launcher", launcher.toString());
        try {
            var location = new ProjectApplicationService().init(root).location();
            assertEquals("NOT_APPLICABLE", new ProviderApplicationService().install(location, "codex").values().get("PROJECT_INSTRUCTIONS"));
            assertFalse(Files.exists(root.resolve(".claude")));
        } finally {
            restoreProperty("synesis.launcher", previous);
        }
    }

    /**
     * Proves that the Claude Code MCP install uses the project configuration, that the alias works, and that
     * unrelated entries are preserved.
     */
    @Test
    void claudeCodeMcpInstallUsesProjectConfigAndAliasPreservesUnrelatedEntries() throws Exception {
        Path root = Files.createTempDirectory("claude-mcp-config-test-");
        Path launcher = Files.createTempFile("synesis-launcher-", ".bat");
        String previous = System.getProperty("synesis.launcher");
        System.setProperty("synesis.launcher", launcher.toString());
        try {
            var location = new ProjectApplicationService().init(root).location();
            Path mcp = root.resolve(".mcp.json");
            Files.writeString(mcp, "{\"mcpServers\":{\"other\":{\"command\":\"other.cmd\"}},\"custom\":true}\n");
            var service = new ProviderApplicationService();

            var installed = service.install(location, "claude");
            assertEquals("INSTALLED", installed.values().get("MCP_CONFIG_STATUS"));
            Map<?, ?> parsed = (Map<?, ?>) ProviderJson.parse(Files.readString(mcp));
            assertEquals(Boolean.TRUE, parsed.get("custom"));
            Map<?, ?> servers = (Map<?, ?>) parsed.get("mcpServers");
            assertTrue(servers.containsKey("other"));
            Map<?, ?> synesis = (Map<?, ?>) servers.get("synesis");
            assertEquals(service.mcpLauncherPath().toAbsolutePath().normalize().toString(), synesis.get("command"));
            assertEquals(java.util.List.of("mcp", "--provider", "claude"), synesis.get("args"));
            assertEquals(Map.of("SYNESIS_MCP_PROJECT", root.toAbsolutePath().normalize().toString()), synesis.get("env"));

            var reinstalled = service.install(location, "claude-code");
            assertEquals("UNKNOWN_PROVIDER", reinstalled.values().get("PROVIDER_INSTALL_RESULT"));

            var uninstalled = service.uninstall(location, "claude");
            assertEquals("SUCCESS", uninstalled.values().get("PROVIDER_UNINSTALL_RESULT"));
            Map<?, ?> after = (Map<?, ?>) ProviderJson.parse(Files.readString(mcp));
            assertEquals(Boolean.TRUE, after.get("custom"));
            assertTrue(((Map<?, ?>) after.get("mcpServers")).containsKey("other"));
            assertFalse(((Map<?, ?>) after.get("mcpServers")).containsKey("synesis"));
        } finally {
            if (previous == null) {
                System.clearProperty("synesis.launcher");
            } else {
                System.setProperty("synesis.launcher", previous);
            }
        }
    }

    /**
     * Proves that the Claude Code hook uses the canonical command name.
     */
    @Test
    void claudeCodeHookUsesCanonicalCommandName() {
        var launcher = Path.of("C:/tools/synesis.cmd");
        var profile = Path.of("C:/project/.synesis/local/profile");

        String command = ProviderRegistry.find("claude").hookCommand(launcher, profile);

        assertTrue(command.contains(" hook claude --profile "));
        assertFalse(command.contains(" hook claude-code --profile "));
    }

    /**
     * Proves that installing Codex materialises the hook into the worktree assigned to a session.
     */
    @Test
    void codexInstallationMaterializesHookIntoAssignedWorktree() throws Exception {
        Path root = Files.createTempDirectory("codex-worktree-hook-");
        Files.writeString(root.resolve("README.md"), "baseline\n");
        git(root, "init");
        git(root, "config", "user.email", "synesis-test@example.invalid");
        git(root, "config", "user.name", "Synesis Test");
        git(root, "add", "README.md");
        git(root, "commit", "-m", "baseline");
        Path launcher = Files.createTempFile("synesis-launcher-", ".bat");
        String previous = System.getProperty("synesis.launcher");
        System.setProperty("synesis.launcher", launcher.toString());
        try {
            var location = new ProjectApplicationService().init(root).location();
            var result = new ProviderApplicationService().install(location, "codex");
            var worktree = Path.of(result.values().get("ASSIGNED_WORKTREE"));
            assertTrue(Files.isRegularFile(worktree.resolve(".codex/hooks.json")));
            assertTrue(Files.readString(worktree.resolve(".codex/hooks.json")).contains("hook codex"));
        } finally {
            if (previous == null) {
                System.clearProperty("synesis.launcher");
            } else {
                System.setProperty("synesis.launcher", previous);
            }
        }
    }

    // endregion

    // region Helpers

    /**
     * Runs a required Git command in {@code root}.
     */
    private static void git(Path root, String... arguments) throws Exception {
        org.synesis.workspace.test.TestGit.run(root, arguments);
    }

    /**
     * Sets the system property {@code key} to {@code value}, or clears it when {@code value} is null.
     */
    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    // endregion
}
