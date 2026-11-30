package org.synesis.cli.command.ownership;


import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.CoordinationCliSupport;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.coordination.domain.ownership.OwnershipClaim;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Releases one capability ownership claim.
 */
@Command(name = "release", description = "Release semantic ownership.", mixinStandardHelpOptions = true)
public final class OwnershipReleaseCommand implements Callable<Integer> {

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
     * ID of the supervisor that owns the capability.
     */
    @Option(names = "--supervisor", required = true, description = "ID of the supervisor that owns the capability.")
    private String supervisor;

    /**
     * ID of the task the claim belongs to.
     */
    @Option(names = "--task", required = true, description = "ID of the task the claim belongs to.")
    private UUID taskId;

    /**
     * Semantic capability name to release.
     */
    @Option(names = "--capability", required = true, description = "Semantic capability name to release.")
    private String capability;

    /**
     * Comma-separated protected scope patterns of the claim.
     */
    @Option(names = "--scope", required = true, split = ",", description = "Comma-separated protected scope patterns of the claim.")
    private List<String> scopes;

    /**
     * Non-negative ownership intent version of the claim (default: 1).
     */
    @Option(names = "--intent-version", defaultValue = "1", description = "Non-negative ownership intent version of the claim (default: 1).")
    private long intentVersion;

    // endregion

    // region Constructors

    /**
     * Creates an ownership release command.
     *
     * @param runtime composed CLI runtime
     */
    public OwnershipReleaseCommand(CliRuntime runtime) {
        this.runtime = runtime;
    }

    // endregion

    // region Public methods

    /**
     * Submits the signed release.
     *
     * @return stable process exit code
     */
    @Override
    public Integer call() {
        try {
            var signer = CoordinationCliSupport.Signer.resolve(runtime, project, profile);
            var claim = new OwnershipClaim(taskId, capability, signer.identity().nodeId(), supervisor, scopes, intentVersion);
            var event = signer.submit(endpoint, taskId, PredictionEventType.OWNERSHIP_RELEASED, supervisor, "owner", claim.encoded());
            runtime.terminal().stdout("OWNERSHIP_RELEASED=true");
            runtime.terminal().stdout("CAPABILITY=" + capability);
            runtime.terminal().stdout("PROJECT_SEQUENCE=" + event.sequence());
            return ExitCodes.OK;
        } catch (Exception failure) {
            return CoordinationCliSupport.fail(runtime, "OWNERSHIP_ERROR", failure);
        }
    }

    // endregion
}
