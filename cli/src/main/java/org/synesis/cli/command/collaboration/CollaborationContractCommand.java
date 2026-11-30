package org.synesis.cli.command.collaboration;

import org.synesis.cli.bootstrap.CliRuntime;
import picocli.CommandLine.Command;

/**
 * Parent command for shared contract operations.
 */
@Command(name = "contract", description = "Inspect the public contracts of a project.", mixinStandardHelpOptions = true)
public final class CollaborationContractCommand implements Runnable {

    // region Fields

    /**
     * The composed CLI runtime.
     */
    private final CliRuntime runtime;

    // endregion

    // region Constructors

    /**
     * Creates the command.
     *
     * @param runtime CLI runtime
     */
    public CollaborationContractCommand(CliRuntime runtime) {
        this.runtime = runtime;
    }

    // endregion

    // region Public methods

    /**
     * Prints child help.
     */
    @Override
    public void run() {
        runtime.terminal().stdout("Use collaboration contract status.");
    }

    // endregion
}
