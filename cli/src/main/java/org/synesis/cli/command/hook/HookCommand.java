package org.synesis.cli.command.hook;

import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Spec;

/**
 * Parent for provider hook adapters.
 */
@Command(name = "hook", description = "Run a provider hook adapter.", mixinStandardHelpOptions = true)
public final class HookCommand implements Runnable {

    // region Fields

    /**
     * This command's specification, used to print its usage.
     */
    @Spec
    private CommandSpec spec;

    // endregion

    // region Constructors

    /**
     * Creates the hook parent command.
     */
    public HookCommand() {
    }

    // endregion

    // region Public methods

    /**
     * Prints hook help.
     */
    @Override
    public void run() {
        spec.commandLine().usage(spec.commandLine().getOut());
    }

    // endregion
}
