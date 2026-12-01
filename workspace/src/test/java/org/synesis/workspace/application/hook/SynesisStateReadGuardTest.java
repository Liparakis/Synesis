package org.synesis.workspace.application.hook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.workspace.infrastructure.json.ProviderJson;

/**
 * The provider's own file tools are refused Synesis's state and keys (ADR-0104): they run outside the sandbox, so the
 * PreToolUse hook is where they are stopped. The agent's own lane worktree, which lives inside the state, stays readable.
 */
class SynesisStateReadGuardTest {

    // region Fields

    /**
     * The temporary directory that holds the fake home, the control checkout and the lanes.
     */
    @TempDir
    Path temp;

    /**
     * The user home property before the test, restored afterwards.
     */
    private String previousHome;

    /**
     * The control checkout.
     */
    private Path control;

    /**
     * The lane the guarded agent works in.
     */
    private Path lane;

    /**
     * Another agent's lane.
     */
    private Path otherLane;

    // endregion

    // region Setup

    /**
     * Points the user home at a temporary folder and creates the control checkout and two lanes under it.
     */
    @BeforeEach
    void layout() throws Exception {
        previousHome = System.getProperty("user.home");
        Path home = Files.createDirectories(temp.resolve("home"));
        System.setProperty("user.home", home.toString());
        // Under user.home/.synesis, which is an application-state folder on every platform.
        Path worktrees = Files.createDirectories(home.resolve(".synesis/workspaces/p/worktrees"));
        lane = Files.createDirectories(worktrees.resolve("lane1"));
        otherLane = Files.createDirectories(worktrees.resolve("lane2"));
        Files.createDirectories(lane.resolve(".synesis/local"));
        Files.writeString(lane.resolve(".synesis/local/workspace-binding.json"), "{}");
        Files.writeString(lane.resolve("README.md"), "mine");
        Files.writeString(otherLane.resolve("README.md"), "theirs");
        control = Files.createDirectories(temp.resolve("project"));
        Files.createDirectories(control.resolve(".synesis/local/profile/operator"));
        Files.createDirectories(control.resolve(".synesis/local/profile/link"));
        Files.writeString(control.resolve(".synesis/local/profile/operator/operator.key"), "key");
        Files.writeString(control.resolve(".synesis/local/profile/link/identity.bin"), "key");
    }

    /**
     * Restores the user home property.
     */
    @AfterEach
    void restore() {
        System.setProperty("user.home", previousHome);
    }

    // endregion

    // region Tests

    /**
     * The keys of a project cannot be read by Read, Grep or Glob, however the path is spelled.
     */
    @Test
    void theKeysOfAProjectCannotBeReadByAnyOfTheThreeTools() {
        Path operatorKey = control.resolve(".synesis/local/profile/operator/operator.key");
        Path nodeKey = control.resolve(".synesis/local/profile/link/identity.bin");

        assertTrue(refuses("Read", Map.of("file_path", operatorKey.toString()), lane));
        assertTrue(refuses("Read", Map.of("file_path", nodeKey.toString()), lane));
        assertTrue(refuses("Grep", Map.of("pattern", "x", "path", operatorKey.getParent().toString()), lane));
        assertTrue(refuses("Glob", Map.of("pattern", "*", "path", nodeKey.getParent().toString()), lane));
        assertTrue(refuses("Glob", Map.of("pattern", control.toString().replace('\\', '/') + "/.synesis/**"), lane));
        assertTrue(refuses("Read", Map.of("file_path", ".synesis/local/profile/operator/operator.key"), control));
    }

    /**
     * Another lane's files and searches above the lanes are refused, while the agent's own lane is readable.
     */
    @Test
    void theApplicationStateOfOtherLanesAndSearchesAboveItAreRefusedButTheOwnLaneIsNot() {
        assertEquals(java.util.Optional.empty(), SynesisStateReadGuard.denial("Read", Map.of("file_path", lane.resolve("README.md").toString()), lane.toString()));
        assertEquals(java.util.Optional.empty(), SynesisStateReadGuard.denial("Read", Map.of("file_path", "README.md"), lane.toString()));
        assertEquals(java.util.Optional.empty(), SynesisStateReadGuard.denial("Grep", Map.of("pattern", "mine"), lane.toString()), "a search with no path starts in the lane");
        assertEquals(java.util.Optional.empty(), SynesisStateReadGuard.denial("Glob", Map.of("pattern", "**/*.md"), lane.toString()));

        assertTrue(refuses("Read", Map.of("file_path", otherLane.resolve("README.md").toString()), lane));
        assertTrue(refuses("Read", Map.of("file_path", "../lane2/README.md"), lane));
        assertTrue(refuses("Glob", Map.of("pattern", "*", "path", lane.getParent().toString()), lane), "the folder of the lanes");
        assertTrue(refuses("Grep", Map.of("pattern", "x", "path", Path.of(System.getProperty("user.home")).toString()), lane), "a search above the state reads it");
    }

    /**
     * A subfolder of the lane keeps the lane's exception, and tools other than the three readers are left to other
     * guards.
     */
    @Test
    void aSubfolderOfTheLaneKeepsTheLaneExceptionAndOtherToolsAreNotTouched() throws Exception {
        Path src = Files.createDirectories(lane.resolve("src"));

        assertEquals(java.util.Optional.empty(), SynesisStateReadGuard.denial("Read", Map.of("file_path", "../README.md"), src.toString()));
        assertEquals(java.util.Optional.empty(), SynesisStateReadGuard.denial("Bash", Map.of("command", "cat " + control.resolve(".synesis/x")), lane.toString()));
        assertEquals(java.util.Optional.empty(), SynesisStateReadGuard.denial("Edit", Map.of("file_path", otherLane.resolve("README.md").toString()), lane.toString()),
                "writes are the other guards' business");
    }

    /**
     * A search rooted in the control checkout or above it is refused with a reason that names the assigned worktree,
     * while searches inside a lane or subfolder are allowed.
     */
    @Test
    void aSearchRootedInTheControlCheckoutOrAboveItIsRefusedWithAnActionableReason() throws Exception {
        Path src = Files.createDirectories(control.resolve("src"));
        String reason = SynesisStateReadGuard.denial("Glob", Map.of("pattern", "**/identity.bin"), control.toString()).orElseThrow();
        assertTrue(reason.contains("assigned worktree"), reason);

        assertTrue(refuses("Glob", Map.of("pattern", "**/identity.bin"), control), "no path means the working directory");
        assertTrue(refuses("Grep", Map.of("pattern", "projectId"), control));
        assertTrue(refuses("Grep", Map.of("pattern", "x", "path", "."), control));
        assertTrue(refuses("Grep", Map.of("pattern", "x", "path", "src/.."), control), "a relative path that resolves to the root");
        assertTrue(refuses("Glob", Map.of("pattern", "*", "path", ".."), src), "a folder above the root");
        assertTrue(refuses("Grep", Map.of("pattern", "x", "path", control.toString()), lane), "an absolute control root from a lane");
        assertTrue(refuses("Glob", Map.of("pattern", "*", "path", temp.toString()), lane), "above the control root");
        assertTrue(refuses("Glob", Map.of("pattern", control.toString().replace('\\', '/') + "/**/*.bin"), lane));

        assertEquals(java.util.Optional.empty(), SynesisStateReadGuard.denial("Grep", Map.of("pattern", "x"), src.toString()), "a subfolder holds no .synesis");
        assertEquals(java.util.Optional.empty(), SynesisStateReadGuard.denial("Glob", Map.of("pattern", "*", "path", src.toString()), lane.toString()));
        assertEquals(java.util.Optional.empty(), SynesisStateReadGuard.denial("Grep", Map.of("pattern", "x", "path", "."), lane.toString()), "the lane stays searchable");
        assertEquals(java.util.Optional.empty(), SynesisStateReadGuard.denial("Read", Map.of("file_path", "src/a.txt"), control.toString()), "reading a project file is not a search");
    }

    /**
     * A path with a NUL character is refused, and a hook event that cannot be decided blocks, except a stop event.
     */
    @Test
    void aMalformedPathIsRefusedAndAnUndecidedHookEventBlocksExceptStop() {
        String event = ProviderJson.write(Map.of("hook_event_name", "PreToolUse", "tool_name", "Read", "cwd", lane.toString(),
                "tool_input", Map.of("file_path", "bad\u0000path")));

        HookApplicationService.HookExecutionResult result = new HookApplicationService().claudeCode(temp.resolve("profile"), event, null, java.time.Duration.ZERO);

        assertEquals("BLOCKED", result.outcome());
        assertTrue(HookApplicationService.blocksWhenUndecided(event));
        assertTrue(HookApplicationService.blocksWhenUndecided("not json"));
        assertTrue(!HookApplicationService.blocksWhenUndecided("{\"hook_event_name\":\"Stop\"}"), "a failed Stop lets the agent stop");
    }

    /**
     * The hook refuses a call that reads an operator key with the provider's deny answer.
     */
    @Test
    void theHookRefusesTheCallWithTheProvidersDenyAnswer() {
        String event = ProviderJson.write(Map.of("hook_event_name", "PreToolUse", "tool_name", "Read", "cwd", lane.toString(),
                "tool_input", Map.of("file_path", control.resolve(".synesis/local/profile/operator/operator.key").toString())));

        HookApplicationService.HookExecutionResult result = new HookApplicationService().claudeCode(temp.resolve("profile"), event, null, java.time.Duration.ZERO);

        assertEquals("BLOCKED", result.outcome());
        assertTrue(result.responseJson().contains("\"permissionDecision\":\"deny\""), result.responseJson());
    }

    // endregion

    // region Helpers

    /**
     * Tells whether the guard denies the tool call from the directory.
     */
    private boolean refuses(String tool, Map<String, Object> input, Path cwd) {
        return SynesisStateReadGuard.denial(tool, input, cwd.toString()).isPresent();
    }

    // endregion
}
