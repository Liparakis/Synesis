package org.synesis.cli.command.lifecycle;

import picocli.CommandLine.Command;

/**
 * Parent for prediction integration gates.
 */
@Command(name = "integration", description = "Gate prediction integration into a project.", mixinStandardHelpOptions = true)
public final class IntegrationCommand implements Runnable {

    // region Constructors

    /**
     * Creates the integration command parent.
     */
    public IntegrationCommand() {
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
