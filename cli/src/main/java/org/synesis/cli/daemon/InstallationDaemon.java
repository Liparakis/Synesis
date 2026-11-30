package org.synesis.cli.daemon;

import java.io.IOException;
import org.synesis.cli.exit.ExitCodes;

/**
 * Foreground lifecycle wrapper for the per-user installation daemon. A second daemon for the same user exits
 * successfully, because the one that runs already serves.
 */
public final class InstallationDaemon {

    // region Constants

    /**
     * The start failure that means another daemon holds the singleton lock.
     */
    private static final String ALREADY_RUNNING = "daemon_already_running";

    // endregion

    // region Constructors

    /**
     * Creates an installation-daemon runner.
     */
    public InstallationDaemon() {
    }

    // endregion

    // region Public methods

    /**
     * Runs one daemon until interrupted or closed by its process.
     *
     * @return stable process exit code
     */
    public int run() {
        DaemonServer server;
        try {
            server = DaemonServer.start();
        } catch (IOException startFailure) {
            return startFailure.getMessage() != null && startFailure.getMessage().contains(ALREADY_RUNNING) ? ExitCodes.OK : ExitCodes.LOCAL_CONFIGURATION;
        }

        Runtime.getRuntime().addShutdownHook(new Thread(() -> closeQuietly(server), "synesis-daemon-shutdown"));
        try (server) {
            server.serve();
            return ExitCodes.OK;
        } catch (IOException failure) {
            return ExitCodes.LOCAL_CONFIGURATION;
        }
    }

    // endregion

    // region Helpers

    /**
     * Closes the server from the shutdown hook.
     */
    private static void closeQuietly(DaemonServer server) {
        try {
            server.close();
        } catch (IOException ignored) {
            // JVM shutdown is already in progress
        }
    }

    // endregion
}
