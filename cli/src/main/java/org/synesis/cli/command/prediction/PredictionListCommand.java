package org.synesis.cli.command.prediction;


import java.net.URI;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.CoordinationCliSupport;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.domain.prediction.PredictionProjection;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Lists predictions reconstructed from ordered event replay.
 */
@Command(name = "list", description = "List predictions.", mixinStandardHelpOptions = true)
public final class PredictionListCommand implements Callable<Integer> {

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

    // endregion

    // region Constructors

    /**
     * Creates a prediction list command.
     *
     * @param runtime composed CLI runtime
     */
    public PredictionListCommand(CliRuntime runtime) {
        this.runtime = runtime;
    }

    // endregion

    // region Public methods

    /**
     * Replays and prints prediction states.
     *
     * @return stable process exit code
     */
    @Override
    public Integer call() {
        try {
            var location = CoordinationCliSupport.project(runtime, project);
            var projection = new PredictionProjection();
            var ids = new LinkedHashMap<UUID, Boolean>();
            for (var event : CoordinationCliSupport.replay(endpoint)) {
                if (event.type() == PredictionEventType.PREDICTION_CREATED) {
                    ids.put(event.predictionId(), true);
                }
                projection.apply(event);
            }
            runtime.terminal().stdout("PROJECT_ID=" + location.projectId());
            ids.keySet().forEach(id -> runtime.terminal().stdout("PREDICTION_ID=" + id + " STATE=" + projection.state(id).orElseThrow()));
            runtime.terminal().stdout("PREDICTIONS=" + ids.size());
            return ExitCodes.OK;
        } catch (Exception failure) {
            return CoordinationCliSupport.fail(runtime, "PREDICTION_ERROR", failure);
        }
    }

    // endregion
}
