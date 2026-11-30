package org.synesis.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.agents.AgentsCommand;
import org.synesis.cli.command.agents.AgentsLogCommand;
import org.synesis.cli.command.agents.AgentsTaskCommand;
import org.synesis.cli.command.agents.AgentsRunCommand;
import org.synesis.cli.command.ConstraintCommand;
import org.synesis.cli.command.ConstraintCreateCommand;
import org.synesis.cli.command.DaemonCommand;
import org.synesis.cli.command.HelpCommand;
import org.synesis.cli.command.McpCommand;
import org.synesis.cli.command.OpenCommand;
import org.synesis.cli.command.RootCommand;
import org.synesis.cli.command.VersionCommand;
import org.synesis.cli.command.collaboration.CollaborationAcknowledgeCommand;
import org.synesis.cli.command.collaboration.CollaborationAnnounceCommand;
import org.synesis.cli.command.collaboration.CollaborationCommand;
import org.synesis.cli.command.collaboration.CollaborationContractCommand;
import org.synesis.cli.command.collaboration.CollaborationContractStatusCommand;
import org.synesis.cli.command.collaboration.CollaborationHandoffCommand;
import org.synesis.cli.command.collaboration.CollaborationReadinessCommand;
import org.synesis.cli.command.collaboration.CollaborationReleaseCommand;
import org.synesis.cli.command.collaboration.CollaborationRequestCommand;
import org.synesis.cli.command.collaboration.CollaborationRespondCommand;
import org.synesis.cli.command.collaboration.CollaborationStatusCommand;
import org.synesis.cli.command.conversation.ConversationsCommand;
import org.synesis.cli.command.coordination.CoordinationOperatorCommand;
import org.synesis.cli.command.coordination.CoordinationServeCommand;
import org.synesis.cli.command.coordination.CoordinationStatusCommand;
import org.synesis.cli.command.coordination.EventsCommand;
import org.synesis.cli.command.coordination.EventsFollowCommand;
import org.synesis.cli.command.coordination.UiCommand;
import org.synesis.cli.command.hook.HookClaudeCodeCommand;
import org.synesis.cli.command.hook.HookCodexCommand;
import org.synesis.cli.command.hook.HookCommand;
import org.synesis.cli.command.identity.IdentityCommand;
import org.synesis.cli.command.identity.IdentityShowCommand;
import org.synesis.cli.command.lifecycle.CleanupCommand;
import org.synesis.cli.command.lifecycle.DoctorCommand;
import org.synesis.cli.command.lifecycle.IntegrationCommand;
import org.synesis.cli.command.lifecycle.IntegrationGateCommand;
import org.synesis.cli.command.lifecycle.MigrateCommand;
import org.synesis.cli.command.lifecycle.ReconcileCommand;
import org.synesis.cli.command.lifecycle.RepairCommand;
import org.synesis.cli.command.lifecycle.SupervisorCommand;
import org.synesis.cli.command.lifecycle.SupervisorRunCommand;
import org.synesis.cli.command.lifecycle.SupervisorStatusCommand;
import org.synesis.cli.command.ownership.OwnershipClaimCommand;
import org.synesis.cli.command.ownership.OwnershipCommand;
import org.synesis.cli.command.ownership.OwnershipReleaseCommand;
import org.synesis.cli.command.ownership.OwnershipShowCommand;
import org.synesis.cli.command.prediction.PredictionCommand;
import org.synesis.cli.command.prediction.PredictionCreateCommand;
import org.synesis.cli.command.prediction.PredictionListCommand;
import org.synesis.cli.command.prediction.PredictionPublishCommand;
import org.synesis.cli.command.prediction.PredictionRespondCommand;
import org.synesis.cli.command.prediction.PredictionShowCommand;
import org.synesis.cli.command.project.InitCommand;
import org.synesis.cli.command.link.LinkAcceptCommand;
import org.synesis.cli.command.link.LinkAnswerCommand;
import org.synesis.cli.command.link.LinkDeclineCommand;
import org.synesis.cli.command.link.LinkRequestsCommand;
import org.synesis.cli.command.link.LinkCommand;
import org.synesis.cli.command.log.LogCommand;
import org.synesis.cli.command.log.LogDumpCommand;
import org.synesis.cli.command.operator.OperatorCloseCommand;
import org.synesis.cli.command.operator.OperatorCommand;
import org.synesis.cli.command.operator.OperatorListCommand;
import org.synesis.cli.command.operator.OperatorRecheckCommand;
import org.synesis.cli.command.link.LinkInviteCommand;
import org.synesis.cli.command.link.LinkJoinCommand;
import org.synesis.cli.command.project.ProjectAddMemberCommand;
import org.synesis.cli.command.project.ProjectCommand;
import org.synesis.cli.command.project.ProjectFollowCommand;
import org.synesis.cli.command.project.ProjectRemoveMemberCommand;
import org.synesis.cli.command.project.ProjectRecoverCommand;
import org.synesis.cli.command.project.ProjectJoinPolicyCommand;
import org.synesis.cli.command.project.ProjectShareCommand;
import org.synesis.cli.command.project.ProjectCreateCommand;
import org.synesis.cli.command.project.ProjectValidationClearCommand;
import org.synesis.cli.command.project.ProjectValidationCommand;
import org.synesis.cli.command.project.ProjectValidationSetCommand;
import org.synesis.cli.command.project.ProjectPolicyAdoptCommand;
import org.synesis.cli.command.project.ProjectPolicyRestoreKeyCommand;
import org.synesis.cli.command.project.ProjectPolicyCommand;
import org.synesis.cli.command.project.ProjectPolicyShowCommand;
import org.synesis.cli.command.project.ProjectReviewCommand;
import org.synesis.cli.command.project.ProjectReviewSetCommand;
import org.synesis.cli.command.project.ProjectReviewShowCommand;
import org.synesis.cli.command.project.ProjectSandboxCommand;
import org.synesis.cli.command.project.ProjectValidationShowCommand;
import org.synesis.cli.command.provider.ProviderCommand;
import org.synesis.cli.command.provider.ProviderInstallCommand;
import org.synesis.cli.command.provider.ProviderListCommand;
import org.synesis.cli.command.provider.ProviderMigrateCommand;
import org.synesis.cli.command.provider.ProviderStatusCommand;
import org.synesis.cli.command.provider.ProviderUninstallCommand;
import org.synesis.cli.command.speculation.SpeculationCommand;
import org.synesis.cli.command.speculation.SpeculationInvalidateCommand;
import org.synesis.cli.command.speculation.SpeculationPrepareCommand;
import org.synesis.cli.command.speculation.SpeculationRetireCommand;
import org.synesis.cli.command.speculation.SpeculationValidateCommand;
import org.synesis.cli.command.status.StatusCommand;
import org.synesis.cli.command.task.TaskClaimCommand;
import org.synesis.cli.command.task.TaskCommand;
import org.synesis.cli.command.task.TaskCreateCommand;
import org.synesis.cli.command.task.TaskShowCommand;
import org.synesis.cli.command.trash.TrashCommand;
import org.synesis.cli.command.workspace.CheckActionCommand;
import org.synesis.cli.command.workspace.WorkspaceCommand;
import org.synesis.cli.command.workspace.WorkspaceMutateCommand;
import org.synesis.cli.command.workspace.WorkspaceVerifyCommand;
import org.synesis.cli.daemon.CliChildJvm;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.cli.exit.FailureMapper;
import org.synesis.cli.terminal.ConsoleTerminal;
import org.synesis.cli.terminal.HumanTerminal;
import org.synesis.cli.terminal.Terminal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import picocli.CommandLine;

/**
 * Executable Picocli wiring for the standalone Synesis CLI.
 *
 * <p>{@link #commandTree} is the one list of commands, so the help, the generated command reference and what runs
 * cannot disagree. A usage error prints one stable line for a script, or the parser's own explanation for a person; any
 * other failure is mapped to the internal exit code, never a stack trace.</p>
 */
public final class SynesisCli {

    // region Constants

    /**
     * The commands the default help shows: what a person uses without learning the rest.
     */
    static final List<String> EVERYDAY_COMMANDS = List.of("init", "status", "ui", "agents", "link", "doctor", "help");

    /**
     * The headings of {@code help --all}, each with its commands in the order shown.
     */
    private static final Map<String, List<String>> COMMAND_GROUPS = commandGroups();

    /**
     * The commands only agents and integrations call, named on one line of {@code help --all}.
     */
    private static final List<String> PLUMBING_COMMANDS = List.of("check-action", "daemon", "hook", "integration", "mcp", "open", "prediction", "speculation", "supervisor", "workspace");

    /**
     * The root commands that {@code link invite} and {@code link join} replaced, which older documents still name.
     */
    private static final Set<String> REMOVED_LINK_COMMANDS = Set.of("host", "join", "sync");

    /**
     * The system property that names the folder for loopback Unix-domain sockets.
     */
    private static final String LOOPBACK_SOCKET_DIRECTORY = "jdk.net.unixdomain.tmpdir";

    // endregion

    // region Constructors

    /**
     * Not instantiable.
     */
    private SynesisCli() {
    }

    // endregion

    // region Public methods

    /**
     * Runs the process entry point and exits with the command result.
     *
     * @param arguments process arguments
     */
    public static void main(String[] arguments) {
        configureWindowsLoopbackSocketDirectory();
        var console = System.console();
        var attached = console != null && console.isTerminal();
        var human = HumanTerminal.selected(List.of(arguments), attached, System.getenv(HumanTerminal.OUTPUT_VARIABLE));
        // A prompt is only for a person at a terminal who did not ask for the machine form
        Terminal terminal = new ConsoleTerminal(System.out, System.err, System.in, attached && human);
        if (human) {
            terminal = new HumanTerminal(terminal, HumanTerminal.colorSupported(System.getenv()));
        }

        System.exit(execute(arguments, CliRuntime.defaults(terminal)));
    }

    /**
     * Executes one invocation with an injectable runtime.
     *
     * @param arguments command-line arguments
     * @param runtime   manually composed runtime
     * @return stable process exit code
     */
    public static int execute(String[] arguments, CliRuntime runtime) {
        CommandLine command = commandTree(runtime);
        try {
            return command.execute(arguments);
        } catch (RuntimeException failure) {
            return FailureMapper.internal(runtime.terminal());
        }
    }

    // endregion

    // region Command tree

    /**
     * Builds every command of the CLI. It is the one list of commands, so the help and the generated command reference
     * cannot disagree with what runs.
     *
     * @param runtime manually composed runtime
     * @return the root command with its subcommands and handlers
     */
    static CommandLine commandTree(CliRuntime runtime) {
        var command = new CommandLine(new RootCommand());
        command.addSubcommand("identity", group(new IdentityCommand()).addSubcommand("show", new IdentityShowCommand(runtime)));
        command.addSubcommand("doctor", new DoctorCommand(runtime));
        command.addSubcommand("daemon", new DaemonCommand());
        command.addSubcommand("open", new OpenCommand(runtime));
        command.addSubcommand("migrate", new MigrateCommand(runtime));
        command.addSubcommand("cleanup", new CleanupCommand(runtime));
        command.addSubcommand("reconcile", new ReconcileCommand(runtime));
        command.addSubcommand("repair", new RepairCommand(runtime));
        command.addSubcommand("provider", group(new ProviderCommand())
                .addSubcommand("list", new ProviderListCommand(runtime))
                .addSubcommand("install", new ProviderInstallCommand(runtime))
                .addSubcommand("status", new ProviderStatusCommand(runtime))
                .addSubcommand("uninstall", new ProviderUninstallCommand(runtime))
                .addSubcommand("migrate", new ProviderMigrateCommand(runtime)));
        command.addSubcommand("workspace", group(new WorkspaceCommand()).addSubcommand("verify", new WorkspaceVerifyCommand(runtime)).addSubcommand("mutate", new WorkspaceMutateCommand(runtime)));
        command.addSubcommand("mcp", new McpCommand(runtime));
        command.addSubcommand("help", new HelpCommand());
        command.addSubcommand("version", new VersionCommand(runtime));
        command.addSubcommand("init", new InitCommand(runtime));
        command.addSubcommand("project", group(new ProjectCommand())
                .addSubcommand("create", new ProjectCreateCommand(runtime))
                .addSubcommand("share", new ProjectShareCommand(runtime))
                .addSubcommand("add-member", new ProjectAddMemberCommand(runtime))
                .addSubcommand("remove-member", new ProjectRemoveMemberCommand(runtime))
                .addSubcommand("recover", new ProjectRecoverCommand(runtime))
                .addSubcommand("join-policy", new ProjectJoinPolicyCommand(runtime))
                .addSubcommand("follow", new ProjectFollowCommand(runtime))
                .addSubcommand("validation", group(new ProjectValidationCommand())
                        .addSubcommand("set", new ProjectValidationSetCommand(runtime))
                        .addSubcommand("show", new ProjectValidationShowCommand(runtime))
                        .addSubcommand("clear", new ProjectValidationClearCommand(runtime)))
                .addSubcommand("review", group(new ProjectReviewCommand())
                        .addSubcommand("set", new ProjectReviewSetCommand(runtime))
                        .addSubcommand("show", new ProjectReviewShowCommand(runtime)))
                .addSubcommand("sandbox", new ProjectSandboxCommand(runtime))
                .addSubcommand("policy", group(new ProjectPolicyCommand())
                        .addSubcommand("show", new ProjectPolicyShowCommand(runtime))
                        .addSubcommand("adopt", new ProjectPolicyAdoptCommand(runtime))
                        .addSubcommand("restore-key", new ProjectPolicyRestoreKeyCommand(runtime))));
        command.addSubcommand("link", group(new LinkCommand())
                .addSubcommand("invite", new LinkInviteCommand(runtime))
                .addSubcommand("join", new LinkJoinCommand(runtime))
                .addSubcommand("answer", new LinkAnswerCommand(runtime))
                .addSubcommand("requests", new LinkRequestsCommand(runtime))
                .addSubcommand("accept", new LinkAcceptCommand(runtime))
                .addSubcommand("decline", new LinkDeclineCommand(runtime)));
        command.addSubcommand("constraint", group(new ConstraintCommand()).addSubcommand("create", new ConstraintCreateCommand(runtime)));
        command.addSubcommand("collaboration", group(new CollaborationCommand())
                .addSubcommand("announce", new CollaborationAnnounceCommand(runtime))
                .addSubcommand("acknowledge", new CollaborationAcknowledgeCommand(runtime))
                .addSubcommand("status", new CollaborationStatusCommand(runtime))
                .addSubcommand("release", new CollaborationReleaseCommand(runtime))
                .addSubcommand("request", new CollaborationRequestCommand(runtime))
                .addSubcommand("respond", new CollaborationRespondCommand(runtime))
                .addSubcommand("handoff", new CollaborationHandoffCommand(runtime))
                .addSubcommand("contract", group(new CollaborationContractCommand(runtime)).addSubcommand("status", new CollaborationContractStatusCommand(runtime)))
                .addSubcommand("readiness", new CollaborationReadinessCommand(runtime)));
        command.addSubcommand("check-action", new CheckActionCommand(runtime));
        command.addSubcommand("coordination", group(new CoordinationOperatorCommand())
                .addSubcommand("serve", new CoordinationServeCommand(runtime))
                .addSubcommand("status", new CoordinationStatusCommand(runtime)));
        command.addSubcommand("ui", new UiCommand(runtime));
        command.addSubcommand("task", group(new TaskCommand())
                .addSubcommand("create", new TaskCreateCommand(runtime))
                .addSubcommand("claim", new TaskClaimCommand(runtime))
                .addSubcommand("show", new TaskShowCommand(runtime)));
        command.addSubcommand("ownership", group(new OwnershipCommand())
                .addSubcommand("claim", new OwnershipClaimCommand(runtime))
                .addSubcommand("show", new OwnershipShowCommand(runtime))
                .addSubcommand("release", new OwnershipReleaseCommand(runtime)));
        command.addSubcommand("supervisor", group(new SupervisorCommand())
                .addSubcommand("run", new SupervisorRunCommand(runtime))
                .addSubcommand("status", new SupervisorStatusCommand(runtime)));
        command.addSubcommand("log", group(new LogCommand()).addSubcommand("dump", new LogDumpCommand(runtime)));
        command.addSubcommand("events", group(new EventsCommand()).addSubcommand("follow", new EventsFollowCommand(runtime)));
        command.addSubcommand("prediction", group(new PredictionCommand())
                .addSubcommand("create", new PredictionCreateCommand(runtime))
                .addSubcommand("show", new PredictionShowCommand(runtime))
                .addSubcommand("list", new PredictionListCommand(runtime))
                .addSubcommand("respond", new PredictionRespondCommand(runtime))
                .addSubcommand("publish", new PredictionPublishCommand(runtime)));
        command.addSubcommand("speculation", group(new SpeculationCommand())
                .addSubcommand("prepare", new SpeculationPrepareCommand(runtime))
                .addSubcommand("validate", new SpeculationValidateCommand(runtime))
                .addSubcommand("retire", new SpeculationRetireCommand(runtime))
                .addSubcommand("invalidate", new SpeculationInvalidateCommand(runtime)));
        command.addSubcommand("integration", group(new IntegrationCommand()).addSubcommand("gate", new IntegrationGateCommand(runtime)));
        command.addSubcommand("agents", group(new AgentsCommand())
                .addSubcommand("run", new AgentsRunCommand(runtime))
                .addSubcommand("log", new AgentsLogCommand(runtime))
                .addSubcommand("task", new AgentsTaskCommand(runtime)));
        command.addSubcommand("status", new StatusCommand(runtime));
        command.addSubcommand("operator", group(new OperatorCommand())
                .addSubcommand("list", new OperatorListCommand(runtime))
                .addSubcommand("recheck", new OperatorRecheckCommand(runtime))
                .addSubcommand("close", new OperatorCloseCommand(runtime)));
        command.addSubcommand("trash", group(new TrashCommand())
                .addSubcommand("list", new TrashCommand.List(runtime))
                .addSubcommand("restore", new TrashCommand.Restore(runtime))
                .addSubcommand("empty", new TrashCommand.Empty(runtime)));
        command.addSubcommand("conversations", new ConversationsCommand(runtime));
        command.addSubcommand("hook", group(new HookCommand())
                .addSubcommand("claude", new HookClaudeCodeCommand(runtime))
                .addSubcommand("codex", new HookCodexCommand(runtime)));
        groupRootCommands(command);
        configureHandlers(command, runtime);
        return command;
    }

    /**
     * Shows the everyday commands by default and every command, grouped, when {@code --all} was asked for (ADR-0103,
     * decision 5). Both are views of the one command tree: a command missing from {@link #EVERYDAY_COMMANDS} is still
     * reachable and still listed by {@code help --all}.
     */
    static void groupRootCommands(CommandLine command) {
        command.getHelpSectionMap().put(CommandLine.Model.UsageMessageSpec.SECTION_KEY_COMMAND_LIST_HEADING, _ -> "");
        command.getHelpSectionMap().put(CommandLine.Model.UsageMessageSpec.SECTION_KEY_COMMAND_LIST,
                help -> ((RootCommand) command.getCommand()).listsEveryCommand() ? everyCommand(help) : everydayCommands(help));
    }

    /**
     * Lists the everyday commands and says how to see the rest.
     */
    private static String everydayCommands(CommandLine.Help help) {
        Map<String, CommandLine.Help> members = new LinkedHashMap<>();
        EVERYDAY_COMMANDS.forEach(name -> members.put(name, help.subcommands().get(name)));
        return String.format("%nEveryday commands:%n") + help.commandList(members)
                + String.format("%nSynesis has more commands. 'synesis help --all' lists every one, grouped.%n");
    }

    /**
     * Lists root commands by what a person is trying to do instead of in registration order.
     *
     * <p>Commands that only agents and integrations call are named on one line so they stay
     * discoverable without crowding the others. A command missing from every group is still
     * listed, so registering a new command can never hide it from help.</p>
     */
    private static String everyCommand(CommandLine.Help help) {
        Map<String, CommandLine.Help> remaining = new LinkedHashMap<>(help.subcommands());
        StringBuilder text = new StringBuilder();
        COMMAND_GROUPS.forEach((heading, names) -> {
            Map<String, CommandLine.Help> members = new LinkedHashMap<>();
            names.forEach(name -> {
                CommandLine.Help member = remaining.remove(name);
                if (member != null) {
                    members.put(name, member);
                }
            });
            if (!members.isEmpty()) {
                text.append(String.format("%n%s:%n", heading)).append(help.commandList(members));
            }
        });
        List<String> plumbing = PLUMBING_COMMANDS.stream().filter(name -> remaining.remove(name) != null).toList();
        if (!remaining.isEmpty()) {
            text.append(String.format("%nOther commands:%n")).append(help.commandList(remaining));
        }
        if (!plumbing.isEmpty()) {
            text.append(String.format("%nCalled by agents and integrations:%n  %s%n", String.join(", ", plumbing)));
        }
        return text.toString();
    }

    /**
     * Sends every command's output to the terminal and installs the usage and failure handlers, on the whole tree.
     *
     * @param command the root of the tree, or of a subtree
     * @param runtime the runtime whose terminal receives the output
     */
    static void configureHandlers(CommandLine command, CliRuntime runtime) {
        command.setOut(runtime.terminal().out());
        command.setErr(runtime.terminal().err());
        command.setParameterExceptionHandler((exception, _) -> {
            CommandLine failed = exception.getCommandLine();
            // Someone following an older document still types the commands that `link invite` / `link join` replaced
            boolean removedLinkCommand = exception instanceof CommandLine.UnmatchedArgumentException unmatched
                    && failed.getParent() == null && !unmatched.getUnmatched().isEmpty() && REMOVED_LINK_COMMANDS.contains(unmatched.getUnmatched().getFirst());
            if (removedLinkCommand) {
                runtime.terminal().stderr("This command was replaced: use synesis link invite / link join");
            }

            if (runtime.terminal() instanceof HumanTerminal) {
                // A person can act on the parser's own explanation and near-miss suggestions; the machine contract stays one stable line
                runtime.terminal().stderr(exception.getMessage());
                if (!CommandLine.UnmatchedArgumentException.printSuggestions(exception, runtime.terminal().err())) {
                    runtime.terminal().stderr("Run '" + failed.getCommandSpec().qualifiedName() + " --help' for valid commands and options.");
                }
                return ExitCodes.USAGE;
            }

            runtime.terminal().stderr("Usage error in '" + failed.getCommandName() + "'. Run 'synesis help' for valid commands and options.");
            return ExitCodes.USAGE;
        });
        command.setExecutionExceptionHandler((exception, _, _) -> FailureMapper.internal(runtime.terminal()));
        command.getSubcommands().values().forEach(subcommand -> configureHandlers(subcommand, runtime));
    }

    /**
     * Configures the Windows JDK loopback socket directory when the launcher did not provide one. The JDK's default
     * there can be unusable for a Unix-domain socket, which makes the loopback selector fail at start.
     */
    static void configureWindowsLoopbackSocketDirectory() {
        if (!CliChildJvm.onWindows() || !System.getProperty(LOOPBACK_SOCKET_DIRECTORY, "").isBlank()) {
            return;
        }

        var publicDirectory = System.getenv("PUBLIC");
        var directory = publicDirectory == null || publicDirectory.isBlank() ? Path.of(System.getProperty("java.io.tmpdir"), "s") : Path.of(publicDirectory, "s");
        try {
            Files.createDirectories(directory);
            System.setProperty(LOOPBACK_SOCKET_DIRECTORY, directory.toString());
        } catch (IOException ignored) {
            // Preserve the JDK's normal failure behavior if the fallback directory cannot be created
        }
    }

    // endregion

    // region Helpers

    /**
     * Builds {@link #COMMAND_GROUPS} in display order.
     */
    private static Map<String, List<String>> commandGroups() {
        Map<String, List<String>> groups = new LinkedHashMap<>();
        groups.put("Set up", List.of("init", "provider", "doctor", "ui", "version", "help"));
        groups.put("Work with another person", List.of("link", "identity"));
        groups.put("Coordinate work", List.of("status", "agents", "collaboration", "task", "ownership", "constraint", "events", "coordination", "log", "conversations"));
        groups.put("Maintain a project", List.of("operator", "trash", "cleanup", "reconcile", "repair", "migrate", "project"));
        return groups;
    }

    /**
     * Wraps a parent command, so its subcommands can be chained onto it.
     */
    private static CommandLine group(Object parent) {
        return new CommandLine(parent);
    }

    // endregion
}
