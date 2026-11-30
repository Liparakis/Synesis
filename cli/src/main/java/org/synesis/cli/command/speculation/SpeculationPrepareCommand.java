package org.synesis.cli.command.speculation;


import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.CoordinationCliSupport;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.coordination.domain.speculation.SpeculationWorkspace;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Creates one isolated worktree for a prediction.
 */
@Command(name = "prepare", description = "Prepare an isolated prediction worktree.", mixinStandardHelpOptions = true)
@SuppressWarnings("resource")
public final class SpeculationPrepareCommand implements Callable<Integer> {

    // region Fields

    /**
     * The composed CLI runtime.
     */
    private final CliRuntime runtime;

    /**
     * Initialized project directory (default: current directory).
     */
    @Option(names = "--project", description = "Initialized project directory (default: current directory).")
    private Path project;

    /**
     * ID of the prediction the worktree is for.
     */
    @Option(names = "--prediction", required = true, description = "ID of the prediction the worktree is for.")
    private UUID prediction;

    /**
     * Commit the isolated worktree is created from.
     */
    @Option(names = "--base-commit", required = true, description = "Commit the isolated worktree is created from.")
    private String baseCommit;

    // endregion

    // region Constructors

    /**
     * Creates a preparation command.
     *
     * @param runtime composed CLI runtime
     */
    public SpeculationPrepareCommand(CliRuntime runtime) {
        this.runtime = runtime;
    }

    // endregion

    // region Public methods

    /**
     * Creates the worktree and records its metadata.
     *
     * @return stable exit code
     */
    @Override
    public Integer call() {
        try {
            var location = CoordinationCliSupport.project(runtime, project);
            var workspace = new SpeculationWorkspace(location.root(), location.synesisDirectory().resolve("local"), prediction, baseCommit);
            workspace.create();
            runtime.terminal().stdout("SPECULATION_PREPARED=true");
            runtime.terminal().stdout("PREDICTION_ID=" + prediction);
            runtime.terminal().stdout("WORKTREE=" + workspace.worktree());
            return ExitCodes.OK;
        } catch (Exception failure) {
            return CoordinationCliSupport.fail(runtime, "SPECULATION_ERROR", failure);
        }
    }

    // endregion
}
