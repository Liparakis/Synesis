package org.synesis.cli.command.prediction;


import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.CoordinationCliSupport;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Publishes owner implementation milestones for one prediction.
 */
@Command(name = "publish", description = "Publish implementation, patch-ready, or available capability state.", mixinStandardHelpOptions = true)
public final class PredictionPublishCommand implements Callable<Integer> {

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
     * ID of the publishing supervisor.
     */
    @Option(names = "--supervisor", required = true, description = "ID of the publishing supervisor.")
    private String supervisor;

    /**
     * ID of the publishing worker.
     */
    @Option(names = "--worker", required = true, description = "ID of the publishing worker.")
    private String worker;

    /**
     * ID of the prediction to publish state for.
     */
    @Option(names = "--prediction", required = true, description = "ID of the prediction to publish state for.")
    private UUID prediction;

    /**
     * Implementation-started|patch-ready|available.
     */
    @Option(names = "--stage", required = true, description = "implementation-started|patch-ready|available")
    private String stage;

    /**
     * Commit identifier recorded with the published state.
     */
    @Option(names = "--commit", required = true, description = "Commit identifier recorded with the published state.")
    private String commit;

    // endregion

    // region Constructors

    /**
     * Creates a publish command.
     *
     * @param runtime composed CLI runtime
     */
    public PredictionPublishCommand(CliRuntime runtime) {
        this.runtime = runtime;
    }

    // endregion

    // region Public methods

    /**
     * Publishes one owner milestone.
     *
     * @return stable process exit code
     */
    @Override
    public Integer call() {
        try {
            var signer = CoordinationCliSupport.Signer.resolve(runtime, project, profile);
            PredictionEventType type = switch (stage.toLowerCase(java.util.Locale.ROOT)) {
                case "implementation-started" -> PredictionEventType.IMPLEMENTATION_STARTED;
                case "patch-ready" -> PredictionEventType.PATCH_READY;
                case "available" -> PredictionEventType.CAPABILITY_AVAILABLE;
                default -> throw new IllegalArgumentException("INVALID_PUBLISH_STAGE");
            };
            var event = signer.submit(endpoint, prediction, type, supervisor, worker, commit.getBytes(StandardCharsets.UTF_8));
            runtime.terminal().stdout("PREDICTION_PUBLISHED=" + type);
            runtime.terminal().stdout("PREDICTION_ID=" + prediction);
            runtime.terminal().stdout("PROJECT_SEQUENCE=" + event.sequence());
            return ExitCodes.OK;
        } catch (Exception failure) {
            return CoordinationCliSupport.fail(runtime, "PREDICTION_ERROR", failure);
        }
    }

    // endregion
}
