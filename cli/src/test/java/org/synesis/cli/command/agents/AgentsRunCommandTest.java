package org.synesis.cli.command.agents;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.ErrorShapeAssert;
import org.synesis.cli.daemon.ProjectRuntime;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.cli.terminal.ConsoleTerminal;
import org.synesis.cli.terminal.StatusRenderer;

import org.synesis.coordination.persistence.ReplicationSettings;

import org.synesis.link.onboarding.Onboarding;

import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.agent.run.AgentRunController;
import org.synesis.workspace.application.project.ProjectLocation;

import picocli.CommandLine;

/**
 * Verifies how an {@code --agent} specification names a provider and its model, and that agents start only once the
 * project's runtime, the process that holds its Link sessions, is running or known to be unneeded.
 */
final class AgentsRunCommandTest {

    // region Constants

    /**
     * The project-relative directory that holds the replication settings of the coordination store.
     */
    private static final String COORDINATION_DIRECTORY = ".synesis/coordination";

    /**
     * The project-relative file that marks the Codex provider as installed.
     */
    private static final String CODEX_METADATA = ".synesis/local/providers/codex.json";

    /**
     * The Link profile directory name, relative to the temporary directory.
     */
    private static final String PROFILE = "profile";

    // endregion

    // region Fields

    /**
     * The directory that holds the project and the profile.
     */
    @TempDir
    Path tmp;

    /**
     * The root of the initialized project.
     */
    private Path root;

    /**
     * The projects whose runtime the command asked for.
     */
    private final List<Path> ensured = new ArrayList<>();

    /**
     * What the command printed on standard output.
     */
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    /**
     * What the command printed on standard error.
     */
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    /**
     * The terminal that writes to the captured streams.
     */
    private final ConsoleTerminal terminal = new ConsoleTerminal(new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));

    // endregion

    // region Setup

    /**
     * Initializes a project before each test.
     */
    @BeforeEach
    void project() throws Exception {
        root = Files.createDirectories(tmp.resolve("project"));
        new ProjectApplicationService().init(root);
    }

    // endregion

    // region Tests

    /**
     * Proves that an agent specification is a provider with an optional model and effort, and that an empty model
     * leaves the default.
     */
    @Test
    void agentSpecificationNamesProviderThenOptionalModelAndEffort() {
        var bare = AgentsRunCommand.parseAgent("codex");
        assertEquals("codex", bare.provider());
        assertNull(bare.options().model());
        assertNull(bare.options().effort());

        var full = AgentsRunCommand.parseAgent("claude:sonnet:low");
        assertEquals("claude", full.provider());
        assertEquals("sonnet", full.options().model());
        assertEquals("low", full.options().effort());

        assertEquals("medium", AgentsRunCommand.parseAgent("codex::medium").options().effort(), "a model may be left to the provider default");
    }

    /**
     * Proves that an unknown provider, an empty or null specification, extra parts and an injected option are all
     * rejected.
     */
    @Test
    void malformedOrUnknownSpecificationsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> AgentsRunCommand.parseAgent("gemini"));
        assertThrows(IllegalArgumentException.class, () -> AgentsRunCommand.parseAgent(""));
        assertThrows(IllegalArgumentException.class, () -> AgentsRunCommand.parseAgent("claude:sonnet:low:extra"));
        assertThrows(IllegalArgumentException.class, () -> AgentsRunCommand.parseAgent("claude:sonnet --dangerously-skip-permissions"));
        assertThrows(IllegalArgumentException.class, () -> AgentsRunCommand.parseAgent(null));
    }

    /**
     * Proves that when a shared project's runtime cannot start, the run fails with PROJECT_RUNTIME_UNAVAILABLE after
     * asking for the runtime and starts no agent.
     */
    @Test
    void aSharedProjectWhoseRuntimeCannotStartStartsNoAgent() throws Exception {
        share();
        // Marks the provider installed, as `synesis provider install codex` records it, without its hooks
        var metadata = root.resolve(CODEX_METADATA);
        Files.createDirectories(metadata.getParent());
        Files.writeString(metadata, "{}");
        var cli = new CliRuntime(new Onboarding(tmp.resolve(PROFILE), new StatusRenderer(terminal)), terminal);

        var exit = new CommandLine(new AgentsRunCommand(cli, unavailable())).execute("--project", root.toString(), "--agent", "codex", "--prompt", "work");

        assertEquals(ExitCodes.LOCAL_CONFIGURATION, exit, output());
        assertEquals(List.of(root.toRealPath()), realPaths(), "the runtime is asked for before any agent");
        assertTrue(stderr().contains("ERROR=PROJECT_RUNTIME_UNAVAILABLE"), output());
        assertTrue(stderr().contains("REASON=daemon_not_ready"), output());
        assertFalse(stdout().stream().anyMatch(line -> line.startsWith("AGENT_LOG_DIRECTORY=")), "no agent was started: " + output());
    }

    /**
     * Proves that a shared project's runtime is started and reported ready before any agent.
     */
    @Test
    void theRuntimeIsStartedBeforeAgentsOfASharedProject() throws Exception {
        share();

        assertTrue(AgentsRunCommand.ensureRuntime(location(), ensured::add, terminal));

        assertEquals(List.of(root.toRealPath()), realPaths());
        assertEquals(List.of("PROJECT_RUNTIME=READY"), stdout(), output());
        assertEquals(List.of(), stderr(), output());
    }

    /**
     * Proves that a single-computer project whose runtime cannot start gets a warning on standard error and the run
     * goes on.
     */
    @Test
    void aSingleComputerProjectWhoseRuntimeCannotStartIsWarnedAndGoesOn() throws Exception {
        assertTrue(AgentsRunCommand.ensureRuntime(location(), unavailable(), terminal));

        assertEquals(List.of("PROJECT_RUNTIME=UNAVAILABLE", "PROJECT_RUNTIME_REASON=daemon_not_ready"), stderr(), output());
        assertEquals(List.of(), stdout(), output());
    }

    /**
     * Proves that a shared project whose runtime cannot start is refused with the reason.
     */
    @Test
    void aSharedProjectWhoseRuntimeCannotStartIsRefused() throws Exception {
        share();

        assertFalse(AgentsRunCommand.ensureRuntime(location(), unavailable(), terminal));

        assertEquals("ERROR=PROJECT_RUNTIME_UNAVAILABLE", stderr().getFirst(), output());
        assertTrue(stderr().contains("REASON=daemon_not_ready"), output());
    }

    /**
     * Proves that an unreadable replication role is treated as shared, so a runtime that cannot start refuses the run.
     */
    @Test
    void aRoleFileThatCannotBeReadCountsAsShared() throws Exception {
        var coordination = Files.createDirectories(root.resolve(COORDINATION_DIRECTORY));
        Files.writeString(coordination.resolve(ReplicationSettings.FILE), "role=unknown\n");

        assertFalse(AgentsRunCommand.ensureRuntime(location(), unavailable(), terminal), output());
    }

    /**
     * Proves that a missing, blank or empty-file task is refused as TASK_REQUIRED with the fix, with no runtime asked
     * for and nothing printed on standard output.
     */
    @Test
    void aRunWithoutATaskIsRefusedNamingTheFixAndStartsNoAgent() throws Exception {
        var emptyFile = Files.writeString(tmp.resolve("empty.txt"), "  \n");
        var cli = new CliRuntime(new Onboarding(tmp.resolve(PROFILE), new StatusRenderer(terminal)), terminal);
        for (List<String> task : List.of(List.<String>of(), List.of("--prompt", " "), List.of("--prompt-file", emptyFile.toString()))) {
            List<String> arguments = new ArrayList<>(List.of("--project", root.toString(), "--agent", "codex"));
            arguments.addAll(task);

            var exit = new CommandLine(new AgentsRunCommand(cli, unavailable())).execute(arguments.toArray(String[]::new));

            assertEquals(ExitCodes.USAGE, exit, output());
        }
        assertEquals(List.of("ERROR=TASK_REQUIRED", "MESSAGE=agents run needs a task", "FIX=pass --prompt \"<task>\" or --prompt-file <file>"), stderr().stream().distinct().toList(), output());
        assertEquals(List.of(), ensured, "no runtime was asked for, so no agent could start");
        assertEquals(List.of(), stdout(), "no agent log directory or run result was printed");
    }

    /**
     * Proves that a prompt together with a prompt file is refused as PROMPT_CONFLICT.
     */
    @Test
    void aPromptAndAPromptFileTogetherAreRefused() throws Exception {
        var cli = new CliRuntime(new Onboarding(tmp.resolve(PROFILE), new StatusRenderer(terminal)), terminal);

        var exit = new CommandLine(new AgentsRunCommand(cli, unavailable())).execute("--project", root.toString(), "--agent", "codex", "--prompt", "work", "--prompt-file", tmp.resolve("p.txt").toString());

        assertEquals(ExitCodes.USAGE, exit, output());
        ErrorShapeAssert.assertShaped(stderr(), "PROMPT_CONFLICT");
    }

    /**
     * Proves that an unknown provider, an invalid agent specification and a provider that is not installed are each
     * refused with their own code, message and fix.
     */
    @Test
    void everyOtherUsageRefusalNamesWhatWasTypedAndHowToFixIt() throws Exception {
        var cli = new CliRuntime(new Onboarding(tmp.resolve(PROFILE), new StatusRenderer(terminal)), terminal);

        assertEquals(ExitCodes.USAGE, new CommandLine(new AgentsRunCommand(cli, unavailable())).execute("--project", root.toString(), "--agent", "gemini", "--prompt", "work"), output());
        ErrorShapeAssert.assertShaped(stderr(), "UNKNOWN_PROVIDER");
        assertEquals("MESSAGE=unknown provider: gemini", stderr().get(1));
        err.reset();

        assertEquals(ExitCodes.USAGE, new CommandLine(new AgentsRunCommand(cli, unavailable())).execute("--project", root.toString(), "--agent", "claude:a:b:c", "--prompt", "work"), output());
        ErrorShapeAssert.assertShaped(stderr(), "AGENT_INVALID");
        err.reset();

        assertEquals(ExitCodes.USAGE, new CommandLine(new AgentsRunCommand(cli, unavailable())).execute("--project", root.toString(), "--agent", "codex", "--prompt", "work"), output());
        ErrorShapeAssert.assertShaped(stderr(), "PROVIDER_NOT_INSTALLED");
        assertEquals("FIX=run 'synesis provider install codex'", stderr().get(2));
        assertEquals(List.of(), ensured, "no agent could start");
    }

    /**
     * Proves that at a terminal the person is asked for the task once, the trimmed answer is echoed, and the run goes
     * on to the runtime.
     */
    @Test
    void aPersonAtATerminalIsAskedOnceForTheTaskAndSeesItBack() throws Exception {
        share();
        installedCodex();

        var exit = new CommandLine(new AgentsRunCommand(cliWithInput(true, "  fix the build  \n"), unavailable())).execute("--project", root.toString(), "--agent", "codex");

        assertEquals(ExitCodes.LOCAL_CONFIGURATION, exit, output());
        assertTrue(out.toString(StandardCharsets.UTF_8).startsWith("What should the agents work on? AGENT_TASK=fix the build"), output());
        assertEquals(List.of(root.toRealPath()), realPaths(), "the task was accepted, so the run went on to the runtime before any agent");
    }

    /**
     * Proves that an empty, blank or missing answer is refused as TASK_REQUIRED and asks for no runtime.
     */
    @Test
    void anEmptyAnswerOrNoAnswerIsTheSameRefusalAsNoTaskAndStartsNothing() throws Exception {
        installedCodex();
        for (String typed : List.of("\n", "   \n", "")) {
            err.reset();

            var exit = new CommandLine(new AgentsRunCommand(cliWithInput(true, typed), unavailable())).execute("--project", root.toString(), "--agent", "codex");

            assertEquals(ExitCodes.USAGE, exit, output());
            assertEquals("ERROR=TASK_REQUIRED", stderr().getFirst(), output());
        }
        assertEquals(List.of(), ensured, "no runtime was asked for, so no agent could start");
    }

    /**
     * Proves that a person is not asked for a task while another check, here the provider installation, would still
     * refuse, and nothing is read.
     */
    @Test
    void theQuestionIsNotAskedBeforeTheRestIsChecked() throws Exception {
        var typed = new java.io.ByteArrayInputStream("a task\n".getBytes(StandardCharsets.UTF_8));
        var cli = new CliRuntime(new Onboarding(tmp.resolve(PROFILE), new StatusRenderer(terminal)), new ConsoleTerminal(new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8), typed, true));

        var exit = new CommandLine(new AgentsRunCommand(cli, unavailable())).execute("--project", root.toString(), "--agent", "codex");

        assertEquals(ExitCodes.USAGE, exit, output());
        assertEquals("ERROR=PROVIDER_NOT_INSTALLED", stderr().getFirst(), output());
        assertFalse(out.toString(StandardCharsets.UTF_8).contains("What should"), "a person is not asked a question that cannot be answered yet: " + output());
        assertEquals("a task\n".length(), typed.available(), "nothing was read");
    }

    /**
     * Proves that without a terminal no question is printed, standard input is not read, and the missing task is
     * refused.
     */
    @Test
    void aScriptIsNeverAskedAndRefusesEvenWhenSomethingCouldBeRead() throws Exception {
        installedCodex();
        var typed = new java.io.ByteArrayInputStream("a task\n".getBytes(StandardCharsets.UTF_8));
        var cli = new CliRuntime(new Onboarding(tmp.resolve(PROFILE), new StatusRenderer(terminal)), new ConsoleTerminal(new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8), typed, false));

        var exit = new CommandLine(new AgentsRunCommand(cli, unavailable())).execute("--project", root.toString(), "--agent", "codex");

        assertEquals(ExitCodes.USAGE, exit, output());
        assertEquals("ERROR=TASK_REQUIRED", stderr().getFirst(), output());
        assertEquals(List.of(), stdout(), "no question was printed");
        assertEquals("a task\n".length(), typed.available(), "standard input was not read");
    }

    /**
     * Proves that a blank prompt that was given is refused as TASK_REQUIRED without asking at a terminal.
     */
    @Test
    void aBlankTaskThatWasGivenIsRefusedEvenAtATerminal() throws Exception {
        installedCodex();

        var exit = new CommandLine(new AgentsRunCommand(cliWithInput(true, "a task\n"), unavailable())).execute("--project", root.toString(), "--agent", "codex", "--prompt", " ");

        assertEquals(ExitCodes.USAGE, exit, output());
        assertEquals("ERROR=TASK_REQUIRED", stderr().getFirst(), output());
        assertFalse(out.toString(StandardCharsets.UTF_8).contains("What should"), output());
    }

    /**
     * Proves that waiting for a task together with a prompt or a prompt file is refused as WAIT_FOR_TASK_CONFLICT.
     */
    @Test
    void waitForTaskTakesNeitherAPromptNorAPromptFile() throws Exception {
        installedCodex();
        var cli = new CliRuntime(new Onboarding(tmp.resolve(PROFILE), new StatusRenderer(terminal)), terminal);

        assertEquals(ExitCodes.USAGE, new CommandLine(new AgentsRunCommand(cli, unavailable())).execute("--project", root.toString(), "--agent", "codex", "--wait-for-task", "--prompt", "work"), output());
        ErrorShapeAssert.assertShaped(stderr(), "WAIT_FOR_TASK_CONFLICT");
        err.reset();
        assertEquals(ExitCodes.USAGE, new CommandLine(new AgentsRunCommand(cli, unavailable())).execute("--project", root.toString(), "--agent", "codex", "--wait-for-task", "--prompt-file", tmp.resolve("p.txt").toString()),
                output());
        ErrorShapeAssert.assertShaped(stderr(), "WAIT_FOR_TASK_CONFLICT");
        assertEquals(List.of(), ensured, "no agent could start");
    }

    /**
     * Proves that waiting for a task registers the agent as ready, asks nothing, starts no process, and ends as
     * interrupted when stopped.
     */
    @Test
    void waitForTaskRegistersTheAgentsAsReadyAsksNothingAndStartsNoProcess() throws Exception {
        installedCodex();
        CliRuntime cli = cliWithInput(true, "an answer that must not be read\n");
        int[] exit = {Integer.MIN_VALUE};
        var run = new Thread(() -> exit[0] = new CommandLine(new AgentsRunCommand(cli, unavailable())).execute("--project", root.toString(), "--agent", "codex:gpt-6-luna:high", "--wait-for-task"));
        run.start();
        var until = System.currentTimeMillis() + 20_000;
        while (!out.toString(StandardCharsets.UTF_8).contains("AGENT_READY=codex#1") && System.currentTimeMillis() < until) {
            Thread.sleep(50);
        }
        run.interrupt();
        run.join(20_000);

        var printed = out.toString(StandardCharsets.UTF_8);
        assertTrue(printed.contains("AGENT_READY=codex#1"), output());
        assertTrue(printed.contains("HINT=give the agents their task with: synesis agents task"), output());
        assertFalse(printed.contains("What should"), "a person who asked to wait is not asked for a task");
        assertFalse(printed.contains("AGENT_STARTED"), "no process was started");
        assertEquals(ExitCodes.COMMAND_FAILED, exit[0], output());
        assertTrue(printed.contains("AGENT_RUN_WAITING=TASK_WANTED") || stderr().contains("ERROR=AGENT_RUN_INTERRUPTED"), output());
    }

    // endregion

    // region Helpers

    /**
     * Builds a runtime whose terminal reads the given text and is or is not interactive.
     */
    private CliRuntime cliWithInput(boolean interactive, String typed) {
        var person = new ConsoleTerminal(new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8),
                new java.io.ByteArrayInputStream(typed.getBytes(StandardCharsets.UTF_8)), interactive);
        return new CliRuntime(new Onboarding(tmp.resolve(PROFILE), new StatusRenderer(person)), person);
    }

    /**
     * Marks the Codex provider as installed, without its hooks.
     */
    private void installedCodex() throws IOException {
        var metadata = root.resolve(CODEX_METADATA);
        Files.createDirectories(metadata.getParent());
        Files.writeString(metadata, "{}");
    }

    /**
     * Gives the project a leader replication role, which makes it shared.
     */
    private void share() throws IOException {
        ReplicationSettings.leader(Set.of("member-node")).write(Files.createDirectories(root.resolve(COORDINATION_DIRECTORY)));
    }

    /**
     * Returns a runtime that records the project it was asked for and then fails to start.
     */
    private ProjectRuntime unavailable() {
        return project -> {
            ensured.add(project);
            throw new IOException("daemon_not_ready");
        };
    }

    /**
     * Locates the initialized project.
     */
    private ProjectLocation location() throws Exception {
        return new ProjectApplicationService().locate(root);
    }

    /**
     * Returns the real paths of the projects whose runtime was asked for.
     */
    private List<Path> realPaths() throws IOException {
        var real = new ArrayList<Path>();
        for (Path path : ensured) {
            real.add(path.toRealPath());
        }
        return real;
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

    /**
     * Returns both streams, for assertion messages.
     */
    private String output() {
        return "stdout=" + stdout() + " stderr=" + stderr();
    }

    // endregion
}
