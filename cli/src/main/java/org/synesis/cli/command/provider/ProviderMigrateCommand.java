package org.synesis.cli.command.provider;

import java.util.concurrent.Callable;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.CommandModePolicy;
import org.synesis.cli.command.ErrorShape;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.workspace.migration.ProviderConfigMigrationService;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Runs the prepared provider MCP configuration migration workflow.
 */
@Command(name = "migrate", description = "Migrate supported provider configuration safely.", mixinStandardHelpOptions = true)
public final class ProviderMigrateCommand implements Callable<Integer> {

    // region Fields

    /**
     * The composed CLI runtime.
     */
    private final CliRuntime runtime;

    /**
     * Inspect provider migration state without changing files.
     */
    @Option(names = "--dry-run", description = "Inspect provider migration state without changing files.")
    private boolean dryRun;

    /**
     * Create an immutable provider migration plan.
     */
    @Option(names = "--prepare", description = "Create an immutable provider migration plan.")
    private boolean prepare;

    /**
     * Show a prepared plan by identifier.
     */
    @Option(names = "--show-plan", description = "Show a prepared plan by identifier.")
    private String showPlan;

    /**
     * Execute a prepared plan by identifier.
     */
    @Option(names = "--execute", description = "Execute a prepared plan by identifier.")
    private String execute;

    // endregion

    // region Constructors

    /**
     * Creates the command.
     *
     * @param runtime composed runtime
     */
    public ProviderMigrateCommand(CliRuntime runtime) {
        this.runtime = runtime;
    }

    // endregion

    // region Public methods

    /**
     * Executes the selected safe workflow.
     *
     * @return process exit code
     */
    @Override
    public Integer call() {
        if (CommandModePolicy.hasConflictingModes(dryRun, prepare, showPlan != null, execute != null)) {
            runtime.terminal().stderr("USAGE_ERROR=CONFLICTING_MODES");
            ErrorShape.print(runtime.terminal()::stderr, "CONFLICTING_MODES");
            return ExitCodes.USAGE;
        }
        try {
            var service = new ProviderConfigMigrationService();
            if (prepare) {
                var plan = service.prepare();
                runtime.terminal().stdout("PROVIDER_MIGRATION_RESULT=PLAN_PREPARED");
                runtime.terminal().stdout("PLAN_ID=" + plan.planId());
                return ExitCodes.OK;
            }
            if (showPlan != null) {
                var plan = service.load(showPlan);
                runtime.terminal().stdout("PROVIDER_MIGRATION_RESULT=PLAN");
                runtime.terminal().stdout("PLAN_ID=" + plan.planId());
                runtime.terminal().stdout("PROVIDERS_INSPECTED=" + plan.entries().size());
                return ExitCodes.OK;
            }
            if (execute != null) {
                var result = service.execute(service.load(execute));
                runtime.terminal().stdout("PROVIDER_MIGRATION_RESULT=" + result.outcome());
                runtime.terminal().stdout("BACKUPS_CREATED=" + result.backupsCreated());
                if (result.outcome() == ProviderConfigMigrationService.Outcome.STALE) {
                    ErrorShape.print(runtime.terminal()::stderr, "PROVIDER_MIGRATION_STALE");
                    return ExitCodes.LOCAL_CONFIGURATION;
                }
                return ExitCodes.OK;
            }
            var entries = service.inspect();
            runtime.terminal().stdout("PROVIDER_MIGRATION_RESULT=DRY_RUN");
            runtime.terminal().stdout("PROVIDERS_INSPECTED=" + entries.size());
            entries.forEach(entry -> runtime.terminal().stdout("PROVIDER_" + entry.provider().toUpperCase() + "=" + entry.outcome()));
            return ExitCodes.OK;
        } catch (Exception failure) {
            runtime.terminal().stderr("PROVIDER_MIGRATION_RESULT=REQUIRES_HUMAN_REVIEW");
            ErrorShape.print(runtime.terminal()::stderr, "PROVIDER_MIGRATION_REVIEW_REQUIRED");
            return ExitCodes.LOCAL_CONFIGURATION;
        }
    }

    // endregion
}
