package org.synesis.cli.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.workspace.application.ProjectApplicationService;

/**
 * Proves {@code check-action} judges the scope the way the hooks do: by the target's real project-relative path, not by
 * how the caller spelled it.
 */
final class CheckActionCommandProposalFixTest {

    /**
     * The constraint scope every case is checked against.
     */
    private static final String PROTECTED = "src/protected/**";

    /**
     * Folder for the test's project and CLI profile.
     */
    @TempDir
    Path tmp;

    /**
     * The initialized project, holding one block constraint on {@link #PROTECTED}.
     */
    private Path root;

    /**
     * Initializes a committed Git project with a protected folder on disk and a block constraint over it.
     *
     * @throws Exception when Git or the CLI fails
     */
    @BeforeEach
    void initProject() throws Exception {
        root = Files.createDirectories(tmp.resolve("project"));
        git("init");
        git("config", "user.name", "Test User");
        git("config", "user.email", "test@example.com");
        Files.createDirectories(root.resolve("src/protected"));
        Files.writeString(root.resolve("src/protected/file.txt"), "frozen\n");
        git("add", ".");
        git("commit", "-m", "initial commit");
        new ProjectApplicationService().init(root, false);
        var project = run("project", "create", "--project", root.toString(), "--peer", "sl1-" + "0".repeat(64));
        assertEquals(ExitCodes.OK, project.exit(), () -> project.stdout() + " " + project.stderr());
        var created = run("constraint", "create", "--project", root.toString(), "--title", "Protect source", "--rationale", "Frozen source scope.", "--scope", PROTECTED,
                "--effect", "block");
        assertEquals(ExitCodes.OK, created.exit(), () -> created.stdout() + " " + created.stderr());
    }

    /**
     * An absolute spelling of a protected file is blocked, as a hook would block it.
     */
    @Test
    void anAbsoluteScopeInsideAProtectedFolderIsBlocked() {
        var checked = check(root.resolve("src/protected/file.txt").toString());

        assertEquals(ExitCodes.LOCAL_CONFIGURATION, checked.exit(), () -> checked.stdout() + " " + checked.stderr());
        assertTrue(checked.stdout().contains("ACTION_RESULT=BLOCKED"), checked.stdout()::toString);
    }

    /**
     * On a case-insensitive file system a case variant names the same protected file, so it is blocked too.
     */
    @Test
    void aCaseVariantOfAProtectedFileIsBlockedWhereTheFileSystemIgnoresCase() {
        assumeTrue(Files.exists(root.resolve("SRC/Protected/FILE.txt")), "the file system is case-sensitive");

        var checked = check("SRC/Protected/FILE.txt");

        assertEquals(ExitCodes.LOCAL_CONFIGURATION, checked.exit(), () -> checked.stdout() + " " + checked.stderr());
        assertTrue(checked.stdout().contains("ACTION_RESULT=BLOCKED"), checked.stdout()::toString);
    }

    /**
     * A scope outside the protected folder stays allowed.
     */
    @Test
    void aScopeOutsideTheProtectedFolderIsAllowed() {
        var checked = check("docs/readme.txt");

        assertEquals(ExitCodes.OK, checked.exit(), () -> checked.stdout() + " " + checked.stderr());
        assertTrue(checked.stdout().contains("ACTION_RESULT=ALLOWED"), checked.stdout()::toString);
    }

    /**
     * A blank scope cannot be judged, so it is refused as invalid input instead of being reported as allowed.
     */
    @Test
    void aScopeTheGuardrailCannotJudgeIsRefusedNotAllowed() {
        var checked = check(" ");

        assertEquals(ExitCodes.LOCAL_CONFIGURATION, checked.exit(), () -> checked.stdout() + " " + checked.stderr());
        assertTrue(checked.stdout().contains("ACTION_RESULT=INVALID_INPUT"), checked.stdout()::toString);
        assertFalse(checked.stdout().contains("ACTION_RESULT=ALLOWED"), checked.stdout()::toString);
    }

    /**
     * A scope outside the project is refused as invalid input with the resolver's reason, not reported as an
     * unconfigured project.
     */
    @Test
    void aScopeOutsideTheProjectIsInvalidInputNotAnUnconfiguredProject() {
        var checked = check("../outside.txt");

        assertEquals(ExitCodes.LOCAL_CONFIGURATION, checked.exit(), () -> checked.stdout() + " " + checked.stderr());
        assertTrue(checked.stdout().contains("ACTION_RESULT=INVALID_INPUT"), checked.stdout()::toString);
        assertTrue(checked.stdout().contains("REASON=Target path outside project root: ../outside.txt"), checked.stdout()::toString);
        assertFalse(checked.stderr().contains("PROJECT_NOT_CONFIGURED"), checked.stderr()::toString);
    }

    /**
     * Runs {@code check-action} on one scope.
     *
     * @param scope the scope as the caller spells it
     * @return the invocation's result
     */
    private CliHarness.Result check(String scope) {
        return run("check-action", "--project", root.toString(), "--scope", scope, "--action", "edit");
    }

    /**
     * Runs one CLI invocation with this test's profile.
     *
     * @param arguments the command line
     * @return the invocation's result
     */
    private CliHarness.Result run(String... arguments) {
        return CliHarness.run(tmp.resolve("cli-profile"), arguments);
    }

    /**
     * Runs Git in the project and requires it to succeed.
     *
     * @param arguments Git's arguments
     * @throws Exception when Git cannot start or fails
     */
    private void git(String... arguments) throws Exception {
        var command = new ArrayList<>(List.of("git", "-C", root.toString()));
        command.addAll(List.of(arguments));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), String.join(" ", command) + "\n" + output);
    }
}
