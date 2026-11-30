package org.synesis.cli.command.lifecycle;


import java.net.URI;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.CoordinationCliSupport;
import org.synesis.cli.command.CoordinationEventFollower;
import org.synesis.cli.exit.ExitCodes;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Runs one foreground supervisor event consumer with a durable cursor.
 */
@Command(name = "run", description = "Follow coordination events for one supervisor.", mixinStandardHelpOptions = true)
public final class SupervisorRunCommand implements Callable<Integer> {

    // region Fields

    /**
     * The composed CLI runtime.
     */
    private final CliRuntime runtime;

    /**
     * Initialized project directory (default: current directory).
     */
    @Option(names = "--project", description = "Initialized project directory (default: current directory).")
    private Path project;

    /**
     * Coordination server endpoint URI, such as http://127.0.0.1:48123/.
     */
    @Option(names = "--endpoint", required = true, description = "Coordination server endpoint URI, such as http://127.0.0.1:48123/.")
    private URI endpoint;

    /**
     * Node profile directory holding the signing identity.
     */
    @Option(names = "--profile", required = true, description = "Node profile directory holding the signing identity.")
    private Path profile;

    /**
     * Supervisor ID reported for this run.
     */
    @Option(names = "--supervisor", required = true, description = "Supervisor ID reported for this run.")
    private String supervisor;

    /**
     * Worker ID reported for this run.
     */
    @Option(names = "--worker", required = true, description = "Worker ID reported for this run.")
    private String worker;

    /**
     * Cursor file (default: coordination.cursor in the profile directory).
     */
    @Option(names = "--cursor", description = "Cursor file (default: coordination.cursor in the profile directory).")
    private Path cursor;

    /**
     * Seconds to follow events; 0 follows until the stream ends.
     */
    @Option(names = "--duration-seconds", defaultValue = "0", description = "Seconds to follow events; 0 follows until the stream ends.")
    private int durationSeconds;

    // endregion

    // region Constructors

    /**
     * Creates a supervisor run command.
     *
     * @param runtime composed CLI runtime
     */
    public SupervisorRunCommand(CliRuntime runtime) {
        this.runtime = runtime;
    }

    // endregion

    // region Public methods

    /**
     * Follows ordered events and persists the cursor.
     *
     * @return stable process exit code
     */
    @Override
    public Integer call() {
        try {
            var location = CoordinationCliSupport.project(runtime, project);
            var identity = CoordinationCliSupport.loadIdentity(profile);
            Path cursorPath = cursor == null ? profile.resolve("coordination.cursor") : cursor;
            runtime.terminal().stdout("SUPERVISOR_READY supervisor=" + supervisor + " worker=" + worker + " nodeId=" + identity.nodeId() + " cursor=" + CoordinationEventFollower.readCursor(cursorPath));
            CoordinationEventFollower.follow(endpoint,
                    cursorPath,
                    durationSeconds,
                    event -> runtime.terminal().stdout("EVENT sequence=" + event.sequence() + " type=" + event.type() + " prediction=" + event.predictionId()));
            runtime.terminal().stdout("SUPERVISOR_STOPPED project=" + location.projectId() + " cursor=" + CoordinationEventFollower.readCursor(cursorPath));
            return ExitCodes.OK;
        } catch (Exception failure) {
            runtime.terminal().stderr("SUPERVISOR_ERROR=" + failure.getMessage());
            return ExitCodes.LOCAL_CONFIGURATION;
        }
    }

    // endregion
}
