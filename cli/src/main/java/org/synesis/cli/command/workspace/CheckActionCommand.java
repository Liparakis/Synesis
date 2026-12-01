package org.synesis.cli.command.workspace;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.ProjectOptions;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.projectrecord.domain.ProjectConstraint;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.guardrail.ActionCheckResult;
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
     * Checks an action. Only {@code ALLOWED} and {@code WARNING} exit with success: every other outcome, including input
     * the guardrail cannot judge, is refused, so a caller that only reads the exit code never proceeds on an unjudged action.
     *
     * @return stable exit code
     */
    @Override
    public Integer call() {
        try {
            var location = ProjectOptions.locate(runtime, project);
            Path resolved = ProjectOptions.profile(location, profile);
            runtime.terminal().stdout("PROJECT_ID=" + location.projectId());
            String target;
            try {
                // The hook paths judge the target's real spelling, so a case variant or a link cannot slip past a constraint here either
                target = ProjectPathResolver.resolve(location.root(), scope);
            } catch (IllegalArgumentException invalidScope) {
                return refuse(ActionGuardrail.Outcome.INVALID_INPUT, invalidScope.getMessage());
            }

            var result = runtime.guardrailService().check(resolved, location.root(), target, "check-action", action);
            return switch (result.outcome()) {
                case ALLOWED -> allowed();
                case WARNING -> matched(result, ExitCodes.OK);
                case BLOCKED -> {
                    var exit = matched(result, ExitCodes.LOCAL_CONFIGURATION);
                    runtime.terminal().stderr("HINT=Action blocked by project constraint. Re-plan required.");
                    yield exit;
                }
                case REQUEST_OWNER, UNSUPPORTED, INVALID_INPUT -> refuse(result.outcome(), result.message());
            };
        } catch (ProjectApplicationService.ProjectApplicationException | RuntimeException failure) {
            runtime.terminal().stderr("ERROR=PROJECT_NOT_CONFIGURED");
            return ExitCodes.LOCAL_CONFIGURATION;
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    // endregion

    // region Output

    /**
     * Prints the answer for an action no constraint touches.
     *
     * @return {@link ExitCodes#OK}
     */
    private int allowed() {
        runtime.terminal().stdout("ACTION_RESULT=ALLOWED");
        runtime.terminal().stdout("MATCHED_CONSTRAINT_COUNT=0");
        runtime.terminal().stdout("REASON=No active project constraint collides with action.");
        return ExitCodes.OK;
    }

    /**
     * Prints the answer for an action a constraint matched, with that constraint's details.
     *
     * @param result the guardrail's answer, {@code BLOCKED} or {@code WARNING}
     * @param exit   the exit code for this outcome
     * @return {@code exit}
     */
    private int matched(ActionCheckResult result, int exit) {
        ProjectConstraint c = result.matchedConstraint();
        runtime.terminal().stdout("ACTION_RESULT=" + result.outcome());
        runtime.terminal().stdout("MATCHED_CONSTRAINT_ID=" + (c == null ? "" : c.recordId()));
        runtime.terminal().stdout("CONSTRAINT_EFFECT=" + (c == null ? "" : c.effect()));
        runtime.terminal().stdout("CONSTRAINT_TITLE=" + (c == null ? "" : c.title()));
        runtime.terminal().stdout("CONSTRAINT_RATIONALE=" + (c == null ? "" : c.rationale()));
        runtime.terminal().stdout("MATCHED_SCOPE=" + scope);
        runtime.terminal().stdout("REASON=" + result.message().replace('\n', ' '));
        return exit;
    }

    /**
     * Prints the answer for an action the guardrail did not allow without a matching constraint: the scope or profile
     * could not be judged, or the action belongs to another computer's owner.
     *
     * @param outcome the guardrail outcome to report
     * @param reason  why, as the guardrail or the path resolver said it
     * @return {@link ExitCodes#LOCAL_CONFIGURATION}, the same code a block exits with
     */
    private int refuse(ActionGuardrail.Outcome outcome, String reason) {
        runtime.terminal().stdout("ACTION_RESULT=" + outcome);
        runtime.terminal().stdout("MATCHED_SCOPE=" + scope);
        runtime.terminal().stdout("REASON=" + (reason == null ? "" : reason.replace('\n', ' ')));
        return ExitCodes.LOCAL_CONFIGURATION;
    }

    // endregion
}
