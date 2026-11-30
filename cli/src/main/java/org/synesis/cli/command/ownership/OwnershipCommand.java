package org.synesis.cli.command.ownership;

import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Spec;

/**
 * Parent for semantic ownership commands.
 */
@Command(name = "ownership", description = "Claim and release semantic capability ownership.", mixinStandardHelpOptions = true)
public final class OwnershipCommand implements Runnable {

    // region Fields

    /**
     * This command's specification, used to print its usage.
     */
    @Spec
    private CommandSpec spec;

    // endregion

    // region Constructors

    /**
     * Creates the ownership command parent.
     */
    public OwnershipCommand() {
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
