package org.synesis.cli.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.cli.command.CliHarness.Result;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.project.ProjectLocation;

/**
 * The commands that sign the owner's decisions (ADR-0104, Part A): they ask for the operator key's passphrase at a
 * terminal, refuse where no one can type it, and leave the project file and the log as they were when they refuse.
 */
class ProjectPolicyCommandTest {

    // region Constants

    /**
     * The CLI profile directory name, relative to the temporary directory.
     */
    private static final String PROFILE = "cli-profile";

    /**
     * The operator passphrase typed at each prompt.
     */
    private static final String PASSPHRASE = ProjectValidationCommandTest.PASSPHRASE;

    // endregion

    // region Fields

    /**
     * The directory that holds the project and the profile.
     */
    @TempDir
    Path tmp;

    /**
     * The root of the Git project.
     */
    private Path root;

    /**
     * The location of the initialized project.
     */
    private ProjectLocation location;

    /**
     * The project root, as the path string the commands take.
     */
    private String project;

    // endregion

    // region Setup

    /**
     * Creates a Git project with one commit and initializes Synesis in it before each test.
     */
    @BeforeEach
    void initProject() throws Exception {
        root = Files.createDirectories(tmp.resolve("project"));
        git(root, "init");
        git(root, "config", "user.name", "Test User");
        git(root, "config", "user.email", "test@example.com");
        Files.writeString(root.resolve("README.md"), "# Baseline\n");
        git(root, "add", "README.md");
        git(root, "commit", "-m", "initial commit");
        location = new ProjectApplicationService().init(root, false).location();
        project = root.toString();
    }

    // endregion

    // region Tests

    /**
     * Proves that a signing command with no terminal is refused in the error shape and creates no key and no baseline.
     */
    @Test
    void aCommandWithNoTerminalToTypeAtIsRefusedInTheErrorShapeAndSignsNothing() throws Exception {
        var refused = CliHarness.run(tmp.resolve(PROFILE), "project", "validation", "set", "--project", project, "--", "git", "status");

        refused.assertIs(ExitCodes.LOCAL_CONFIGURATION, List.of(),
                CliHarness.shaped("OPERATOR_KEY_UNAVAILABLE", "~REASON=.+"));
        assertFalse(Files.exists(location.operatorKeyFile()), "no passphrase, no key");
        assertEquals("NOT_ADOPTED", policyBaseline(), "no baseline was written");
    }

    /**
     * Proves that a wrong passphrase is refused and the earlier decision stays in force.
     */
    @Test
    void aWrongPassphraseIsRefusedAndTheDecisionStays() throws Exception {
        assertEquals(0, run("project", "validation", "set", "--project", project, "--", "git", "status").exit());

        var wrong = runTyping(List.of("not the passphrase"), "project", "validation", "clear", "--project", project);

        wrong.assertIs(ExitCodes.LOCAL_CONFIGURATION, List.of(), CliHarness.shaped("OPERATOR_PASSPHRASE_WRONG", "~REASON=.+"));
        assertTrue(run("project", "validation", "show", "--project", project).stdout().contains("VALIDATION=DECLARED"));
    }

    /**
     * Proves that a new key is refused when the two passphrases differ or the passphrase is too short, and no key file
     * is created.
     */
    @Test
    void aNewKeyNeedsTheSamePassphraseTwiceAndAtLeastEightCharacters() throws Exception {
        var mismatch = runTyping(List.of(PASSPHRASE, "something else entirely"), "project", "review", "set", "mandatory", "--project", project);
        var tooShort = runTyping(List.of("short", "short"), "project", "review", "set", "mandatory", "--project", project);

        mismatch.assertIs(ExitCodes.LOCAL_CONFIGURATION, List.of(), CliHarness.shaped("OPERATOR_PASSPHRASE_MISMATCH", "~REASON=.+"));
        tooShort.assertIs(ExitCodes.LOCAL_CONFIGURATION, List.of(), CliHarness.shaped("OPERATOR_PASSPHRASE_TOO_SHORT", "~REASON=.+"));
        assertFalse(Files.exists(location.operatorKeyFile()));
    }

    /**
     * Proves that the recovery words shown once when the key is made restore a deleted key under a new passphrase, and
     * that other words are refused.
     */
    @Test
    void theWordsPrintedOnceRestoreALostKeyUnderANewPassphrase() throws Exception {
        var made = run("project", "review", "set", "mandatory", "--project", project);
        var words = made.stdout().stream().filter(line -> line.startsWith("OPERATOR_WORDS=")).findFirst().orElseThrow().substring("OPERATOR_WORDS=".length());
        assertEquals(24, words.split(" ").length);
        assertTrue(run("project", "review", "set", "none", "--project", project).stdout().stream().noneMatch(line -> line.startsWith("OPERATOR_WORDS=")),
                "the words are shown only when the key is made");
        Files.delete(location.operatorKeyFile());

        var restored = runTyping(List.of(words, "a new passphrase", "a new passphrase"), "project", "policy", "restore-key", "--project", project);

        assertEquals(0, restored.exit(), restored.toString());
        assertTrue(restored.stdout().contains("OPERATOR_KEY_RESTORED=true"));
        assertEquals(0, runTyping(List.of("a new passphrase"), "project", "review", "set", "mandatory", "--project", project).exit());
        var wrong = runTyping(List.of(String.join(" ", org.synesis.coordination.domain.membership.RecoveryKey.generate().words())),
                "project", "policy", "restore-key", "--project", project);
        wrong.assertIs(ExitCodes.LOCAL_CONFIGURATION, List.of(), CliHarness.shaped("OPERATOR_WORDS_WRONG", "~REASON=.+"));
    }

    /**
     * Proves that the operator key file does not contain the passphrase.
     */
    @Test
    void theKeyFileHasNoPlaintextOfThePassphrase() throws Exception {
        assertEquals(0, run("project", "review", "set", "mandatory", "--project", project).exit());

        var file = Files.readAllBytes(location.operatorKeyFile());

        assertFalse(new String(file, java.nio.charset.StandardCharsets.ISO_8859_1).contains(PASSPHRASE));
    }

    /**
     * Proves that review can be set to mandatory and none, shown, and that an unknown value is a usage error.
     */
    @Test
    void reviewIsSetShownAndNoLongerAHandEditedFileField() throws Exception {
        var set = run("project", "review", "set", "mandatory", "--project", project);

        assertEquals(0, set.exit(), set.toString());
        assertTrue(set.stdout().contains("REVIEW=MANDATORY"), set.toString());
        run("project", "review", "set", "none", "--project", project);
        assertTrue(run("project", "review", "show", "--project", project).stdout().contains("REVIEW=NONE"));
        assertEquals(ExitCodes.USAGE, run("project", "review", "set", "sometimes", "--project", project).exit());
    }

    /**
     * Proves that unsandboxed commands are denied by default and are allowed and denied again only by signed decisions.
     */
    @Test
    void unsandboxedCommandsAreAllowedAndDeniedBySignedDecisionsOnly() throws Exception {
        var shown = run("project", "sandbox", "show", "--project", project);
        assertTrue(shown.stdout().contains("UNSANDBOXED_COMMANDS=DENY"), shown.toString());
        assertTrue(shown.stdout().stream().anyMatch(line -> line.startsWith("SANDBOX=")), shown.toString());
        assertTrue(shown.stdout().stream().anyMatch(line -> line.startsWith("SANDBOX_AVAILABLE=")), shown.toString());

        var allowed = run("project", "sandbox", "allow-unsandboxed", "--project", project);
        assertEquals(0, allowed.exit(), allowed.toString());
        assertTrue(allowed.stdout().contains("UNSANDBOXED_COMMANDS=ALLOW"), allowed.toString());
        assertTrue(allowed.stdout().stream().anyMatch(line -> line.startsWith("WARNING=")), allowed.toString());
        assertTrue(allowed.stdout().stream().anyMatch(line -> line.startsWith("DECISION_ENTRY=")), allowed.toString());
        assertTrue(run("project", "sandbox", "show", "--project", project).stdout().contains("UNSANDBOXED_COMMANDS=ALLOW"));

        assertEquals(0, run("project", "sandbox", "deny-unsandboxed", "--project", project).exit());
        assertTrue(run("project", "sandbox", "show", "--project", project).stdout().contains("UNSANDBOXED_COMMANDS=DENY"));
    }

    /**
     * Proves that allowing unsandboxed commands with no terminal is refused and leaves them denied.
     */
    @Test
    void anAllowanceWithNoTerminalToTypeAtIsRefusedAndSignsNothing() throws Exception {
        var refused = CliHarness.run(tmp.resolve(PROFILE), "project", "sandbox", "allow-unsandboxed", "--project", project);

        refused.assertIs(ExitCodes.LOCAL_CONFIGURATION, List.of(), CliHarness.shaped("OPERATOR_KEY_UNAVAILABLE", "~REASON=.+"));
        assertTrue(run("project", "sandbox", "show", "--project", project).stdout().contains("UNSANDBOXED_COMMANDS=DENY"));
    }

    /**
     * Proves that the policy comes from the log, not from an edited project file, and that policy show reports the file
     * as ignored.
     */
    @Test
    void anEditedProjectFileChangesNothingAndPolicyShowSaysItIsIgnored() throws Exception {
        assertEquals(0, run("project", "validation", "set", "--project", project, "--also-in-lane", "--", "git", "status").exit());
        assertEquals(0, run("project", "review", "set", "mandatory", "--project", project).exit());

        Files.writeString(location.metadataFile(), document(""));
        var shown = run("project", "policy", "show", "--project", project);

        assertTrue(shown.stdout().contains("POLICY_BASELINE=SIGNED"), shown.toString());
        assertTrue(shown.stdout().contains("POLICY_SOURCE=LOG"), shown.toString());
        assertTrue(shown.stdout().contains("VALIDATION=DECLARED"), shown.toString());
        assertTrue(shown.stdout().contains("VALIDATION_ALSO_IN_LANE=true"), shown.toString());
        assertTrue(shown.stdout().contains("REVIEW=MANDATORY"), shown.toString());
        assertTrue(shown.stdout().contains("UNSANDBOXED_COMMANDS=DENY"), shown.toString());
        assertTrue(shown.stdout().contains("POLICY_FILE=IGNORED"), shown.toString());
    }

    /**
     * Proves that adopt signs the committed file as the baseline, names what it adopted and the key, and adopting again
     * adopts nothing.
     */
    @Test
    void adoptSignsTheCommittedFileAsTheBaselineAndPrintsWhatItAdopted() throws Exception {
        Files.writeString(location.metadataFile(), document(",\"validation\":{\"argv\":[\"git\",\"status\"],\"workingDirectory\":\".\",\"timeoutSeconds\":30},\"review\":{\"mandatory\":true}"));
        git(root, "add", ".synesis/project.json");
        git(root, "commit", "-m", "policy");
        assertEquals("NOT_ADOPTED", policyBaseline());

        var adopted = run("project", "policy", "adopt", "--project", project);

        assertEquals(0, adopted.exit(), adopted.toString());
        assertTrue(adopted.stdout().contains("POLICY_BASELINE=SIGNED"), adopted.toString());
        assertTrue(adopted.stdout().contains("POLICY_ADOPTED=validation"), adopted.toString());
        assertTrue(adopted.stdout().contains("POLICY_ADOPTED=review"), adopted.toString());
        assertEquals("SIGNED", policyBaseline());
        var signedWith = adopted.stdout().stream().filter(line -> line.startsWith("OPERATOR_KEY=")).findFirst().orElseThrow();
        assertTrue(signedWith.matches("OPERATOR_KEY=sl1-[0-9a-f]{64}"), "the key the project now trusts is shown to the person who made it: " + adopted);
        assertTrue(run("project", "policy", "show", "--project", project).stdout().contains(signedWith), "policy show names the same key");
        var again = run("project", "policy", "adopt", "--project", project);
        assertEquals(0, again.exit());
        assertTrue(again.stdout().contains("POLICY_ADOPTED=NONE"), "adopting again writes nothing: " + again);
    }

    /**
     * Proves that a working file that differs from the committed one blocks signing until a person chooses a copy, and
     * an unknown choice is a usage error.
     */
    @Test
    void aDifferingWorkingFileIsNotAdoptedUntilAPersonPicksWhichOne() throws Exception {
        Files.writeString(location.metadataFile(), document(",\"review\":{\"mandatory\":true}"));
        git(root, "add", ".synesis/project.json");
        git(root, "commit", "-m", "policy");
        Files.writeString(location.metadataFile(), document(""));

        var refused = run("project", "validation", "set", "--project", project, "--", "git", "status");
        var refusedAdopt = run("project", "policy", "adopt", "--project", project);

        refused.assertIs(ExitCodes.LOCAL_CONFIGURATION, List.of(), CliHarness.shaped("POLICY_ADOPTION_NEEDS_CONFIRMATION", "~REASON=.+"));
        assertEquals(ExitCodes.LOCAL_CONFIGURATION, refusedAdopt.exit());
        assertFalse(Files.exists(location.operatorKeyFile()), "nothing was signed");
        assertTrue(run("project", "policy", "show", "--project", project).stdout().contains("POLICY_ADOPTION=CONFIRMATION_NEEDED"));

        var head = run("project", "policy", "adopt", "--from", "head", "--project", project);

        assertEquals(0, head.exit(), head.toString());
        assertTrue(run("project", "review", "show", "--project", project).stdout().contains("REVIEW=MANDATORY"), "the committed copy was picked");
        assertEquals(ExitCodes.USAGE, run("project", "policy", "adopt", "--from", "elsewhere", "--project", project).exit());
    }

    /**
     * Proves that a truncated log makes the gate readers refuse in the error shape instead of falling back to the
     * project file.
     */
    @Test
    void aLogThatCannotBeReadRefusesTheGateReadersInTheErrorShapeAndNeverFallsBackToTheFile() throws Exception {
        assertEquals(0, run("project", "validation", "set", "--project", project, "--", "git", "status").exit());
        try (var files = Files.walk(location.coordinationDirectory())) {
            for (Path entry : files.filter(Files::isRegularFile).filter(path -> path.toString().contains("events")).toList()) {
                var bytes = Files.readAllBytes(entry);
                Files.write(entry, java.util.Arrays.copyOf(bytes, bytes.length / 2));
            }
        }

        var shown = run("project", "validation", "show", "--project", project);

        shown.assertIs(ExitCodes.LOCAL_CONFIGURATION, List.of(), CliHarness.shaped("POLICY_UNAVAILABLE", "~REASON=.*"));
        assertEquals(ExitCodes.LOCAL_CONFIGURATION, run("project", "review", "show", "--project", project).exit());
    }

    /**
     * Proves that an invalid validation command is refused before a key or a baseline is created.
     */
    @Test
    void anInvalidValidationCommandIsRefusedBeforeAnythingIsSigned() throws Exception {
        var refused = run("project", "validation", "set", "--project", project, "--directory", "/abs", "--", "git", "status");

        assertTrue(refused.exit() != 0, refused.toString());
        assertFalse(Files.exists(location.operatorKeyFile()), "a refused command creates no key");
        assertEquals("NOT_ADOPTED", policyBaseline());
    }

    // endregion

    // region Helpers

    /**
     * Runs Git in a directory and asserts that it exits successfully.
     */
    private static void git(Path directory, String... arguments) throws Exception {
        List<String> command = new java.util.ArrayList<>(List.of("git", "-C", directory.toString()));
        command.addAll(List.of(arguments));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        var output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), String.join(" ", command) + "\n" + output);
    }

    /**
     * Runs a CLI command at a terminal where the operator types the passphrase twice.
     */
    private Result run(String... arguments) {
        return CliHarness.runTyping(tmp.resolve(PROFILE), List.of(PASSPHRASE, PASSPHRASE), arguments);
    }

    /**
     * Runs a CLI command at a terminal where the operator types the given secrets in order.
     */
    private Result runTyping(List<String> typed, String... arguments) {
        return CliHarness.runTyping(tmp.resolve(PROFILE), typed, arguments);
    }

    /**
     * Builds a project metadata file with the project's identity and the given extra fields.
     */
    private String document(String fields) {
        return "{\"schemaVersion\":2,\"projectId\":\"" + location.projectId() + "\",\"createdAt\":\"" + location.createdAt() + "\"" + fields + "}";
    }

    /**
     * Returns the policy baseline state that policy show reports.
     */
    private String policyBaseline() {
        var shown = run("project", "policy", "show", "--project", project);
        return shown.stdout().stream().filter(line -> line.startsWith("POLICY_BASELINE=")).findFirst().orElseThrow().substring("POLICY_BASELINE=".length());
    }

    // endregion
}
