package org.synesis.cli.command.prediction;


import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.CoordinationCliSupport;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.coordination.domain.prediction.PredictionContract;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Creates and routes one exact capability prediction.
 */
@Command(name = "create", description = "Create and route a prediction.", mixinStandardHelpOptions = true)
public final class PredictionCreateCommand implements Callable<Integer> {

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
     * ID of the requesting supervisor.
     */
    @Option(names = "--supervisor", required = true, description = "ID of the requesting supervisor.")
    private String supervisor;

    /**
     * ID of the requesting worker.
     */
    @Option(names = "--worker", required = true, description = "ID of the requesting worker.")
    private String worker;

    /**
     * ID of the requesting task.
     */
    @Option(names = "--task", required = true, description = "ID of the requesting task.")
    private UUID taskId;

    /**
     * Semantic capability name the prediction is about.
     */
    @Option(names = "--capability", required = true, description = "Semantic capability name the prediction is about.")
    private String capability;

    /**
     * Node ID of the capability owner.
     */
    @Option(names = "--owner-node", required = true, description = "Node ID of the capability owner.")
    private String ownerNode;

    /**
     * Supervisor ID of the capability owner.
     */
    @Option(names = "--owner-supervisor", required = true, description = "Supervisor ID of the capability owner.")
    private String ownerSupervisor;

    /**
     * Comma-separated protected scope patterns.
     */
    @Option(names = "--scope", required = true, split = ",", description = "Comma-separated protected scope patterns.")
    private List<String> scopes;

    /**
     * Base commit the prediction is made against.
     */
    @Option(names = "--base-commit", required = true, description = "Base commit the prediction is made against.")
    private String baseCommit;

    /**
     * Comma-separated scope hashes recorded as the prediction base.
     */
    @Option(names = "--base-scope-hash", required = true, split = ",", description = "Comma-separated scope hashes recorded as the prediction base.")
    private List<String> baseScopeHashes;

    /**
     * Project event sequence used as the base (default: 0).
     */
    @Option(names = "--project-sequence", defaultValue = "0", description = "Project event sequence used as the base (default: 0).")
    private long projectSequence;

    /**
     * Owner's intent version the prediction is based on (default: 1).
     */
    @Option(names = "--intent-version", defaultValue = "1", description = "Owner's intent version the prediction is based on (default: 1).")
    private long intentVersion;

    /**
     * Purpose of the predicted capability.
     */
    @Option(names = "--purpose", required = true, description = "Purpose of the predicted capability.")
    private String purpose;

    /**
     * Input contract of the capability.
     */
    @Option(names = "--inputs", required = true, description = "Input contract of the capability.")
    private String inputs;

    /**
     * Output contract of the capability.
     */
    @Option(names = "--outputs", required = true, description = "Output contract of the capability.")
    private String outputs;

    /**
     * Behavior contract of the capability.
     */
    @Option(names = "--behavior", required = true, description = "Behavior contract of the capability.")
    private String behavior;

    /**
     * Error semantics of the capability.
     */
    @Option(names = "--errors", required = true, description = "Error semantics of the capability.")
    private String errors;

    /**
     * Side effects of the capability.
     */
    @Option(names = "--side-effects", required = true, description = "Side effects of the capability.")
    private String sideEffects;

    /**
     * Invariants the capability must hold.
     */
    @Option(names = "--invariants", required = true, description = "Invariants the capability must hold.")
    private String invariants;

    /**
     * Compatibility requirements of the capability.
     */
    @Option(names = "--compatibility", required = true, description = "Compatibility requirements of the capability.")
    private String compatibility;

    /**
     * Performance requirements of the capability.
     */
    @Option(names = "--performance", required = true, description = "Performance requirements of the capability.")
    private String performance;

    /**
     * Concurrency requirements of the capability.
     */
    @Option(names = "--concurrency", required = true, description = "Concurrency requirements of the capability.")
    private String concurrency;

    /**
     * Comma-separated acceptance tests.
     */
    @Option(names = "--acceptance-test", required = true, split = ",", description = "Comma-separated acceptance tests.")
    private List<String> acceptanceTests;

    /**
     * Confidence score from 0 to 100 (default: 80).
     */
    @Option(names = "--confidence", defaultValue = "80", description = "Confidence score from 0 to 100 (default: 80).")
    private int confidence;

    /**
     * Speculation risk score from 0 to 100 (default: 20).
     */
    @Option(names = "--risk", defaultValue = "20", description = "Speculation risk score from 0 to 100 (default: 20).")
    private int risk;

    /**
     * Epoch milliseconds; defaults to ten minutes from now.
     */
    @Option(names = "--expires-at", description = "Epoch milliseconds; defaults to ten minutes from now.")
    private long expiresAt;

    // endregion

    // region Constructors

    /**
     * Creates a prediction command.
     *
     * @param runtime composed CLI runtime
     */
    public PredictionCreateCommand(CliRuntime runtime) {
        this.runtime = runtime;
    }

    // endregion

    // region Public methods

    /**
     * Submits the signed prediction and route commands.
     *
     * @return stable process exit code
     */
    @Override
    public Integer call() {
        try {
            var signer = CoordinationCliSupport.Signer.resolve(runtime, project, profile);
            if (expiresAt == 0) {
                expiresAt = System.currentTimeMillis() + 600_000L;
            }
            UUID predictionId = UUID.randomUUID();
            var contract = new PredictionContract(predictionId,
                    signer.location().projectId(),
                    signer.identity().nodeId(),
                    supervisor,
                    worker,
                    taskId,
                    capability,
                    ownerNode,
                    ownerSupervisor,
                    scopes,
                    projectSequence,
                    baseCommit,
                    baseScopeHashes,
                    intentVersion,
                    purpose,
                    inputs,
                    outputs,
                    behavior,
                    errors,
                    sideEffects,
                    invariants,
                    compatibility,
                    performance,
                    concurrency,
                    acceptanceTests,
                    confidence,
                    risk,
                    expiresAt);
            var created = signer.submit(endpoint, predictionId, PredictionEventType.PREDICTION_CREATED, supervisor, worker, contract.encoded());
            var routed = signer.submit(endpoint, predictionId, PredictionEventType.PREDICTION_ROUTED, supervisor, worker, new byte[0]);
            runtime.terminal().stdout("PREDICTION_CREATED=true");
            runtime.terminal().stdout("PREDICTION_ID=" + predictionId);
            runtime.terminal().stdout("REQUEST_ID=" + created.eventId());
            runtime.terminal().stdout("CREATE_SEQUENCE=" + created.sequence());
            runtime.terminal().stdout("ROUTED_SEQUENCE=" + routed.sequence());
            return ExitCodes.OK;
        } catch (Exception failure) {
            return CoordinationCliSupport.fail(runtime, "PREDICTION_ERROR", failure);
        }
    }

    // endregion
}
