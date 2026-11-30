package org.synesis.cli.command.collaboration;

import java.nio.file.Path;
import java.util.concurrent.Callable;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.cli.terminal.HumanTerminal;
import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Lists active work intents and their claimed selectors.
 */
@Command(name = "status", description = "Show active participants and claims.", mixinStandardHelpOptions = true)
public final class CollaborationStatusCommand implements Callable<Integer> {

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

    // endregion

    // region Constructors

    /**
     * Creates the command.
     *
     * @param runtime composed CLI runtime
     */
    public CollaborationStatusCommand(CliRuntime runtime) {
        this.runtime = runtime;
    }

    // endregion

    // region Public methods

    /**
     * Executes the status query.
     *
     * @return process exit code
     */
    @Override
    public Integer call() {
        try {
            var snapshot = new WorkspaceCollaborationService().status(project.toAbsolutePath().normalize());
            for (var intent : snapshot.intents()) {
                runtime.terminal().stdout("PARTICIPANT=" + intent.participant() + " PROVIDER=" + intent.provider() + " INTENT=" + intent.intentId() + " CLAIMS=" + intent.selectors());
            }
            for (var participant : snapshot.participants()) {
                runtime.terminal().stdout("AGENT=" + participant.id() + " PROVIDER=" + participant.provider() + " STATE=" + participant.state() + " GOAL=" + participant.goal());
            }
            for (var request : snapshot.requests()) {
                runtime.terminal().stdout("REQUEST=" + request.requestId() + " FROM=" + request.requester() + " TO=" + request.target() + " STATUS=" + request.status() + " KIND=" + request.kind());
            }
            for (var group : snapshot.groups()) {
                runtime.terminal().stdout("WORK_GROUP=" + group.workGroupId() + " STATUS=" + group.status() + " VERSION=" + group.version() + " GOAL=" + group.goal());
            }
            for (var grant : snapshot.grants()) {
                runtime.terminal().stdout("LANE_GRANT=" + grant.grantId() + " GROUP=" + grant.workGroupId() + " TARGET=" + grant.targetParticipant() + " EPOCH=" + grant.claimEpoch());
            }
            boolean nothingToShow = snapshot.intents().isEmpty() && snapshot.participants().isEmpty() && snapshot.requests().isEmpty() && snapshot.groups().isEmpty() && snapshot.grants().isEmpty();
            if (nothingToShow && runtime.terminal() instanceof HumanTerminal) {
                // The machine contract for "nothing" stays empty output; a person needs to be told.
                runtime.terminal().stdout("No active work, requests, or grants in this project.");
            }
            return ExitCodes.OK;
        } catch (Exception failure) {
            runtime.terminal().stderr("COLLABORATION_ERROR=" + failure.getMessage());
            return ExitCodes.LOCAL_CONFIGURATION;
        }
    }

    // endregion
}
