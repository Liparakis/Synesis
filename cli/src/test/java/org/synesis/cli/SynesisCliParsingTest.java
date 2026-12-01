package org.synesis.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.RootCommand;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.cli.terminal.ConsoleTerminal;
import org.synesis.cli.terminal.StatusRenderer;
import org.synesis.link.onboarding.Onboarding;
import picocli.CommandLine;

/**
 * Verifies command parsing without mutating global console streams.
 */
final class SynesisCliParsingTest {

    // region Tests

    /**
     * Proves that the root help and the version option succeed and that the version matches the one the version command
     * reports.
     */
    @Test
    void rootAndVersionHelpSucceed() throws Exception {
        var invocation = invocation();
        assertEquals(0, SynesisCli.execute(new String[0], invocation.runtime()));
        assertTrue(invocation.stdout().contains("Usage: synesis"));

        var version = invocation();
        assertEquals(0, SynesisCli.execute(new String[]{"--version"}, version.runtime()));
        var metadata = invocation();
        assertEquals(0, SynesisCli.execute(new String[]{"version"}, metadata.runtime()));
        var buildVersion = metadata.stdout().lines().filter(line -> line.startsWith("SYNESIS_VERSION=")).findFirst().orElseThrow().substring("SYNESIS_VERSION=".length());
        assertTrue(version.stdout().contains("synesis " + buildVersion));
    }

    /**
     * Proves that the short help, however it is asked for, lists exactly the everyday commands and points to the full
     * help.
     */
    @Test
    void shortHelpListsExactlyTheEverydayCommands() throws Exception {
        for (String[] arguments : new String[][]{{}, {"--help"}, {"help"}}) {
            var invocation = invocation();
            assertEquals(0, SynesisCli.execute(arguments, invocation.runtime()), String.join(" ", arguments));
            var help = invocation.stdout();
            assertEquals(List.of("init", "status", "ui", "agents", "link", "doctor", "help"), commandsUnder(help, "Everyday commands"), help);
            assertEquals(SynesisCli.EVERYDAY_COMMANDS, commandsUnder(help, "Everyday commands"), help);
            assertTrue(help.contains("synesis help --all"), help);
            assertFalse(help.contains("Other commands:") || help.contains("Called by agents") || help.contains("Maintain a project:"), help);
        }
    }

    /**
     * Proves that the full help groups the commands and lists every command of the tree.
     */
    @Test
    void helpAllListsEveryCommandWithItsGroup() throws Exception {
        for (String[] arguments : new String[][]{{"help", "--all"}, {"--help", "--all"}}) {
            var invocation = invocation();
            assertEquals(0, SynesisCli.execute(arguments, invocation.runtime()), String.join(" ", arguments));
            var help = invocation.stdout();
            assertTrue(help.contains("Set up:") && help.contains("Coordinate work:") && help.contains("Called by agents and integrations:"), help);
            assertFalse(help.contains("Everyday commands:"), help);
            List<String> lines = help.lines().toList();
            List<String> listed = new java.util.ArrayList<>(lines.stream().filter(line -> line.startsWith("  ") && !line.startsWith("   ")).map(line -> line.strip().split("[\\s,]+")[0]).toList());
            listed.addAll(List.of(lines.get(lines.indexOf("Called by agents and integrations:") + 1).strip().split(",\\s*")));
            for (String command : SynesisCli.commandTree(invocation().runtime()).getSubcommands().keySet()) {
                assertTrue(listed.contains(command), "help --all does not list: " + command);
            }
        }
    }

    /**
     * Proves that every command in the tree answers its own help option.
     */
    @Test
    void everyCommandOfHelpAllStillRuns() throws Exception {
        var tree = SynesisCli.commandTree(invocation().runtime());
        for (String name : tree.getSubcommands().keySet().stream().filter(command -> !command.equals("help")).toList()) {
            var invocation = invocation();
            assertEquals(0, SynesisCli.execute(new String[]{name, "--help"}, invocation.runtime()), name);
            assertTrue(invocation.stdout().contains("synesis " + name), name);
        }
    }

    /**
     * Proves that the commands that link invite and link join replaced are unknown and are usage errors.
     */
    @Test
    void theCommandsThatLinkInviteAndJoinReplacedAreUnknown() throws Exception {
        var tree = SynesisCli.commandTree(invocation().runtime());
        for (String removed : new String[]{"host", "join", "sync"}) {
            assertFalse(tree.getSubcommands().containsKey(removed), removed);
            assertEquals(ExitCodes.USAGE, SynesisCli.execute(new String[]{removed}, invocation().runtime()), removed);
        }
        assertEquals(ExitCodes.USAGE, SynesisCli.execute(new String[]{"sync", "host"}, invocation().runtime()));
        assertEquals(ExitCodes.USAGE, SynesisCli.execute(new String[]{"sync", "join", "synesis://join/SLB3-x"}, invocation().runtime()));
        assertEquals(ExitCodes.USAGE, SynesisCli.execute(new String[]{"host", "--open-router-port"}, invocation().runtime()));
        assertEquals(ExitCodes.USAGE, SynesisCli.execute(new String[]{"join", "synesis://join/SLB3-x"}, invocation().runtime()));
        assertTrue(tree.getSubcommands().get("link").getSubcommands().keySet().containsAll(List.of("invite", "join")));
    }

    /**
     * Proves that a removed link command names its replacement in the usage error and an ordinary typo does not.
     */
    @Test
    void aRemovedLinkCommandNamesItsReplacementAndAnotherTypoDoesNot() throws Exception {
        for (String[] arguments : new String[][]{{"host"}, {"join", "synesis://join/SLB3-x"}, {"sync", "host"}}) {
            var invocation = invocation();
            assertEquals(ExitCodes.USAGE, SynesisCli.execute(arguments, invocation.runtime()));
            assertTrue(invocation.stderr().contains("use synesis link invite / link join"), invocation.stderr());
        }
        var other = invocation();
        assertEquals(ExitCodes.USAGE, SynesisCli.execute(new String[]{"banana"}, other.runtime()));
        assertFalse(other.stderr().contains("link invite"), other.stderr());
    }

    /**
     * Proves that the public coordination commands are listed in the full help and that the demo command is gone.
     */
    @Test
    void publicCoordinationSurfaceIsReachableFromRootHelp() throws Exception {
        var invocation = invocation();
        assertEquals(0, SynesisCli.execute(new String[]{"help", "--all"}, invocation.runtime()));
        var help = invocation.stdout();
        for (String command : new String[]{"coordination", "task", "ownership", "prediction", "speculation", "events", "supervisor", "integration"}) {
            assertTrue(help.contains(command), "missing command: " + command);
        }
        assertFalse(help.contains("coordination-demo"));
        assertEquals(2, SynesisCli.execute(new String[]{"coordination-demo"}, invocation().runtime()));
    }

    /**
     * Proves that link and conversations are listed under their own help groups and not under the other commands.
     */
    @Test
    void linkAndConversationsAreListedUnderTheirHelpGroups() throws Exception {
        var invocation = invocation();
        assertEquals(0, SynesisCli.execute(new String[]{"help", "--all"}, invocation.runtime()));
        assertTrue(commandsUnder(invocation.stdout(), "Work with another person").contains("link"), invocation.stdout());
        assertTrue(commandsUnder(invocation.stdout(), "Coordinate work").contains("conversations"), invocation.stdout());
        assertFalse(commandsUnder(invocation.stdout(), "Other commands").contains("link"), invocation.stdout());
        assertFalse(commandsUnder(invocation.stdout(), "Other commands").contains("conversations"), invocation.stdout());
    }

    /**
     * Proves that each operator subcommand answers its own help option.
     */
    @Test
    void operatorSubcommandsAreInstantiable() throws Exception {
        for (String subcommand : new String[]{"list", "recheck"}) {
            var invocation = invocation();
            assertEquals(0, SynesisCli.execute(new String[]{"operator", subcommand, "--help"}, invocation.runtime()), subcommand);
            assertTrue(invocation.stdout().contains("synesis operator " + subcommand), subcommand);
        }
    }

    /**
     * Proves that the trash command and each trash subcommand answer their own help option.
     */
    @Test
    void trashSubcommandsAreInstantiable() throws Exception {
        for (String subcommand : new String[]{"list", "restore", "empty"}) {
            var invocation = invocation();
            assertEquals(0, SynesisCli.execute(new String[]{"trash", subcommand, "--help"}, invocation.runtime()), subcommand);
            assertTrue(invocation.stdout().contains("synesis trash " + subcommand), subcommand);
        }
        var parent = invocation();
        assertEquals(0, SynesisCli.execute(new String[]{"trash", "--help"}, parent.runtime()));
        assertTrue(parent.stdout().contains("synesis trash"));
    }

    /**
     * Proves that emptying the trash without confirmation is refused before the project is opened.
     */
    @Test
    void emptyingTheTrashWithoutYesIsRefusedBeforeAnythingIsOpened() throws Exception {
        var invocation = invocation();
        var nowhere = invocation.profile().resolveSibling("no-such-project");

        var exit = SynesisCli.execute(new String[]{"trash", "empty", "--project", nowhere.toString(), "2f0b1c1e-6f6e-4b8c-9a55-0d8e7b6a1c11", "1"}, invocation.runtime());

        assertEquals(ExitCodes.COMMAND_FAILED, exit);
        assertTrue(invocation.stderr().contains("TRASH_NOT_EMPTIED=CONFIRMATION_REQUIRED"), invocation.stderr());
        assertFalse(Files.exists(nowhere));
    }

    /**
     * Proves that emptying the trash without a lane and an epoch is a usage error.
     */
    @Test
    void emptyingNeedsALaneAndAnEpoch() throws Exception {
        assertEquals(2, SynesisCli.execute(new String[]{"trash", "empty", "--yes"}, invocation().runtime()));
    }

    /**
     * Proves that the contract status command answers its own help option.
     */
    @Test
    void contractSubcommandsAreInstantiable() throws Exception {
        for (String subcommand : new String[]{"status"}) {
            var invocation = invocation();
            assertEquals(0, SynesisCli.execute(new String[]{"collaboration", "contract", subcommand, "--help"}, invocation.runtime()), subcommand);
            assertTrue(invocation.stdout().contains("synesis collaboration contract " + subcommand), subcommand);
        }
    }

    /**
     * Proves that an unknown command is a usage error.
     */
    @Test
    void malformedAndUnknownSyntaxReturnsUsageExit() throws Exception {
        assertEquals(2, SynesisCli.execute(new String[]{"unknown"}, invocation().runtime()));
    }

    /**
     * Proves that mcp and a global provider uninstall refuse a project option as a usage error.
     */
    @Test
    void mcpUsesConnectionProjectContextInsteadOfAProjectOption() throws Exception {
        assertEquals(2, SynesisCli.execute(new String[]{"mcp", "--project", "C:/fixture"}, invocation().runtime()));
        assertEquals(2, SynesisCli.execute(new String[]{"provider", "uninstall", "codex", "--global", "--project", "C:/fixture"}, invocation().runtime()));
    }

    /**
     * Proves that an unexpected failure of a command maps to the internal exit code and prints a redacted message.
     */
    @Test
    void unhandledCommandFailureUsesRedactedInternalExitMapping() throws Exception {
        var invocation = invocation();
        var command = new CommandLine(new RootCommand());
        command.addSubcommand("explode", new ExplodingCommand());
        SynesisCli.configureHandlers(command, invocation.runtime());

        assertEquals(ExitCodes.INTERNAL, command.execute("explode"));
        assertTrue(invocation.stdout().contains("FAILURE=INTERNAL"));
        assertTrue(invocation.stderr().contains("Unexpected internal failure."));
        assertFalse(invocation.stderr().contains("private failure detail"));
    }

    /**
     * Proves that a malformed URI argument is not echoed in the usage error.
     */
    @Test
    void malformedUriArgumentsAreNotEchoedInUsageErrors() throws Exception {
        var invocation = invocation();
        var privateUri = "synesis://answer/SLA3-private-value";

        var exit = SynesisCli.execute(new String[]{"open", "synesis://join/SLB3-valid", privateUri}, invocation.runtime());

        assertEquals(ExitCodes.USAGE, exit);
        assertFalse(invocation.stderr().contains(privateUri));
        assertTrue(invocation.stderr().contains("Usage error"));
    }

    /**
     * Proves that identity show prints the node identifier and creates the identity file in the profile.
     */
    @Test
    void identityShowUsesTheParsedCommand() throws Exception {
        var invocation = invocation();
        assertEquals(0, SynesisCli.execute(new String[]{"identity", "show"}, invocation.runtime()));
        assertTrue(invocation.stdout().contains("NODE_ID=sl1-"));
        assertTrue(Files.exists(invocation.profile().resolve("identity.bin")));
    }

    /**
     * Proves that the loopback socket directory is configured on Windows and an explicit value is never overwritten.
     */
    @Test
    void configuresWindowsLoopbackSocketDirectoryWithoutOverwritingExplicitValue() {
        var previous = System.getProperty("jdk.net.unixdomain.tmpdir");
        try {
            System.clearProperty("jdk.net.unixdomain.tmpdir");
            SynesisCli.configureWindowsLoopbackSocketDirectory();
            if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
                assertTrue(System.getProperty("jdk.net.unixdomain.tmpdir", "").endsWith("\\s") || System.getProperty("jdk.net.unixdomain.tmpdir", "").endsWith("/s"));
            }
            System.setProperty("jdk.net.unixdomain.tmpdir", "explicit-value");
            SynesisCli.configureWindowsLoopbackSocketDirectory();
            assertEquals("explicit-value", System.getProperty("jdk.net.unixdomain.tmpdir"));
        } finally {
            if (previous == null) {
                System.clearProperty("jdk.net.unixdomain.tmpdir");
            } else {
                System.setProperty("jdk.net.unixdomain.tmpdir", previous);
            }
        }
    }

    // endregion

    // region Helpers

    /**
     * Builds a runtime that writes to isolated buffers, with an onboarding profile in a new temporary directory.
     */
    private static Invocation invocation() throws Exception {
        var profile = Files.createTempDirectory("synesis-cli-parse").resolve("profile");
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var terminal = new ConsoleTerminal(stream(out), stream(err));
        var renderer = new StatusRenderer(terminal);
        return new Invocation(new CliRuntime(new Onboarding(profile, renderer), terminal), profile, out, err);
    }

    /**
     * Wraps a byte buffer in a UTF-8 print stream that flushes on every line.
     */
    private static PrintStream stream(ByteArrayOutputStream target) {
        return new PrintStream(target, true, StandardCharsets.UTF_8);
    }

    /**
     * Returns the command names listed under a heading of the help text.
     */
    private static List<String> commandsUnder(String help, String heading) {
        List<String> lines = help.lines().toList();
        var start = lines.indexOf(heading + ":");
        if (start < 0) {
            return List.of();
        }
        return lines.stream().skip(start + 1).takeWhile(line -> !line.isBlank()).filter(line -> !line.startsWith("   ")).map(line -> line.strip().split("\\s+")[0]).toList();
    }

    // endregion

    // region Types

    private record Invocation(CliRuntime runtime, Path profile, ByteArrayOutputStream out, ByteArrayOutputStream err) {

        /**
         * Returns what the command printed on standard output.
         */
        private String stdout() {
            return out.toString(StandardCharsets.UTF_8);
        }

        /**
         * Returns what the command printed on standard error.
         */
        private String stderr() {
            return err.toString(StandardCharsets.UTF_8);
        }
    }

    /**
     * A command that fails with a private detail that must never be printed.
     */
    @picocli.CommandLine.Command(name = "explode")
    private static final class ExplodingCommand implements Callable<Integer> {

        /**
         * Fails with a private detail.
         */
        @Override
        public Integer call() {
            throw new IllegalStateException("private failure detail");
        }
    }

    // endregion
}
