package org.synesis.cli.command.log;

import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Spec;

/**
 * Parent for commands that read the coordination logs this computer holds.
 */
@Command(name = "log", description = "Read the coordination logs this computer holds.", mixinStandardHelpOptions = true)
public final class LogCommand implements Runnable {

    // region Fields

    /**
     * This command's specification, used to print its usage.
     */
    @Spec
    private CommandSpec spec;

    // endregion

    // region Constructors

    /**
     * Creates the log command parent.
     */
    public LogCommand() {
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
