package org.synesis.cli.command.hook;

import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Spec;

/**
 * Parent for provider hook adapters.
 */
@Command(name = "hook", description = "Run a provider hook adapter.", mixinStandardHelpOptions = true)
public final class HookCommand implements Runnable {

    /**
     * This command's specification, used to print its usage.
     */
    @Spec
    private CommandSpec spec;

    /**
     * Creates the hook parent command.
     */
    public HookCommand() {
    }

    /**
     * Prints hook help.
     */
    @Override
    public void run() {
        spec.commandLine().usage(spec.commandLine().getOut());
    }
}
