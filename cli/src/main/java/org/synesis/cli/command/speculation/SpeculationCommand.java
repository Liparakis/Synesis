package org.synesis.cli.command.speculation;

import picocli.CommandLine.Command;

/**
 * Parent for isolated speculative worktree lifecycle commands.
 */
@Command(name = "speculation", description = "Prepare and gate isolated prediction worktrees.", mixinStandardHelpOptions = true)
public final class SpeculationCommand implements Runnable {

    // region Constructors

    /**
     * Creates the speculation command parent.
     */
    public SpeculationCommand() {
    }

    // endregion

    // region Public methods

    /**
     * Runs the parent help command.
     */
    @Override
    public void run() {
    }

    // endregion
}
