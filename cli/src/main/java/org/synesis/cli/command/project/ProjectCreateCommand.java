package org.synesis.cli.command.project;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.Callable;

import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.ProjectOptions;
import org.synesis.cli.exit.ExitCodes;

import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.ProjectApplicationService;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Creates the existing bounded one-peer project configuration.
 */
@Command(name = "create", description = "Create a project for one authenticated peer.", mixinStandardHelpOptions = true)
public final class ProjectCreateCommand implements Callable<Integer> {

    // region Fields

    /**
     * The composed CLI runtime.
     */
    private final CliRuntime runtime;

    /**
     * Allowed peer node ID.
     */
    @Option(names = "--peer", required = true, description = "Allowed peer node ID.")
    private String peer;

    /**
     * Explicit initialized project directory.
     */
    @Option(names = "--project", description = "Explicit initialized project directory.")
    private String project;

    /**
     * Advanced local profile override.
     */
    @Option(names = "--profile", description = "Advanced local profile override.")
    private String profile;

    // endregion

    // region Constructors

    /**
     * Creates the command.
     *
     * @param runtime composed runtime
     */
    public ProjectCreateCommand(CliRuntime runtime) {
        this.runtime = runtime;
    }

    // endregion

    // region Public methods

    /**
     * Creates project configuration.
     *
     * @return stable exit code
     */
    @Override
    @SuppressWarnings("DuplicatedCode")
    public Integer call() {
        try {
            var location = ProjectOptions.locate(runtime, project, profile);
            var result = runtime.projectService().createProject(location, peer);
            runtime.terminal().stdout("NODE_ID=" + result.nodeId());
            runtime.terminal().stdout("PROJECT_ID=" + result.projectId());
            runtime.terminal().stdout("PEER_NODE_ID=" + result.peerNodeId());
            runtime.terminal().stdout("PROJECT_CONFIGURED=true");
            return ExitCodes.OK;
        } catch (ProjectApplicationService.ProjectApplicationException failure) {
            runtime.terminal().stderr("ERROR=" + failure.code());
            return ExitCodes.LOCAL_CONFIGURATION;
        } catch (RuntimeException failure) {
            runtime.terminal().stderr("ERROR=PROJECT_INVALID");
            return ExitCodes.LOCAL_CONFIGURATION;
        } catch (IOException e) {
            runtime.terminal().stderr("ERROR=PROJECT_STORAGE_FAILED");
            return ExitCodes.LOCAL_CONFIGURATION;
        }
    }

    // endregion
}
