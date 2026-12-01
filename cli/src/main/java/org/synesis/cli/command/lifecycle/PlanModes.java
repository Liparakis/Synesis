package org.synesis.cli.command.lifecycle;

import java.nio.file.Path;
import java.util.function.ToIntBiFunction;
import java.util.function.ToIntFunction;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.CommandModePolicy;
import org.synesis.cli.exit.ExitCodes;

/**
 * Picks the one mode of a lifecycle plan command: a dry run, preparing a plan, showing a stored plan, or executing it.
 * Exactly one mode must be chosen; more than one is a usage error and none is refused, because these commands never
 * change anything without a mode that says so.
 */
final class PlanModes {

    // region Constants

    /**
     * Usage error printed when more than one mode is chosen.
     */
    private static final String CONFLICTING_MODES = "USAGE_ERROR=CONFLICTING_MODES";

    /**
     * What follows the command's noun in the refusal printed when no mode is chosen.
     */
    private static final String NO_MODE = " execution is not available in this version without --dry-run, --prepare, --show-plan, or --execute.";

    /**
     * The project directory when none is given.
     */
    private static final String CURRENT_DIRECTORY = ".";

    // endregion

    // region Constructors

    /**
     * Prevents instances of this static helper.
     */
    private PlanModes() {
    }

    // endregion

    // region Package methods

    /**
     * Runs the chosen mode against the project directory.
     *
     * @param runtime   the CLI runtime, for the usage and refusal lines
     * @param noun      the command's noun at the start of the no-mode refusal, such as {@code Cleanup}
     * @param selection the modes and project as parsed
     * @param dryRun    prints what the command would do, changing nothing
     * @param prepare   builds and stores a plan
     * @param showPlan  prints a stored plan by its ID
     * @param execute   executes a stored plan by its ID
     * @return the mode's exit code, or the usage or configuration code when the modes are wrong
     */
    static int dispatch(CliRuntime runtime,
            String noun,
            Selection selection,
            ToIntFunction<Path> dryRun,
            ToIntFunction<Path> prepare,
            ToIntBiFunction<Path, String> showPlan,
            ToIntBiFunction<Path, String> execute) {
        if (CommandModePolicy.hasConflictingModes(selection.dryRun(), selection.prepare(), selection.showPlan() != null, selection.executePlan() != null)) {
            runtime.terminal().stderr(CONFLICTING_MODES);
            return ExitCodes.USAGE;
        }

        if (!selection.dryRun() && !selection.prepare() && selection.showPlan() == null && selection.executePlan() == null) {
            runtime.terminal().stderr(noun + NO_MODE);
            return ExitCodes.LOCAL_CONFIGURATION;
        }

        var controlRoot = Path.of(selection.project() != null ? selection.project() : CURRENT_DIRECTORY);
        if (selection.dryRun()) {
            return dryRun.applyAsInt(controlRoot);
        }

        if (selection.prepare()) {
            return prepare.applyAsInt(controlRoot);
        }

        if (selection.showPlan() != null) {
            return showPlan.applyAsInt(controlRoot, selection.showPlan());
        }

        return execute.applyAsInt(controlRoot, selection.executePlan());
    }

    // endregion

    // region Nested types

    /**
     * The mode options of one invocation, as picocli parsed them.
     *
     * @param dryRun      whether {@code --dry-run} was given
     * @param prepare     whether {@code --prepare} was given
     * @param showPlan    the {@code --show-plan} plan ID, or {@code null}
     * @param executePlan the {@code --execute} plan ID, or {@code null}
     * @param project     the {@code --project} directory, or {@code null} for the current one
     */
    record Selection(boolean dryRun, boolean prepare, String showPlan, String executePlan, String project) {
    }

    // endregion
}
