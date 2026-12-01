package org.synesis.workspace.application.hook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Proves that every spelling that can name a lane's {@code .synesis} folder is refused, not only the exact name.
 */
class SynesisStateReadGuardProposalFixTest {

    // region Fields

    /**
     * The test's folder.
     */
    @TempDir
    private Path temp;

    /**
     * The {@code user.home} before the test, restored after it.
     */
    private String previousHome;

    /**
     * The agent's lane worktree, inside the application state.
     */
    private Path lane;

    // endregion

    // region Setup

    /**
     * Lays out a lane worktree under {@code user.home/.synesis}, with its own binding marker.
     *
     * @throws Exception when the layout cannot be written
     */
    @BeforeEach
    void layout() throws Exception {
        previousHome = System.getProperty("user.home");
        var home = Files.createDirectories(temp.resolve("home"));
        System.setProperty("user.home", home.toString());
        lane = Files.createDirectories(home.resolve(".synesis/workspaces/p/worktrees/lane1"));
        Files.createDirectories(lane.resolve(".synesis/local"));
        Files.writeString(lane.resolve(".synesis/local/workspace-binding.json"), "{}");
        Files.createDirectories(lane.resolve("src"));
    }

    /**
     * Restores {@code user.home}.
     */
    @AfterEach
    void restore() {
        System.setProperty("user.home", previousHome);
    }

    // endregion

    // region Tests

    /**
     * Wildcard, case, trailing-dot and dot-slash spellings of the state folder are refused in a glob pattern.
     */
    @Test
    void globSpellingsOfTheStateFolderAreRefused() {
        for (var pattern : new String[]{".synes*/local/*", ".SYNESIS/local/*", ".synesis./local/*", "./.synesis/local/*", ".[s]ynesis/**", "{src,.synesis}/**", "?synesis/*", ".Synes?s/local/*", "**/.synes*/**"}) {
            assertTrue(refuses("Glob", Map.of("pattern", pattern)), pattern);
            assertTrue(refuses("Grep", Map.of("pattern", "x", "glob", pattern)), pattern);
        }
    }

    /**
     * Case, trailing-dot, dot-slash and short-name spellings of the state folder are refused as a path.
     */
    @Test
    void pathSpellingsOfTheStateFolderAreRefused() {
        for (var path : new String[]{".SYNESIS/local/workspace-binding.json", ".synesis./local/workspace-binding.json", "./.synesis/local/workspace-binding.json", "SYNESI~1/local/workspace-binding.json"}) {
            assertTrue(refuses("Read", Map.of("file_path", path)), path);
        }
    }

    /**
     * Ordinary searches of the lane stay allowed.
     */
    @Test
    void ordinarySearchesOfTheLaneStayAllowed() {
        for (var pattern : new String[]{"**/*.md", "*", "src/**/*.java", "*.synesis-notes"}) {
            assertEquals(Optional.empty(), SynesisStateReadGuard.denial("Glob", Map.of("pattern", pattern), lane.toString()), pattern);
        }
    }

    // endregion

    // region Helpers

    /**
     * Tells whether the guard refuses a call made from the lane.
     *
     * @param tool  the tool
     * @param input the call's input
     * @return whether it is refused
     */
    private boolean refuses(String tool, Map<String, Object> input) {
        return SynesisStateReadGuard.denial(tool, input, lane.toString()).isPresent();
    }

    // endregion
}
