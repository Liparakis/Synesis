package org.synesis.cli.command.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.cli.terminal.ConsoleTerminal;
import org.synesis.cli.terminal.StatusRenderer;

import org.synesis.coordination.persistence.ReplicationSettings;

import org.synesis.link.onboarding.Onboarding;

import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.provider.ProviderApplicationService;
import org.synesis.workspace.doctor.DoctorService;
import org.synesis.workspace.doctor.NetworkProbe;
import org.synesis.workspace.lifecycle.cleanup.inventory.LifecyclePathVerifier;
import org.synesis.workspace.lifecycle.repair.RepairService;

import picocli.CommandLine;

/**
 * {@code synesis doctor} reports the environment, network and work groups and, with {@code --fix}, makes exactly the safe
 * repairs of {@link DoctorFixes} and nothing else (ADR-0103, decision 4).
 */
class DoctorFixTest {

    // region Constants

    /**
     * The project-relative directory that holds the replication settings of the coordination store.
     */
    private static final String COORDINATION_DIRECTORY = ".synesis/coordination";

    /**
     * The project-relative file that marks the Codex provider as installed.
     */
    private static final String CODEX_METADATA = ".synesis/local/providers/codex.json";

    // endregion

    // region Fields

    /**
     * The directory that holds the project and the home directory.
     */
    @TempDir
    Path tmp;

    /**
     * The root of the initialized project.
     */
    private Path root;

    /**
     * The user.home property before the test replaced it, restored afterwards.
     */
    private String previousHome;

    /**
     * The projects whose runtime the doctor started.
     */
    private final List<Path> started = new ArrayList<>();

    /**
     * What the command printed on standard output.
     */
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    /**
     * What the command printed on standard error.
     */
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    /**
     * Whether the network probe reports the project's runtime as running.
     */
    private boolean runtimeRuns;

    /**
     * What the network probe reports about the firewall rule.
     */
    private Optional<NetworkProbe.Firewall> firewall = Optional.empty();

    // endregion

    // region Setup

    /**
     * Points user.home at a temporary directory and initializes a project before each test.
     */
    @BeforeEach
    void project() throws Exception {
        previousHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(tmp.resolve("home")).toString());
        root = Files.createDirectories(tmp.resolve("project"));
        new ProjectApplicationService().init(root);
    }

    /**
     * Restores the user.home property.
     */
    @AfterEach
    void restoreHome() {
        if (previousHome == null) {
            System.clearProperty("user.home");
        } else {
            System.setProperty("user.home", previousHome);
        }
    }

    // endregion

    // region Helpers

    /**
     * Runs the doctor command for the project with the given options against a fake network probe and returns its exit
     * code.
     */
    private int doctor(String... options) {
        var terminal = new ConsoleTerminal(new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        var cli = new CliRuntime(new Onboarding(tmp.resolve("profile"), new StatusRenderer(terminal)), terminal);
        var probe = new NetworkProbe() {
            /**
             * Reports the configured state of the runtime.
             */
            @Override
            public Optional<Boolean> runtimeRunning(Path projectRoot) {
                return Optional.of(runtimeRuns);
            }

            /**
             * Reports the configured state of the firewall rule.
             */
            @Override
            public Optional<Firewall> firewall() {
                return firewall;
            }
        };
        List<String> arguments = new ArrayList<>(List.of("--project", root.toString()));
        arguments.addAll(List.of(options));
        return new CommandLine(new DoctorCommand(cli, new DoctorService(probe), new RepairService(), project -> started.add(project))).execute(arguments.toArray(String[]::new));
    }

    /**
     * Gives the project a leader replication role, which makes it shared.
     */
    private void share() throws IOException {
        ReplicationSettings.leader(Set.of("member-node")).write(Files.createDirectories(root.resolve(COORDINATION_DIRECTORY)));
    }

    /**
     * Writes a cleanup lock that names a process that no longer exists and returns its path.
     */
    private Path staleLock() throws IOException {
        var admin = Files.createDirectories(LifecyclePathVerifier.resolveWorkspaceRoot(root).resolve("admin"));
        return Files.writeString(admin.resolve("cleanup-execution.lock"), "{ \"pid\": 9999999 }");
    }

    /**
     * Marks the Codex provider as installed with an empty record, so its managed files are stale.
     */
    private void connectBrokenCodex() throws IOException {
        var metadata = root.resolve(CODEX_METADATA);
        Files.createDirectories(metadata.getParent());
        Files.writeString(metadata, "{}");
    }

    /**
     * Returns the lines printed on standard output.
     */
    private List<String> stdout() {
        return out.toString(StandardCharsets.UTF_8).lines().toList();
    }

    /**
     * Returns the lines printed on standard error.
     */
    private List<String> stderr() {
        return err.toString(StandardCharsets.UTF_8).lines().toList();
    }

    // endregion

    // region Tests

    /**
     * Proves that without the fix option the doctor changes nothing, even with a stale lock and a stopped runtime of a
     * shared project.
     */
    @Test
    void withoutFixDoctorOnlyReadsEvenWhenRepairsAreDue() throws Exception {
        share();
        var lock = staleLock();

        assertEquals(ExitCodes.OK, doctor());

        assertTrue(Files.exists(lock), "the stale lock is still there");
        assertEquals(List.of(), started, "no runtime was started");
        assertTrue(stdout().contains("MUTATIONS_PERFORMED=0"), stdout().toString());
        assertTrue(stdout().contains("NETWORK_FINDING_1=project_runtime_not_running"), stdout().toString());
        assertTrue(stdout().stream().noneMatch(line -> line.startsWith("FIX_APPLIED=") || line.startsWith("FIXES_")), stdout().toString());
    }

    /**
     * Proves that the fix option removes a stale lock, asks for the runtime of a shared project once, and reports both
     * repairs and the mutation count.
     */
    @Test
    void fixClearsAStaleSynesisLockAndStartsTheRuntimeOfASharedProjectAndSaysSo() throws Exception {
        share();
        var lock = staleLock();

        assertEquals(ExitCodes.OK, doctor("--fix"));

        assertFalse(Files.exists(lock), "a lock whose process is gone was removed");
        assertEquals(List.of(root.toRealPath()), started.stream().map(path -> {
            try {
                return path.toRealPath();
            } catch (IOException failure) {
                throw new IllegalStateException(failure);
            }
        }).toList(), "the runtime was asked for once");
        var lines = stdout();
        assertTrue(lines.contains("FIXES_APPLIED=2"), lines.toString());
        assertTrue(lines.contains("FIX_APPLIED=administrative_state COMPLETED=1"), lines.toString());
        assertTrue(lines.contains("FIX_APPLIED=project_runtime_not_running"), lines.toString());
        assertTrue(lines.contains("FIXES_SKIPPED=0"), lines.toString());
        assertTrue(lines.contains("MUTATIONS_PERFORMED=2"), "the report after the repairs says how many changed something: " + lines);
    }

    /**
     * Proves that the fix option on a healthy project applies and skips nothing.
     */
    @Test
    void fixWithNothingToRepairChangesNothing() {
        assertEquals(ExitCodes.OK, doctor("--fix"));

        var lines = stdout();
        assertTrue(lines.contains("FIXES_APPLIED=0"), lines.toString());
        assertTrue(lines.contains("FIXES_SKIPPED=0"), lines.toString());
        assertTrue(lines.contains("MUTATIONS_PERFORMED=0"), lines.toString());
        assertEquals(List.of(), started);
    }

    /**
     * Proves that the fix option leaves a user's file and the firewall alone, and still reports the firewall finding
     * with its fix.
     */
    @Test
    void fixNeverTouchesAUsersFileTheFirewallOrAnOperatorRequestAndPrintsTheirFixInstead() throws Exception {
        share();
        runtimeRuns = true;
        firewall = Optional.of(NetworkProbe.Firewall.MISSING);
        var notes = Files.writeString(root.resolve("notes.txt"), "mine\n");

        assertEquals(ExitCodes.OK, doctor("--fix"));

        assertEquals("mine\n", Files.readString(notes));
        assertEquals(List.of(), started, "the runtime already runs");
        var lines = stdout();
        assertTrue(lines.contains("FIXES_APPLIED=0"), lines.toString());
        assertTrue(lines.contains("NETWORK_FINDING_1=link_firewall_missing"), "still reported after --fix: " + lines);
        assertTrue(lines.stream().anyMatch(line -> line.startsWith("NETWORK_FINDING_1_FIX=run the Synesis installer again")), lines.toString());
    }

    /**
     * Proves that a provider whose files cannot be rewritten for want of a launcher is reported as a skipped fix with
     * its reason, and the finding stays.
     */
    @Test
    void fixThatCannotReinstallAnAgentSaysWhyAndRemainsASkip() throws Exception {
        Assumptions.assumeFalse(Files.isRegularFile(new ProviderApplicationService().launcherPath()), "a Synesis launcher is installed or on the PATH");
        connectBrokenCodex();

        assertEquals(ExitCodes.OK, doctor("--fix"));

        var lines = stdout();
        assertTrue(lines.contains("FIXES_APPLIED=0"), lines.toString());
        assertTrue(lines.contains("FIX_SKIPPED=provider_files_stale PROVIDER=codex REASON=LAUNCHER_MISSING"), lines.toString());
        assertTrue(lines.stream().anyMatch(line -> line.startsWith("ENVIRONMENT_FINDING_") && line.endsWith("_FIX=run 'synesis doctor --fix', which writes codex's managed files again like 'synesis provider install codex'")),
                "the finding that --fix could not clear is still reported with its fix: " + lines);
    }

    /**
     * Proves that with the JSON option standard output stays one document while the repairs are told on standard error.
     */
    @Test
    void fixWithJsonKeepsStandardOutputOneDocumentAndTellsTheRepairsOnStandardError() throws Exception {
        share();
        staleLock();

        assertEquals(ExitCodes.OK, doctor("--fix", "--json"));

        assertEquals(1, stdout().size(), stdout().toString());
        assertTrue(stdout().getFirst().startsWith("{") && stdout().getFirst().contains("\"mutationsPerformed\":2"), stdout().toString());
        assertTrue(stderr().contains("FIX_APPLIED=project_runtime_not_running"), stderr().toString());
    }

    // endregion
}
