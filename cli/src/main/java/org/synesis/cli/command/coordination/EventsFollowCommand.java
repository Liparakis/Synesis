package org.synesis.cli.command.coordination;


import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.CoordinationCliSupport;
import org.synesis.cli.command.CoordinationEventFollower;
import org.synesis.cli.exit.ExitCodes;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import java.net.URI;
import java.nio.file.Path;
import java.util.concurrent.Callable;

/**
 * Follows coordination events with a durable cursor.
 */
@Command(name = "follow", description = "Follow live coordination events.", mixinStandardHelpOptions = true)
public final class EventsFollowCommand implements Callable<Integer> {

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
     * File holding the last followed event sequence; read as 0 if missing.
     */
    @Option(names = "--cursor", required = true, description = "File holding the last followed event sequence; read as 0 if missing.")
    private Path cursor;

    /**
     * Seconds to follow events; 0 follows until the stream ends.
     */
    @Option(names = "--duration-seconds", defaultValue = "0", description = "Seconds to follow events; 0 follows until the stream ends.")
    private int durationSeconds;

    // endregion

    // region Constructors

    /**
     * Creates an event follow command.
     *
     * @param runtime composed CLI runtime
     */
    public EventsFollowCommand(CliRuntime runtime) {
        this.runtime = runtime;
    }

    // endregion

    // region Public methods

    /**
     * Follows the stream and updates the cursor.
     *
     * @return stable process exit code
     */
    @Override
    public Integer call() {
        try {
            var location = CoordinationCliSupport.project(runtime, project);
            CoordinationEventFollower.follow(endpoint, cursor, durationSeconds, event -> runtime.terminal().stdout("EVENT sequence=" + event.sequence() + " type=" + event.type() + " prediction=" + event.predictionId()));
            runtime.terminal().stdout("EVENTS_FOLLOW_COMPLETE project=" + location.projectId() + " cursor=" + CoordinationEventFollower.readCursor(cursor));
            return ExitCodes.OK;
        } catch (Exception failure) {
            runtime.terminal().stderr("EVENTS_ERROR=" + failure.getMessage());
            return ExitCodes.LOCAL_CONFIGURATION;
        }
    }

    // endregion
}
