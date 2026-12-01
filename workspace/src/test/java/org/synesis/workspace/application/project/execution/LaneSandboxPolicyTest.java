package org.synesis.workspace.application.project.execution;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.project.execution.sandbox.SandboxPolicy;

/**
 * What a lane's command cannot see, whatever the platform: the keys of the project and the application state.
 */
class LaneSandboxPolicyTest {

    // region Fields

    /**
     * The temporary directory that holds the fake home, the project and the lanes.
     */
    @TempDir
    Path temp;

    /**
     * The user home property before the test, restored afterwards.
     */
    private String previousHome;

    // endregion

    // region Setup

    /**
     * Points the user home at a temporary folder.
     */
    @BeforeEach
    void isolateHome() throws Exception {
        previousHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(temp.resolve("home")).toString());
    }

    /**
     * Restores the user home property.
     */
    @AfterEach
    void restoreHome() {
        System.setProperty("user.home", previousHome);
    }

    // endregion

    // region Tests

    /**
     * The operator key, the node key, the application state and other lanes are hidden from a lane's sandbox.
     */
    @Test
    void theOperatorKeyTheNodeKeyAndTheApplicationStateAreHidden() throws Exception {
        Path control = Files.createDirectories(temp.resolve("project"));
        Path synesis = Files.createDirectories(control.resolve(".synesis"));
        var location = new ProjectLocation(control, synesis, synesis.resolve("project.json"), synesis.resolve("local/profile"), UUID.randomUUID(), Instant.now());
        Files.createDirectories(location.operatorKeyFile().getParent());
        Files.writeString(location.operatorKeyFile(), "key");
        Files.createDirectories(location.linkDirectory());
        Files.writeString(location.linkDirectory().resolve("identity.bin"), "key");
        Path state = Files.createDirectories(temp.resolve("home/.synesis/Synesis"));
        Path lane = Files.createDirectories(state.resolve("workspaces/p/worktrees/lane1"));
        Path privateTemp = Files.createDirectories(temp.resolve("private"));

        SandboxPolicy policy = LaneSandboxPolicy.derive(lane, control, privateTemp);

        assertTrue(hides(policy, location.operatorKeyFile()), "the operator key is hidden: " + policy.hidden());
        assertTrue(hides(policy, location.linkDirectory().resolve("identity.bin")), "the node key is hidden: " + policy.hidden());
        assertTrue(hides(policy, state.resolve("link/identity.bin")), "the application state is hidden: " + policy.hidden());
        assertTrue(hides(policy, state.resolve("workspaces/p/worktrees/lane2/f.txt")), "other lanes are hidden: " + policy.hidden());
    }

    /**
     * ADR-0104 "Residual": on Linux and macOS the sandbox hid only the home folder, so another project stored elsewhere
     * (here beside the home, as {@code /srv/project} would be) kept its {@code .synesis}, node key included, readable.
     */
    @Test
    void anotherProjectThisComputerKnowsIsHiddenWhereverItIsStored() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("windows"),
                "Windows labels the state no-read-up instead");
        Path other = Files.createDirectories(temp.resolve("srv/other"));
        org.synesis.workspace.test.TestGit.run(other, "init", "-q");
        new org.synesis.workspace.application.ProjectApplicationService().init(other, false);
        new org.synesis.workspace.discovery.KnownProjectRegistry().register(other);
        Path control = Files.createDirectories(temp.resolve("project"));
        Path lane = Files.createDirectories(temp.resolve("home/.synesis/Synesis/workspaces/p/worktrees/lane1"));

        SandboxPolicy policy = LaneSandboxPolicy.derive(lane, control, Files.createDirectories(temp.resolve("private")));

        assertTrue(hides(policy, other.resolve(".synesis/local/profile/link/identity.bin")), "the other project's node key is hidden: " + policy.hidden());
    }

    // endregion

    // region Helpers

    /**
     * Tells whether the policy hides the path.
     */
    private static boolean hides(SandboxPolicy policy, Path path) {
        Path real = ApplicationStatePaths.real(path);
        return policy.hidden().stream().anyMatch(real::startsWith);
    }

    // endregion
}
