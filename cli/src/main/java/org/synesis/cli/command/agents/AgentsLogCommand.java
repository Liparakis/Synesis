package org.synesis.cli.command.agents;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.Supplier;

import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.ProjectOptions;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.workspace.application.agent.run.AgentRunLogs;
import org.synesis.workspace.lifecycle.AdministrativeStateLocator;
import org.synesis.workspace.provider.AgentLogEntry;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/**
 * Shows what the agents of a run did: what each said, which tools it called and what they answered, read from the log
 * files {@code agents run} keeps outside the project. The newest run is shown unless another is named.
 *
 * <p>The files are only read. Each entry is shown on one line with secret-looking values replaced and the end cut off
 * ({@link AgentRunLogs}), so the files keep everything and this shows only enough to follow the work.</p>
 */
@Command(name = "log", mixinStandardHelpOptions = true,
        description = "Show what the agents of a run did: what they said, the tools they called and the answers.",
        footer = {"", "Shows the newest run of this project; --run names another (the last part of the AGENT_LOG_DIRECTORY that agents run printed).",
                "Each entry is one line, shortened, with secret-looking values replaced; the log files themselves are not changed."})
public final class AgentsLogCommand implements Callable<Integer> {

    /**
     * The composed CLI runtime.
     */
    private final CliRuntime runtime;

    /**
     * Where the agents' logs are kept, outside the project.
     */
    private final Supplier<Path> stateRoot;

    /**
     * One agent such as claude#1 (or claude-1), or a provider such as claude for all its agents. Default: every agent of the run.
     */
    @Parameters(arity = "0..1", paramLabel = "<agent>", description = "One agent such as claude#1 (or claude-1), or a provider such as claude for all its agents. Default: every agent of the run.")
    private String agent;

    /**
     * Project directory (default: .).
     */
    @Option(names = "--project", defaultValue = ".", description = "Project directory (default: .).")
    private String project;

    /**
     * Show this run, named run-<uuid>, instead of the newest.
     */
    @Option(names = "--run", paramLabel = "<run-name>", description = "Show this run, named run-<uuid>, instead of the newest.")
    private String run;

    /**
     * Creates the command.
     *
     * @param runtime composed CLI runtime
     */
    public AgentsLogCommand(CliRuntime runtime) {
        this(runtime, AdministrativeStateLocator::applicationStateRoot);
    }

    /**
     * Creates the command with its collaborators given, so a test can replace them.
     *
     * @param runtime composed CLI runtime
     * @param stateRoot where the agents' state is kept
     */
    AgentsLogCommand(CliRuntime runtime, Supplier<Path> stateRoot) {
        this.runtime = runtime;
        this.stateRoot = stateRoot;
    }

    /**
     * Prints the run's log.
     *
     * @return process exit code
     */
    @Override
    public Integer call() {
        try {
            var location = ProjectOptions.locate(runtime, project);
            var selection = RunLogSelection.select(runtime, stateRoot.get(), location, run, agent);
            if (selection.run() == null) {
                return selection.exit();
            }
            Path runDirectory = selection.run();
            List<AgentRunLogs.Log> logs = selection.logs();
            runtime.terminal().stdout("AGENT_LOG_RUN=" + runDirectory.getFileName());
            runtime.terminal().stdout("AGENT_LOG_FILES=" + logs.size());
            for (AgentRunLogs.Log log : logs) {
                List<AgentLogEntry> entries = AgentRunLogs.read(log);
                runtime.terminal().stdout("AGENT_LOG_FILE=" + log.agent() + " launch=" + log.launch() + " file=" + log.file().getFileName() + " entries=" + entries.size());
                entries.forEach(this::print);
            }
            return ExitCodes.OK;
        } catch (Exception failure) {
            return ProjectOptions.refuse(runtime, failure);
        }
    }

    /**
     * Prints one log entry as the line of its kind.
     */
    private void print(AgentLogEntry entry) {
        runtime.terminal().stdout(switch (entry.kind()) {
            case SAID -> "AGENT_LOG_SAID=" + entry.text();
            case CALLED -> "AGENT_LOG_CALLED=" + (entry.name().isEmpty() ? "" : entry.name() + " ") + entry.text();
            case RESULT -> "AGENT_LOG_RESULT=" + entry.text();
            case FAILED -> "AGENT_LOG_FAILED=" + (entry.name().isEmpty() ? "" : entry.name() + ": ") + entry.text();
        });
    }
}
