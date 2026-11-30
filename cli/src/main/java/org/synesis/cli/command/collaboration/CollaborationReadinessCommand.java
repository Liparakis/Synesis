package org.synesis.cli.command.collaboration;

import java.util.List;
import java.util.concurrent.Callable;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.workspace.application.integration.IntegrationCompatibilityService;
import org.synesis.workspace.application.integration.WorkspaceIntegrationReadinessService;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Evaluates one explicit pre-merge candidate through the shared service.
 */
@Command(name = "readiness", description = "Check integration readiness for one snapshot.", mixinStandardHelpOptions = true)
public final class CollaborationReadinessCommand implements Callable<Integer> {

    // region Fields

    /**
     * The composed CLI runtime.
     */
    private final CliRuntime runtime;

    /**
     * Expected current head commit of the control branch.
     */
    @Option(names = "--control-head", required = true, description = "Expected current head commit of the control branch.")
    private String controlHead;

    /**
     * Base commit the candidate snapshot was built on.
     */
    @Option(names = "--base", required = true, description = "Base commit the candidate snapshot was built on.")
    private String base;

    /**
     * Changed repository-relative path; repeat for each path.
     */
    @Option(names = "--path", required = true, description = "Changed repository-relative path; repeat for each path.")
    private List<String> paths;

    /**
     * Exact path claimed by the candidate; repeat for each claim.
     */
    @Option(names = "--claim", required = true, description = "Exact path claimed by the candidate; repeat for each claim.")
    private List<String> claims;

    /**
     * Report that the project tests passed (default: false).
     */
    @Option(names = "--tests-passed", defaultValue = "false", description = "Report that the project tests passed (default: false).")
    private boolean testsPassed;

    // endregion

    // region Constructors

    /**
     * Creates the command.
     *
     * @param runtime CLI runtime
     */
    public CollaborationReadinessCommand(CliRuntime runtime) {
        this.runtime = runtime;
    }

    // endregion

    // region Public methods

    /**
     * Executes the check.
     *
     * @return process exit code
     */
    @Override
    public Integer call() {
        try {
            var snapshot = new IntegrationCompatibilityService.SnapshotInput("cli-candidate", base, paths, claims.stream().map(ResourceSelector::pathExact).toList(), List.of(), List.of());
            var result = new WorkspaceIntegrationReadinessService().check(new IntegrationCompatibilityService.CheckRequest(controlHead, List.of(snapshot), List.of(), testsPassed));
            runtime.terminal().stdout("INTEGRATION_READY=" + result.accepted() + " FAILURES=" + result.failures() + " ACTIONS=" + result.actions());
            return result.accepted() ? ExitCodes.OK : ExitCodes.LOCAL_CONFIGURATION;
        } catch (Exception failure) {
            runtime.terminal().stderr("INTEGRATION_ERROR=" + failure.getMessage());
            return ExitCodes.LOCAL_CONFIGURATION;
        }
    }

    // endregion
}
