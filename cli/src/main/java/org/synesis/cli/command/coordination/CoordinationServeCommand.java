package org.synesis.cli.command.coordination;


import java.nio.file.Path;
import java.util.concurrent.Callable;
import org.synesis.cli.bootstrap.CliRuntime;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Starts the loopback coordination server for one project.
 */
@Command(name = "serve", description = "Serve signed coordination events on loopback.", mixinStandardHelpOptions = true)
public final class CoordinationServeCommand implements Callable<Integer> {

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
     * Loopback host to bind: 127.0.0.1, localhost, or ::1 (default: 127.0.0.1).
     */
    @Option(names = "--host", defaultValue = "127.0.0.1", description = "Loopback host to bind: 127.0.0.1, localhost, or ::1 (default: 127.0.0.1).")
    private String host;

    /**
     * TCP port to listen on (default: 48123).
     */
    @Option(names = "--port", defaultValue = "48123", description = "TCP port to listen on (default: 48123).")
    private int port;

    /**
     * Seconds to serve before exiting; 0 serves until interrupted.
     */
    @Option(names = "--duration-seconds", defaultValue = "0", description = "Seconds to serve before exiting; 0 serves until interrupted.")
    private int durationSeconds;

    /**
     * Exit when the process with this PID ends; -1 disables the check.
     */
    @Option(names = "--parent-pid", defaultValue = "-1", hidden = true, description = "Exit when the process with this PID ends; -1 disables the check.")
    private long parentPid;

    // endregion

    // region Constructors

    /**
     * Creates a server command.
     *
     * @param runtime composed CLI runtime
     */
    public CoordinationServeCommand(CliRuntime runtime) {
        this.runtime = runtime;
    }

    // endregion

    // region Public methods

    /**
     * Starts the server and blocks until interrupted or the optional duration elapses.
     *
     * @return stable process exit code
     */
    @Override
    public Integer call() {
        return CoordinationServerLauncher.run(runtime, project, data, identity, host, port, durationSeconds, false, false, parentPid);
    }

    // endregion
}
