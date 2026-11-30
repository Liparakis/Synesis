package org.synesis.cli.command.lifecycle;

import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Spec;

/**
 * Parent for local supervisor commands.
 */
@Command(name = "supervisor", description = "Run and inspect a local supervisor.", mixinStandardHelpOptions = true)
public final class SupervisorCommand implements Runnable {

    // region Fields

    /**
     * This command's specification, used to print its usage.
     */
    @Spec
    private CommandSpec spec;

    // endregion

    // region Constructors

    /**
     * Creates the supervisor command parent.
     */
    public SupervisorCommand() {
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
