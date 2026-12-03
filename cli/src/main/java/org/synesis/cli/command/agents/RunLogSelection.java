package org.synesis.cli.command.agents;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeSet;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.workspace.application.agent.run.AgentRunLogs;
import org.synesis.workspace.application.project.ProjectLocation;

/**
 * Finds the log files of one run of agents for the commands that read them, {@code agents log} and {@code agents usage}, and refuses in
 * one shape when there is no such run or agent, so both commands answer the same request the same way.
 *
 * @param run  the run directory, or {@code null} when the lookup was refused
 * @param logs the run's log files, in the order its processes started
 * @param exit the exit code of the refusal; meaningful only when {@link #run} is {@code null}
 */
record RunLogSelection(Path run, List<AgentRunLogs.Log> logs, int exit) {

    /**
     * Finds the logs of a run, printing the refusal when there is nothing to read.
     *
     * @param runtime   the CLI runtime, whose standard error takes a refusal
     * @param stateRoot where the agents' logs are kept
     * @param location  the project
     * @param run       the run's name, or {@code null} for the newest
     * @param agent     one agent, a provider, or {@code null} for every agent
     * @return the selection; its {@link #run} is {@code null} after a refusal
     * @throws IOException when the runs cannot be listed
     */
    static RunLogSelection select(CliRuntime runtime, Path stateRoot, ProjectLocation location, String run, String agent) throws IOException {
        Path runDirectory;
        try {
            runDirectory = AgentRunLogs.run(stateRoot, location.projectId(), run).orElse(null);
        } catch (IllegalArgumentException invalid) {
            return refused(runtime, "RUN_INVALID", invalid.getMessage(), "pass the name agents run printed in AGENT_LOG_DIRECTORY, such as run-<uuid>", ExitCodes.USAGE);
        }

        if (runDirectory == null) {
            return refused(runtime, "NO_AGENT_RUNS", run == null ? "this project has no run of agents to show" : "this project has no run named " + run,
                    "start agents with: synesis agents run --agent claude --prompt \"<task>\"", ExitCodes.COMMAND_FAILED);
        }

        var logs = AgentRunLogs.logs(runDirectory, agent);
        if (logs.isEmpty()) {
            var known = new TreeSet<String>();
            AgentRunLogs.logs(runDirectory, null).forEach(log -> known.add(log.agent()));
            return refused(runtime, "NO_SUCH_AGENT", agent == null ? "the run has no log yet" : "the run has no log of " + agent + "; its agents are " + (known.isEmpty() ? "none" : String.join(", ", known)),
                    "name one of the run's agents, or leave the agent out for all of them", ExitCodes.COMMAND_FAILED);
        }

        return new RunLogSelection(runDirectory, logs, ExitCodes.OK);
    }

    /**
     * Prints a refusal in the error shape and returns a selection that carries its exit code.
     *
     * @param runtime the CLI runtime
     * @param code    the stable error code
     * @param message what went wrong
     * @param fix     what to do instead
     * @param exit    the exit code
     * @return a selection with no run
     */
    private static RunLogSelection refused(CliRuntime runtime, String code, String message, String fix, int exit) {
        runtime.terminal().stderr("ERROR=" + code);
        runtime.terminal().stderr("MESSAGE=" + message);
        runtime.terminal().stderr("FIX=" + fix);
        return new RunLogSelection(null, List.of(), exit);
    }
}
