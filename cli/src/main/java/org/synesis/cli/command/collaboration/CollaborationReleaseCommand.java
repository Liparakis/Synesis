package org.synesis.cli.command.collaboration;

import java.nio.file.Path;
import java.util.concurrent.Callable;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Releases the exact caller's collaboration lane and claims.
 */
@Command(name = "release", description = "Release this connection's claims.", mixinStandardHelpOptions = true)
public final class CollaborationReleaseCommand implements Callable<Integer> {

    // region Fields

    /**
     * The composed CLI runtime.
     */
    private final CliRuntime runtime;

    /**
     * Project directory (default: .).
     */
    @Option(names = "--project", defaultValue = ".", description = "Project directory (default: .).")
    private Path project;

    /**
     * Provider ID of the calling session (default: codex).
     */
    @Option(names = "--provider", defaultValue = "codex", description = "Provider ID of the calling session (default: codex).")
    private String provider;

    /**
     * Connection instance ID of the calling provider session.
     */
    @Option(names = "--connection-instance-id", required = true, description = "Connection instance ID of the calling provider session.")
    private String connectionInstanceId;

    // endregion

    // region Constructors

    /**
     * Creates the command.
     *
     * @param runtime composed CLI runtime
     */
    public CollaborationReleaseCommand(CliRuntime runtime) {
        this.runtime = runtime;
    }

    // endregion

    // region Public methods

    /**
     * Executes the release.
     *
     * @return process exit code
     */
    @Override
    public Integer call() {
        try {
            new WorkspaceCollaborationService().release(project.toAbsolutePath().normalize(), provider, connectionInstanceId);
            runtime.terminal().stdout("CLAIMS_RELEASED=true");
            return ExitCodes.OK;
        } catch (Exception failure) {
            runtime.terminal().stderr("COLLABORATION_ERROR=" + failure.getMessage());
            return ExitCodes.LOCAL_CONFIGURATION;
        }
    }

    // endregion
}
