package org.synesis.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.provider.ProviderApplicationService;
import org.synesis.workspace.lifecycle.RepositoryPrivateStateService;

/**
 * Verifies Codex hook ownership classification and fail-closed materialization.
 */
class CodexHookOwnershipTest {

    // region Fields

    /**
     * The {@code user.home} of the JVM before the test, restored afterwards.
     */
    private String previousHome;

    /**
     * The {@code synesis.launcher} property before the test, restored afterwards.
     */
    private String previousLauncher;

    /**
     * The {@code synesis.mcp.launcher} property before the test, restored afterwards.
     */
    private String previousMcpLauncher;

    // endregion

    // region Setup

    /**
     * Points {@code user.home} at a fresh directory and the MCP launcher at a file that cannot start, so installs
     * never touch the machine's real files.
     */
    @BeforeEach
    void isolateHome() throws Exception {
        previousHome = System.getProperty("user.home");
        previousLauncher = System.getProperty("synesis.launcher");
        previousMcpLauncher = System.getProperty("synesis.mcp.launcher");
        // An MCP launcher that cannot start keeps the install result independent of a synesis-mcp installed on the machine.
        System.setProperty("synesis.mcp.launcher",
                Files.createTempFile("synesis-mcp-", ".exe")
                        .toString());
        System.setProperty("user.home",
                Files.createTempDirectory("synesis-hook-home-")
                        .toString());
    }

    /**
     * Puts back the original home and launcher properties, clearing those that were unset.
     */
    @AfterEach
    void restoreHome() {
        if (previousHome == null) {
            System.clearProperty("user.home");
        } else {
            System.setProperty("user.home", previousHome);
        }
        if (previousLauncher == null) {
            System.clearProperty("synesis.launcher");
        } else {
            System.setProperty("synesis.launcher", previousLauncher);
        }
        if (previousMcpLauncher == null) {
            System.clearProperty("synesis.mcp.launcher");
        } else {
            System.setProperty("synesis.mcp.launcher", previousMcpLauncher);
        }
    }

    // endregion

    // region Tests

    /**
     * Proves that a missing hook file is created with the Synesis hook and that installing again leaves the file
     * unchanged.
     */
    @Test
    void absentHookIsCreatedAndRepeatedMaterializationIsIdempotent() throws Exception {
        Path root = project();
        Path config = root.resolve(".codex/hooks.json");
        assertTrue(Files.notExists(config));
        var first = install(root);
        assertEquals("DEGRADED",
                first.values()
                        .get("PROVIDER_INSTALL_RESULT"));
        String content = Files.readString(config);
        assertTrue(content.contains("synesis-codex-session"));
        assertTrue(content.contains("hook codex"));
        install(root);
        assertEquals(content, Files.readString(config));
    }

    /**
     * Proves that unrelated user content and a non-overlapping matcher are kept when the Synesis hook is added.
     */
    @Test
    void userAndMixedContentIsPreservedWhenMatchersDoNotOverlap() throws Exception {
        Path root = project();
        Path config = root.resolve(".codex/hooks.json");
        Files.createDirectories(config.getParent());
        Files.writeString(config,
                "{\"custom\":true,\"hooks\":{\"PreToolUse\":[{\"matcher\":\"*\",\"hooks\":[]}],\"Stop\":[]}}\n");
        var result = install(root);
        assertEquals("DEGRADED",
                result.values()
                        .get("PROVIDER_INSTALL_RESULT"));
        String content = Files.readString(config);
        assertTrue(content.contains("\"custom\":true"));
        assertTrue(content.contains("\"matcher\":\"*\""));
        assertTrue(content.contains("synesis-codex-session"));
    }

    /**
     * Proves that a user matcher that overlaps the Synesis one is refused with the configuration-conflict result and
     * the file is left unchanged.
     */
    @Test
    void overlappingUserMatcherFailsWithStableConflict() throws Exception {
        Path root = project();
        Path config = root.resolve(".codex/hooks.json");
        Files.createDirectories(config.getParent());
        var original = "{\"hooks\":{\"PreToolUse\":[{\"matcher\":\"^apply_patch$\",\"hooks\":[]}]}}\n";
        Files.writeString(config, original);
        var result = install(root);
        assertEquals("PROVIDER_CONFIGURATION_CONFLICT",
                result.values()
                        .get("PROVIDER_INSTALL_RESULT"));
        assertEquals(original, Files.readString(config));
    }

    /**
     * Proves that a file only excluded from Git is not treated as owned by Synesis, so an overlapping matcher still
     * conflicts.
     */
    @Test
    void privateExclusionDoesNotProveHookOwnership() throws Exception {
        Path root = project();
        RepositoryPrivateStateService.ensure(root);
        Path config = root.resolve(".codex/hooks.json");
        Files.createDirectories(config.getParent());
        var original = "{\"providerOwned\":true,\"hooks\":{\"PreToolUse\":[{\"matcher\":\"^apply_patch$\",\"hooks\":[]}]}}\n";
        Files.writeString(config, original);
        var result = install(root);
        assertEquals("PROVIDER_CONFIGURATION_CONFLICT",
                result.values()
                        .get("PROVIDER_INSTALL_RESULT"));
        assertEquals(original, Files.readString(config));
    }

    /**
     * Proves that a malformed hook file and a Git-tracked hook file are both refused as a conflict and left
     * unchanged.
     */
    @Test
    void malformedAndTrackedFilesFailClosed() throws Exception {
        Path malformed = project();
        Path malformedConfig = malformed.resolve(".codex/hooks.json");
        Files.createDirectories(malformedConfig.getParent());
        Files.writeString(malformedConfig, "{broken");
        assertEquals("PROVIDER_CONFIGURATION_CONFLICT",
                install(malformed).values()
                        .get("PROVIDER_INSTALL_RESULT"));
        assertEquals("{broken", Files.readString(malformedConfig));

        Path tracked = project();
        Path trackedConfig = tracked.resolve(".codex/hooks.json");
        Files.createDirectories(trackedConfig.getParent());
        Files.writeString(trackedConfig, "{\"user\":true}\n");
        git(tracked, "add", "-f", ".codex/hooks.json");
        git(tracked, "commit", "-m", "track provider hook");
        assertEquals("PROVIDER_CONFIGURATION_CONFLICT",
                install(tracked).values()
                        .get("PROVIDER_INSTALL_RESULT"));
        assertTrue(Files.readString(trackedConfig)
                .contains("\"user\":true"));
    }

    /**
     * Proves that a hook file that is a symbolic link, or sits in a symbolic-link directory, is refused as a
     * conflict.
     */
    @Test
    void symlinkFailsClosedWhenSupported() throws Exception {
        Path root = project();
        Path config = root.resolve(".codex/hooks.json");
        Path target = Files.createTempFile("synesis-hook-target-", ".json");
        Files.createDirectories(config.getParent());
        try {
            Files.createSymbolicLink(config, target);
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException failure) {
            Assumptions.abort("symbolic links unavailable on this test host");
        }
        assertEquals("PROVIDER_CONFIGURATION_CONFLICT",
                install(root).values()
                        .get("PROVIDER_INSTALL_RESULT"));

        Path parentSymlinkRoot = project();
        Path parent = parentSymlinkRoot.resolve(".codex");
        Path parentTarget = Files.createTempDirectory("synesis-hook-parent-target-");
        Files.createDirectories(parent.getParent());
        try {
            Files.createSymbolicLink(parent, parentTarget);
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException failure) {
            Assumptions.abort("symbolic links unavailable on this test host");
        }
        assertEquals("PROVIDER_CONFIGURATION_CONFLICT",
                install(parentSymlinkRoot).values()
                        .get("PROVIDER_INSTALL_RESULT"));
    }

    // endregion

    // region Helpers

    /**
     * Runs a required Git command in {@code root}.
     */
    private static void git(Path root, String... args) throws Exception {
        org.synesis.workspace.test.TestGit.run(root, args);
    }

    /**
     * Creates a committed Git project, initialises Synesis in it and points the launcher at a throwaway file.
     */
    private static Path project() throws Exception {
        Path root = Files.createTempDirectory("synesis-hook-project-");
        git(root, "init");
        git(root, "config", "user.name", "Synesis Test");
        git(root, "config", "user.email", "synesis-test@example.invalid");
        Files.writeString(root.resolve("README.md"), "baseline\n");
        git(root, "add", ".");
        git(root, "commit", "-m", "baseline");
        new ProjectApplicationService().init(root, false);
        Path launcher = Files.createTempFile("synesis-launcher-", ".cmd");
        System.setProperty("synesis.launcher", launcher.toString());
        return root;
    }

    /**
     * Installs the Codex provider in {@code root}.
     */
    private static ProviderApplicationService.ProviderResult install(Path root) throws Exception {
        return new ProviderApplicationService().install(new ProjectApplicationService().locate(root),
                "codex");
    }

    // endregion
}
