package org.synesis.cli.command.coordination;

import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Spec;

/**
 * Parent command for the public coordination operator surface.
 */
@Command(name = "coordination", description = "Operate the local coordination plane.", mixinStandardHelpOptions = true)
public final class CoordinationOperatorCommand implements Runnable {

    // region Fields

    /**
     * This command's specification, used to print its usage.
     */
    @Spec
    private CommandSpec spec;

    // endregion

    // region Constructors

    /**
     * Creates the coordination command parent.
     */
    public CoordinationOperatorCommand() {
    }

    // endregion

    // region Public methods

    /**
     * Prints child command help.
     */
    @Override
    public void run() {
        spec.commandLine().usage(spec.commandLine().getOut());
    }

    // endregion
}
