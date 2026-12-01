package org.synesis.cli.command.workspace;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.ProjectOptions;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.projectrecord.domain.ProjectConstraint;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.project.ActionGuardrail;
import org.synesis.workspace.project.ProjectPathResolver;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Evaluates a proposed action against the current project constraints.
 */
@Command(name = "check-action", description = "Check an action against project constraints.", mixinStandardHelpOptions = true)
public final class CheckActionCommand implements Callable<Integer> {

    // region Fields

    /**
     * The composed CLI runtime.
     */
    private final CliRuntime runtime;

    /**
     * Project-relative path the action targets.
     */
    @Option(names = "--scope", required = true, description = "Project-relative path the action targets.")
    private String scope;

    /**
     * Description of the action to check.
     */
    @Option(names = "--action", required = true, description = "Description of the action to check.")
    private String action;

    /**
     * Initialized project directory (default: current directory).
     */
    @Option(names = "--project", description = "Initialized project directory (default: current directory).")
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
    public CheckActionCommand(CliRuntime runtime) {
        this.runtime = runtime;
    }

    // endregion

    // region Public methods

    /**
     * Checks an action.
     *
     * @return stable exit code
     */
    @Override
    public Integer call() {
        try {
            var location = ProjectOptions.locate(runtime, project);
            Path resolved = ProjectOptions.profile(location, profile);
            // The hook paths judge the target's real spelling, so a case variant or a link cannot slip past a constraint here either
            var target = ProjectPathResolver.resolve(location.root(), scope);
            var result = runtime.guardrailService().check(resolved, location.root(), target, "check-action", action);
            runtime.terminal().stdout("PROJECT_ID=" + location.projectId());
            if (result.outcome() == ActionGuardrail.Outcome.BLOCKED || result.outcome() == ActionGuardrail.Outcome.WARNING) {
                ProjectConstraint c = result.matchedConstraint();
                runtime.terminal().stdout("ACTION_RESULT=" + (result.outcome() == ActionGuardrail.Outcome.BLOCKED ? "BLOCKED" : "WARNING"));
                runtime.terminal().stdout("MATCHED_CONSTRAINT_ID=" + (c == null ? "" : c.recordId()));
                runtime.terminal().stdout("CONSTRAINT_EFFECT=" + (c == null ? "" : c.effect()));
                runtime.terminal().stdout("CONSTRAINT_TITLE=" + (c == null ? "" : c.title()));
                runtime.terminal().stdout("CONSTRAINT_RATIONALE=" + (c == null ? "" : c.rationale()));
                runtime.terminal().stdout("MATCHED_SCOPE=" + scope);
                runtime.terminal().stdout("REASON=" + result.message().replace('\n', ' '));
                if (result.outcome() == ActionGuardrail.Outcome.BLOCKED) {
                    runtime.terminal().stderr("HINT=Action blocked by project constraint. Re-plan required.");
                    return ExitCodes.LOCAL_CONFIGURATION;
                }
            } else {
                runtime.terminal().stdout("ACTION_RESULT=ALLOWED");
                runtime.terminal().stdout("MATCHED_CONSTRAINT_COUNT=0");
                runtime.terminal().stdout("REASON=No active project constraint collides with action.");
            }
            return ExitCodes.OK;
        } catch (ProjectApplicationService.ProjectApplicationException | RuntimeException failure) {
            runtime.terminal().stderr("ERROR=PROJECT_NOT_CONFIGURED");
            return ExitCodes.LOCAL_CONFIGURATION;
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    // endregion
}
