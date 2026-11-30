package org.synesis.cli.command.collaboration;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Acknowledges one durable collaboration inbox item for the exact caller.
 */
@Command(name = "acknowledge", description = "Acknowledge a durable collaboration inbox item.", mixinStandardHelpOptions = true)
public final class CollaborationAcknowledgeCommand implements Callable<Integer> {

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
    private String connection;

    /**
     * Inbox item ID to acknowledge.
     */
    @Option(names = "--item", required = true, description = "Inbox item ID to acknowledge.")
    private UUID item;

    // endregion

    // region Constructors

    /**
     * Creates the acknowledgement command.
     *
     * @param runtime CLI runtime
     */
    public CollaborationAcknowledgeCommand(CliRuntime runtime) {
        this.runtime = runtime;
    }

    // endregion

    // region Public methods

    /**
     * Executes the exact-caller acknowledgement.
     *
     * @return process exit code
     */
    @Override
    public Integer call() {
        try {
            new WorkspaceCollaborationService().acknowledgeInbox(project.toAbsolutePath().normalize(), provider, connection, item);
            runtime.terminal().stdout("INBOX_ACKNOWLEDGED=" + item);
            return ExitCodes.OK;
        } catch (Exception failure) {
            runtime.terminal().stderr("COLLABORATION_ERROR=" + failure.getMessage());
            return ExitCodes.LOCAL_CONFIGURATION;
        }
    }

    // endregion
}
