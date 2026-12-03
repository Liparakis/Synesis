package org.synesis.cli.command.agents;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.function.Supplier;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.ProjectOptions;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.workspace.application.agent.run.AgentRunLogs;
import org.synesis.workspace.lifecycle.AdministrativeStateLocator;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/**
 * Shows what the agents of a run spent: the tokens their providers reported, the fullest their context got, and how much of what they
 * said, called and were answered was coordination, so the cost of working through Synesis can be weighed against the work itself.
 *
 * <p>It reads the same log files as {@code agents log} and changes nothing. Agents started outside {@code agents run} keep no such log, so
 * they are not counted.</p>
 */
@Command(name = "usage", mixinStandardHelpOptions = true,
        description = "Show the tokens the agents of a run used and how much of their conversation was coordination.",
        footer = {"", "Shows the newest run of this project; --run names another (the last part of the AGENT_LOG_DIRECTORY that agents run printed).",
                "COORDINATION_SHARE is the part of what the agents said, called and were answered that was Synesis tool calls, their answers and",
                "the reading of the Synesis rules, counted in characters. PEAK_CONTEXT_TOKENS is UNKNOWN for a provider that reports only totals."})
public final class AgentsUsageCommand implements Callable<Integer> {

    /**
     * What a value nobody reported is printed as.
     */
    private static final String UNKNOWN = "UNKNOWN";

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
    public AgentsUsageCommand(CliRuntime runtime) {
        this(runtime, AdministrativeStateLocator::applicationStateRoot);
    }

    /**
     * Creates the command with its collaborators given, so a test can replace them.
     *
     * @param runtime   composed CLI runtime
     * @param stateRoot where the agents' state is kept
     */
    AgentsUsageCommand(CliRuntime runtime, Supplier<Path> stateRoot) {
        this.runtime = runtime;
        this.stateRoot = stateRoot;
    }

    /**
     * Prints the usage of each agent of the run and of the run as a whole.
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

            // An agent that was resumed wrote one file for each process, so its files are added up under its name
            var byAgent = new LinkedHashMap<String, AgentRunLogs.Usage>();
            for (AgentRunLogs.Log log : selection.logs()) {
                byAgent.merge(log.agent(), AgentRunLogs.usage(log), AgentRunLogs.Usage::plus);
            }

            runtime.terminal().stdout("AGENT_USAGE_RUN=" + selection.run().getFileName());
            byAgent.forEach((name, usage) -> runtime.terminal().stdout("AGENT_USAGE=" + name + " " + fields(usage)));
            runtime.terminal().stdout("AGENT_USAGE_TOTAL=all " + fields(byAgent.values().stream().reduce(AgentRunLogs.Usage.NONE, AgentRunLogs.Usage::plus)));
            return ExitCodes.OK;
        } catch (Exception failure) {
            return ProjectOptions.refuse(runtime, failure);
        }
    }

    /**
     * Prints a usage as its stable keys.
     *
     * @param usage the usage
     * @return the keys and values on one line
     */
    private static String fields(AgentRunLogs.Usage usage) {
        return "INPUT_TOKENS=" + usage.input() + " CACHE_READ_TOKENS=" + usage.cacheRead() + " CACHE_WRITE_TOKENS=" + usage.cacheWrite() + " OUTPUT_TOKENS=" + usage.output()
                + " PEAK_CONTEXT_TOKENS=" + (usage.peakContext() < 0 ? UNKNOWN : Long.toString(usage.peakContext()))
                + " COORDINATION_SHARE=" + share(usage) + " COORDINATION_CHARS=" + usage.coordinationChars() + " CONVERSATION_CHARS=" + usage.conversationChars();
    }

    /**
     * Says what part of the conversation was coordination, as a percentage with one decimal.
     *
     * @param usage the usage
     * @return the percentage, or {@link #UNKNOWN} when the log held no conversation
     */
    private static String share(AgentRunLogs.Usage usage) {
        return usage.conversationChars() == 0 ? UNKNOWN : String.format(Locale.ROOT, "%.1f%%", 100.0 * usage.coordinationChars() / usage.conversationChars());
    }
}
