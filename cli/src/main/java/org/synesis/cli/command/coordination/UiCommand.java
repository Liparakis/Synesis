package org.synesis.cli.command.coordination;

import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.Map;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.ErrorShape;
import org.synesis.cli.daemon.DaemonClient;
import org.synesis.cli.exit.ExitCodes;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Starts the local Synesis runtime and opens the installed browser UI. Run inside a project, or
 * with {@code --project}, it opens on that project. Run anywhere else it opens on a project the
 * installation already knows, since the UI lists them all.
 */
@Command(name = "ui", description = "Start Synesis locally and open the browser UI.", mixinStandardHelpOptions = true)
public final class UiCommand implements Callable<Integer> {

    // region Fields

    /**
     * The composed CLI runtime.
     */
    private final CliRuntime runtime;

    /**
     * Initialized project directory.
     */
    @Option(names = "--project", description = "Initialized project directory.")
    private Path project;

    /**
     * Coordinator state directory.
     */
    @Option(names = "--data", description = "Coordinator state directory.")
    private Path data;

    /**
     * Coordinator identity directory.
     */
    @Option(names = "--identity", description = "Coordinator identity directory.")
    private Path identity;

    /**
     * Loopback host to bind (default: 127.0.0.1); used only with --duration-seconds above 0.
     */
    @Option(names = "--host", defaultValue = "127.0.0.1", description = "Loopback host to bind (default: 127.0.0.1); used only with --duration-seconds above 0.")
    private String host;

    /**
     * TCP port; 0 picks a free port. Used only with --duration-seconds above 0.
     */
    @Option(names = "--port", defaultValue = "0", description = "TCP port; 0 picks a free port. Used only with --duration-seconds above 0.")
    private int port;

    /**
     * Bounded duration for smoke tests.
     */
    @Option(names = "--duration-seconds", defaultValue = "0", description = "Bounded duration for smoke tests.")
    private int durationSeconds;

    /**
     * Start the UI server without opening a browser.
     */
    @Option(names = "--no-browser", description = "Start the UI server without opening a browser.")
    private boolean noBrowser;

    // endregion

    // region Constructors

    /**
     * Creates the UI command.
     *
     * @param runtime composed CLI runtime
     */
    public UiCommand(CliRuntime runtime) {
        this.runtime = runtime;
    }

    // endregion

    // region Public methods

    /**
     * Starts the local UI server.
     *
     * @return stable process exit code
     */
    @Override
    public Integer call() {
        if (durationSeconds <= 0) {
            try {
                Map<String, Object> response = DaemonClient.request("OPEN_UI", project != null ? project : currentProject(), null, !noBrowser);
                if (Boolean.TRUE.equals(response.get("browserOpened"))) {
                    runtime.terminal().stdout("SYNESIS_UI_OPENED");
                } else if ("BROWSER_OPEN_FAILED".equals(response.get("state"))) {
                    runtime.terminal().stdout("SYNESIS_UI_OPEN_FAILED");
                }
                return ExitCodes.OK;
            } catch (org.synesis.cli.daemon.DaemonBuildMismatchException mismatch) {
                ErrorShape.print(runtime.terminal()::stderr, "DAEMON_BUILD_MISMATCH", mismatch.userMessage(), mismatch.fix());
                return ExitCodes.LOCAL_CONFIGURATION;
            } catch (java.io.IOException failure) {
                runtime.terminal().stderr("SYNESIS_DAEMON_ERROR=" + failure.getMessage());
                if ("NO_KNOWN_PROJECT".equals(failure.getMessage())) {
                    runtime.terminal().stderr("Synesis knows no project yet. Run `synesis init` in a project folder, or pass --project.");
                }
                return ExitCodes.LOCAL_CONFIGURATION;
            }
        }
        return CoordinationServerLauncher.run(runtime, project, data, identity, host, port, durationSeconds, true, !noBrowser);
    }

    // endregion

    // region Helpers

    /**
     * Returns the working directory when it is an initialized project, and {@code null} otherwise.
     */
    private Path currentProject() {
        try {
            return runtime.projectService().require(Path.of(".")).root();
        } catch (Exception notAProject) {
            return null;
        }
    }

    // endregion
}
