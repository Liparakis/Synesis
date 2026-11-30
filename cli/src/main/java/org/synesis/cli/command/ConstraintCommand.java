package org.synesis.cli.command;

import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Spec;

/**
 * Parent for typed project constraints.
 */
@Command(name = "constraint", description = "Manage typed project constraints.", mixinStandardHelpOptions = true)
public final class ConstraintCommand implements Runnable {

    // region Fields

    /**
     * This command's specification, used to print its usage.
     */
    @Spec
    private CommandSpec spec;

    // endregion

    // region Constructors

    /**
     * Creates the constraint parent command.
     */
    public ConstraintCommand() {
    }

    // endregion

    // region Public methods

    /**
     * Prints constraint help.
     */
    @Override
    public void run() {
        spec.commandLine().usage(spec.commandLine().getOut());
    }

    // endregion
}
