package org.synesis.workspace.application.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.project.ProjectLocation;

/**
 * Pins the exact bytes of every write path of a provider hook file: install into the control
 * project, the copy written into a lane worktree, and uninstall, each on a fresh file and on a file
 * that already holds user hooks.
 */
class ProviderHookConfigurationFormatTest {

    // region Constants

    /**
     * A user's own pre-tool hook entry, which installing and uninstalling must leave alone.
     */
    private static final String USER_PRE_TOOL =
            "{\"matcher\":\"Bash\",\"hooks\":[{\"type\":\"command\",\"command\":\"echo user\"}]}";

    /**
     * A user's own session-start hook entry, which installing and uninstalling must leave alone.
     */
    private static final String USER_SESSION =
            "{\"matcher\":\"startup\",\"hooks\":[{\"type\":\"command\",\"command\":\"echo session\"}]}";

    // endregion

    // region Fields

    /**
     * The temporary directory that holds the fake home and the project.
     */
    @TempDir Path temp;

    /**
     * The user home property before the test, restored afterwards.
     */
    private String previousHome;

    /**
     * The launcher property before the test, restored afterwards.
     */
    private String previousLauncher;

    /**
     * The MCP launcher property before the test, restored afterwards.
     */
    private String previousMcpLauncher;

    /**
     * The location of the project the providers are installed into.
     */
    private ProjectLocation location;

    /**
     * The project root.
     */
    private Path root;

    /**
     * The fake launcher the hook commands name.
     */
    private Path launcher;

    // endregion

    // region Setup

    /**
     * Points the user home and the launcher properties at temporary values and creates the project.
     */
    @BeforeEach
    void isolate() throws Exception {
        previousHome = System.getProperty("user.home");
        previousLauncher = System.getProperty("synesis.launcher");
        previousMcpLauncher = System.getProperty("synesis.mcp.launcher");
        System.setProperty("user.home", Files.createDirectories(temp.resolve("home")).toString());
        Path file = Files.createFile(temp.resolve("launcher.cmd"));
        System.setProperty("synesis.launcher", file.toString());
        System.setProperty("synesis.mcp.launcher", file.toString());
        root = Files.createDirectories(temp.resolve("project"));
        location = new ProjectApplicationService().init(root).location();
        launcher = new ProviderApplicationService().launcherPath();
    }

    /**
     * Restores the properties after the test.
     */
    @AfterEach
    void restore() {
        restore("user.home", previousHome);
        restore("synesis.launcher", previousLauncher);
        restore("synesis.mcp.launcher", previousMcpLauncher);
    }

    // endregion

    // region Tests

    /**
     * Installing Claude adds its hooks after the user's own and keeps every other setting.
     */
    @Test
    void claudeInstallOnUserHooks() throws IOException {
        Path settings = root.resolve(".claude/settings.json");
        write(
                settings,
                "{\"theme\":\"dark\",\"hooks\":{\"PreToolUse\":["
                        + USER_PRE_TOOL
                        + "],\"SessionStart\":["
                        + USER_SESSION
                        + "],\"PostToolUse\":[]}}");

        new ProviderApplicationService().install(location, "claude");

        assertEquals(
                "{\"theme\":\"dark\",\"hooks\":{\"PreToolUse\":["
                        + USER_PRE_TOOL
                        + ","
                        + claudeHook()
                        + "],\"SessionStart\":["
                        + USER_SESSION
                        + "],\"PostToolUse\":[],\"Stop\":["
                        + claudeStopHook()
                        + "]}}"
                        + System.lineSeparator(),
                read(settings));
    }

    /**
     * Installing Claude drops an empty session-start list.
     */
    @Test
    void claudeInstallDropsEmptySessionStart() throws IOException {
        Path settings = root.resolve(".claude/settings.json");
        write(settings, "{\"hooks\":{\"PreToolUse\":[" + USER_PRE_TOOL + "],\"SessionStart\":[]}}");

        new ProviderApplicationService().install(location, "claude");

        assertEquals(
                "{\"hooks\":{\"PreToolUse\":[" + USER_PRE_TOOL + "," + claudeHook() + "],\"Stop\":[" + claudeStopHook() + "]}}"
                        + System.lineSeparator(),
                read(settings));
    }

    /**
     * Copying Claude's hooks into a worktree without settings writes the documented file.
     */
    @Test
    void claudeWorktreeCopyOnFreshFile() throws IOException {
        Path worktree = Files.createDirectories(temp.resolve("lane-fresh"));

        ProviderHookConfiguration.materializeHook(
                worktree, ProviderRegistry.find("claude"), launcher, location.profile());

        assertEquals(
                "{\"hooks\":{\"PreToolUse\":[" + claudeHook() + "],\"SessionStart\":[],\"Stop\":[" + claudeStopHook() + "]}}"
                        + System.lineSeparator(),
                read(worktree.resolve(".claude/settings.json")));
    }

    /**
     * Copying Claude's hooks into a worktree keeps the user's hooks and settings.
     */
    @Test
    void claudeWorktreeCopyOnUserHooks() throws IOException {
        Path worktree = Files.createDirectories(temp.resolve("lane-user"));
        write(
                worktree.resolve(".claude/settings.json"),
                "{\"theme\":\"dark\",\"hooks\":{\"PreToolUse\":["
                        + USER_PRE_TOOL
                        + "],\"SessionStart\":["
                        + USER_SESSION
                        + "]}}");

        ProviderHookConfiguration.materializeHook(
                worktree, ProviderRegistry.find("claude"), launcher, location.profile());

        assertEquals(
                "{\"theme\":\"dark\",\"hooks\":{\"PreToolUse\":["
                        + USER_PRE_TOOL
                        + ","
                        + claudeHook()
                        + "],\"SessionStart\":["
                        + USER_SESSION
                        + "],\"Stop\":["
                        + claudeStopHook()
                        + "]}}"
                        + System.lineSeparator(),
                read(worktree.resolve(".claude/settings.json")));
    }

    /**
     * Copying Claude's hooks twice replaces its own entry instead of duplicating it.
     */
    @Test
    void claudeWorktreeCopyReplacesItsOwnEntryInPlaceOfDuplicating() throws IOException {
        Path worktree = Files.createDirectories(temp.resolve("lane-twice"));
        var claude = ProviderRegistry.find("claude");

        ProviderHookConfiguration.materializeHook(worktree, claude, launcher, location.profile());
        ProviderHookConfiguration.materializeHook(worktree, claude, launcher, location.profile());

        assertEquals(
                "{\"hooks\":{\"PreToolUse\":[" + claudeHook() + "],\"SessionStart\":[],\"Stop\":[" + claudeStopHook() + "]}}"
                        + System.lineSeparator(),
                read(worktree.resolve(".claude/settings.json")));
    }

    /**
     * Uninstalling Claude leaves the user's hooks exactly as they were.
     */
    @Test
    void claudeUninstallLeavesUserHooks() throws IOException {
        Path settings = root.resolve(".claude/settings.json");
        String user =
                "{\"theme\":\"dark\",\"hooks\":{\"PreToolUse\":["
                        + USER_PRE_TOOL
                        + "],\"SessionStart\":["
                        + USER_SESSION
                        + "]}}";
        write(settings, user);
        var service = new ProviderApplicationService();
        service.install(location, "claude");

        service.uninstall(location, "claude");

        assertEquals(user + System.lineSeparator(), read(settings));
    }

    /**
     * Uninstalling Claude drops the keys it emptied.
     */
    @Test
    void claudeUninstallDropsEmptiedKeys() throws IOException {
        Path settings = root.resolve(".claude/settings.json");
        write(settings, "{\"theme\":\"dark\",\"hooks\":{\"PreToolUse\":[" + USER_PRE_TOOL + "]}}");
        var service = new ProviderApplicationService();
        service.install(location, "claude");

        service.uninstall(location, "claude");

        assertEquals(
                "{\"theme\":\"dark\",\"hooks\":{\"PreToolUse\":[" + USER_PRE_TOOL + "]}}"
                        + System.lineSeparator(),
                read(settings));
    }

    /**
     * Uninstalling Claude deletes a settings file that held only its own hooks.
     */
    @Test
    void claudeUninstallDeletesFileHoldingOnlyItsOwnHooks() throws IOException {
        Path settings = root.resolve(".claude/settings.json");
        write(
                settings,
                "{\"hooks\":{\"PreToolUse\":[" + claudeHook() + "],\"SessionStart\":[],\"Stop\":[" + claudeStopHook() + "]}}");

        new ProviderApplicationService().uninstall(location, "claude");

        assertFalse(Files.exists(settings));
    }

    /**
     * Installing Codex adds its hooks after the user's own and keeps every other entry.
     */
    @Test
    void codexInstallOnUserHooks() throws IOException {
        Path hooks = root.resolve(".codex/hooks.json");
        write(
                hooks,
                "{\"hooks\":{\"PreToolUse\":["
                        + USER_PRE_TOOL
                        + "],\"SessionStart\":["
                        + USER_SESSION
                        + "],\"Stop\":[]}}");

        new ProviderApplicationService().install(location, "codex");

        assertEquals(
                "{\"hooks\":{\"PreToolUse\":["
                        + USER_PRE_TOOL
                        + ","
                        + codexHook()
                        + "],\"SessionStart\":["
                        + USER_SESSION
                        + ","
                        + codexSessionHook()
                        + "],\"Stop\":[]}}"
                        + System.lineSeparator(),
                read(hooks));
    }

    /**
     * Copying Codex's hooks into a worktree without a hooks file writes the documented file.
     */
    @Test
    void codexWorktreeCopyOnFreshFile() throws IOException {
        Path worktree = Files.createDirectories(temp.resolve("lane-codex"));

        ProviderHookConfiguration.materializeHook(
                worktree, ProviderRegistry.find("codex"), launcher, location.profile());

        assertEquals(
                "{\"hooks\":{\"PreToolUse\":["
                        + codexHook()
                        + "],\"SessionStart\":["
                        + codexSessionHook()
                        + "]}}"
                        + System.lineSeparator(),
                read(worktree.resolve(".codex/hooks.json")));
    }

    /**
     * Copying Codex's hooks into a worktree keeps the user's hooks and other keys.
     */
    @Test
    void codexWorktreeCopyOnUserHooks() throws IOException {
        Path worktree = Files.createDirectories(temp.resolve("lane-codex-user"));
        write(
                worktree.resolve(".codex/hooks.json"),
                "{\"hooks\":{\"PreToolUse\":[" + USER_PRE_TOOL + "]},\"other\":1}");

        ProviderHookConfiguration.materializeHook(
                worktree, ProviderRegistry.find("codex"), launcher, location.profile());

        assertEquals(
                "{\"hooks\":{\"PreToolUse\":["
                        + USER_PRE_TOOL
                        + ","
                        + codexHook()
                        + "],\"SessionStart\":["
                        + codexSessionHook()
                        + "]},\"other\":1}"
                        + System.lineSeparator(),
                read(worktree.resolve(".codex/hooks.json")));
    }

    /**
     * Uninstalling Codex leaves the user's hooks exactly as they were.
     */
    @Test
    void codexUninstallLeavesUserHooks() throws IOException {
        Path hooks = root.resolve(".codex/hooks.json");
        String user =
                "{\"hooks\":{\"PreToolUse\":["
                        + USER_PRE_TOOL
                        + "],\"SessionStart\":["
                        + USER_SESSION
                        + "]}}";
        write(hooks, user);
        var service = new ProviderApplicationService();
        service.install(location, "codex");

        service.uninstall(location, "codex");

        assertEquals(user + System.lineSeparator(), read(hooks));
    }

    /**
     * Uninstalling Codex drops the keys it emptied.
     */
    @Test
    void codexUninstallDropsEmptiedKeys() throws IOException {
        Path hooks = root.resolve(".codex/hooks.json");
        write(hooks, "{\"hooks\":{\"PreToolUse\":[" + USER_PRE_TOOL + "]}}");
        var service = new ProviderApplicationService();
        service.install(location, "codex");

        service.uninstall(location, "codex");

        assertEquals(
                "{\"hooks\":{\"PreToolUse\":[" + USER_PRE_TOOL + "]}}" + System.lineSeparator(),
                read(hooks));
    }

    /**
     * Uninstalling Codex deletes a hooks file that held only its own hooks.
     */
    @Test
    void codexUninstallDeletesFileHoldingOnlyItsOwnHooks() throws IOException {
        var service = new ProviderApplicationService();
        service.install(location, "codex");
        Path hooks = root.resolve(".codex/hooks.json");
        assertEquals(true, Files.exists(hooks));

        service.uninstall(location, "codex");

        assertFalse(Files.exists(hooks));
    }

    // endregion

    // region Helpers

    /**
     * Returns the JSON of Claude's pre-tool hook entry.
     */
    private String claudeHook() {
        String command =
                quoted(launcher)
                        + " hook claude --profile "
                        + quoted(location.profile());
        return "{\"id\":\"synesis-claude-code\",\"matcher\":\"Edit|Write|Bash|PowerShell|Read|Glob|Grep\",\"hooks\":[{\"type\":\"command\",\"command\":"
                + json(command)
                + "}]}";
    }

    /**
     * Returns the JSON of Claude's stop hook entry.
     */
    private String claudeStopHook() {
        String command =
                quoted(launcher)
                        + " hook claude --profile "
                        + quoted(location.profile());
        return "{\"id\":\"synesis-claude-code-stop\",\"hooks\":[{\"type\":\"command\",\"command\":"
                + json(command)
                + ",\"timeout\":660}]}";
    }

    /**
     * Returns the JSON of Codex's patch hook entry.
     */
    private String codexHook() {
        return "{\"matcher\":\"^apply_patch$\"," + codexHandlers();
    }

    /**
     * Returns the JSON of Codex's session-start hook entry.
     */
    private String codexSessionHook() {
        return "{\"id\":\"synesis-codex-session\",\"matcher\":\"startup|resume\"," + codexHandlers();
    }

    /**
     * Returns the JSON of the command handlers both Codex entries share.
     */
    private String codexHandlers() {
        return "\"hooks\":[{\"type\":\"command\",\"command\":"
                + json(quoted(launcher) + " hook codex")
                + ",\"commandWindows\":"
                + json("cmd.exe /d /s /c \"" + quoted(launcher) + " hook codex\"")
                + "}]}";
    }

    /**
     * Quotes the absolute normalised path.
     */
    private static String quoted(Path path) {
        return "\"" + path.toAbsolutePath().normalize() + "\"";
    }

    /**
     * Returns the text as a JSON string literal.
     */
    private static String json(String text) {
        return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /**
     * Writes the file, creating its folder.
     */
    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    /**
     * Reads the file as text.
     */
    private static String read(Path file) throws IOException {
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    /**
     * Sets the system property to the value, or clears it when the value is null.
     */
    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    // endregion
}
