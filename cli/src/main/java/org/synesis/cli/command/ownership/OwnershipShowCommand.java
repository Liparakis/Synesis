package org.synesis.cli.command.ownership;


import java.net.URI;
import java.util.concurrent.Callable;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.CoordinationCliSupport;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.coordination.domain.ownership.OwnershipClaim;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Shows one capability ownership claim from replay.
 */
@Command(name = "show", description = "Show semantic ownership.", mixinStandardHelpOptions = true)
public final class OwnershipShowCommand implements Callable<Integer> {

    // region Fields

    /**
     * The composed CLI runtime.
     */
    private final CliRuntime runtime;

    /**
     * Coordination server endpoint URI, such as http://127.0.0.1:48123/.
     */
    @Option(names = "--endpoint", required = true, description = "Coordination server endpoint URI, such as http://127.0.0.1:48123/.")
    private URI endpoint;

    /**
     * Semantic capability name to look up.
     */
    @Option(names = "--capability", required = true, description = "Semantic capability name to look up.")
    private String capability;

    // endregion

    // region Constructors

    /**
     * Creates an ownership show command.
     *
     * @param runtime composed CLI runtime
     */
    public OwnershipShowCommand(CliRuntime runtime) {
        this.runtime = runtime;
    }

    // endregion

    // region Public methods

    /**
     * Replays and prints one ownership claim.
     *
     * @return stable process exit code
     */
    @Override
    public Integer call() {
        try {
            boolean found = false;
            OwnershipClaim current = null;
            for (var event : CoordinationCliSupport.replay(endpoint)) {
                if (event.type() != PredictionEventType.OWNERSHIP_CLAIMED && event.type() != PredictionEventType.OWNERSHIP_RELEASED) {
                    continue;
                }
                OwnershipClaim claim = OwnershipClaim.decode(CoordinationCliSupport.commandPayload(event));
                if (!claim.capability().equals(capability)) {
                    continue;
                }
                found = true;
                current = event.type() == PredictionEventType.OWNERSHIP_CLAIMED ? claim : null;
            }
            if (!found || current == null) {
                throw new IllegalArgumentException("OWNERSHIP_NOT_FOUND");
            }
            runtime.terminal().stdout("CAPABILITY=" + current.capability());
            runtime.terminal().stdout("OWNER_NODE=" + current.ownerNodeId());
            runtime.terminal().stdout("OWNER_SUPERVISOR=" + current.ownerSupervisorId());
            runtime.terminal().stdout("TASK_ID=" + current.taskId());
            runtime.terminal().stdout("INTENT_VERSION=" + current.intentVersion());
            return ExitCodes.OK;
        } catch (Exception failure) {
            return CoordinationCliSupport.fail(runtime, "OWNERSHIP_ERROR", failure);
        }
    }

    // endregion
}
