package org.synesis.cli.command;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.cli.command.CliHarness.Result;
import org.synesis.workspace.application.ProjectApplicationService;

/**
 * Records the mode handling of the lifecycle commands {@code cleanup}, {@code reconcile}, {@code repair}, {@code migrate} and {@code provider migrate}, which differ from each other in small ways.
 *
 * <p>These tests pin current behavior, including odd edges, so a refactor of the shared mode skeleton cannot change it unnoticed.</p>
 */
class LifecycleModeCharacterizationTest {

    // region Constants

    /**
     * The expectation of an empty stream.
     */
    private static final List<String> NONE = List.of();

    /**
     * The standard error of a command given conflicting modes.
     */
    private static final List<String> CONFLICT = List.of("USAGE_ERROR=CONFLICTING_MODES");

    // endregion

    // region Fields

    /**
     * The directory that holds the project and the profile.
     */
    @TempDir
    Path tmp;

    /**
     * The project root, as the path string the commands take.
     */
    private String project;

    // endregion

    // region Setup

    /**
     * Initializes a project in a fresh directory before each test.
     */
    @BeforeEach
    void initializeProject() throws Exception {
        var root = tmp.resolve("project");
        Files.createDirectories(root);
        new ProjectApplicationService().init(root);
        project = root.toString();
    }

    // endregion

    // region Helpers

    /**
     * Runs a CLI command against the test profile.
     */
    private Result run(String... arguments) {
        return CliHarness.run(tmp.resolve("profile"), arguments);
    }

    // endregion

    // region Tests

    /**
     * Proves that cleanup without a mode is refused on standard error with exit code 10.
     */
    @Test
    void cleanupWithoutAModeIsRefusedOnStderr() {
        run("cleanup").assertIs(10, NONE, List.of("Cleanup execution is not available in this version without --dry-run, --prepare, --show-plan, or --execute."));
    }

    /**
     * Proves that cleanup with two modes is a usage error.
     */
    @Test
    void cleanupRejectsConflictingModes() {
        run("cleanup", "--dry-run", "--prepare").assertIs(2, NONE, CONFLICT);
        run("cleanup", "--show-plan", "a", "--execute", "b").assertIs(2, NONE, CONFLICT);
    }

    /**
     * Proves the exact plain, JSON and verbose output of a cleanup dry run on a fresh project.
     */
    @Test
    void cleanupDryRunPlainJsonAndVerbose() {
        run("cleanup", "--dry-run", "--project", project).assertIs(0, List.of("CLEANUP_RESULT=DRY_RUN", "PROJECT=READY", "RESOURCES_DISCOVERED=0", "PROTECTED=0", "ACTIVE=0", "RECOVERABLE=0",
                "DIAGNOSTIC_RETAINED=0", "CLEANUP_ELIGIBLE=0", "ORPHANED=0", "ESTIMATED_RECLAIMABLE_BYTES=0", "MUTATIONS_PERFORMED=0", "NEXT_ACTION=review_with_verbose_output"), NONE);
        run("cleanup", "--dry-run", "--json", "--project", project).assertIs(0, List.of("~\\{\"cleanupResult\":\"DRY_RUN\",\"projectId\":\"" + CliHarness.UUID_SHAPE + "\",\"timestamp\":\\d+,\"discoveredCount\":0,"
                + "\"protectedCount\":0,\"activeCount\":0,\"recoverableCount\":0,\"diagnosticRetainedCount\":0,\"cleanupEligibleCount\":0,\"orphanedCount\":0,\"estimatedReclaimableBytes\":0,"
                + "\"diskBudgetWarning\":false,\"mutationsPerformed\":0,\"entries\":\\[]}"), NONE);
        run("cleanup", "--dry-run", "--verbose", "--project", project).assertIs(0, List.of("CLEANUP_RESULT=DRY_RUN", "~PROJECT_ID=" + CliHarness.UUID_SHAPE, "RESOURCES_DISCOVERED=0", "PROTECTED=0", "ACTIVE=0",
                "RECOVERABLE=0", "DIAGNOSTIC_RETAINED=0", "CLEANUP_ELIGIBLE=0", "ORPHANED=0", "ESTIMATED_RECLAIMABLE_BYTES=0", "DISK_BUDGET_WARNING=false", "MUTATIONS_PERFORMED=0", "--- ENTRIES ---"), NONE);
    }

    /**
     * Proves that a cleanup dry run outside a project reports BROKEN on standard output.
     */
    @Test
    void cleanupDryRunOnAnUninitializedDirectoryReportsBrokenOnStdout() {
        // Records current behavior: the failure is reported on stdout, not stderr
        run("cleanup", "--dry-run", "--project", tmp.toString()).assertIs(10, List.of("CLEANUP_RESULT=BROKEN"), NONE);
    }

    /**
     * Proves that a blank cleanup plan identifier counts as a mode and then fails to load a plan.
     */
    @Test
    void cleanupBlankPlanIdIsTreatedAsAModeAndFailsToLoad() {
        run("cleanup", "--show-plan", "", "--project", project).assertIs(10, NONE, List.of("Failed to load cleanup plan: Cleanup plan not found: "));
    }

    /**
     * Proves that reconcile without a mode is refused on standard error with exit code 10.
     */
    @Test
    void reconcileWithoutAModeIsRefusedOnStderr() {
        run("reconcile").assertIs(10, NONE, List.of("Reconciliation execution is not available in this version without --dry-run, --prepare, --show-plan, or --execute."));
    }

    /**
     * Proves that reconcile with two modes is a usage error.
     */
    @Test
    void reconcileRejectsConflictingModes() {
        run("reconcile", "--dry-run", "--prepare").assertIs(2, NONE, CONFLICT);
    }

    /**
     * Proves the exact plain and JSON output of a reconcile dry run on a fresh project.
     */
    @Test
    void reconcileDryRunPlainAndJson() {
        run("reconcile", "--dry-run", "--project", project).assertIs(0, List.of("RECONCILIATION_RESULT=DRY_RUN", "SESSIONS_INSPECTED=0", "ACTIVE=0", "SUSPECTED_STALE=0", "RECOVERY_ELIGIBLE=0", "AMBIGUOUS=0",
                "RECOVERABLE_INTEGRATIONS=0", "EXECUTABLE_ACTIONS=0", "MUTATIONS_PERFORMED=0", "NEXT_ACTION=prepare_reconciliation_plan"), NONE);
        run("reconcile", "--dry-run", "--json", "--project", project).assertIs(0, List.of("{\"reconciliationResult\":\"DRY_RUN\",\"sessionsInspected\":0,\"active\":0,\"suspectedStale\":0,"
                + "\"recoveryEligible\":0,\"ambiguous\":0,\"recoverableIntegrations\":0,\"executableActions\":0,\"mutationsPerformed\":0}"), NONE);
    }

    /**
     * Proves that a blank reconcile plan identifier counts as a mode and then fails to load a plan.
     */
    @Test
    void reconcileBlankPlanIdIsTreatedAsAModeAndFailsToLoad() {
        run("reconcile", "--show-plan", "", "--project", project).assertIs(10, NONE, List.of("Failed to load reconciliation plan: Reconciliation plan not found: "));
    }

    /**
     * Proves that repair without a mode runs the dry run instead of refusing.
     */
    @Test
    void repairWithoutAModeRunsTheDryRun() {
        // Records current behavior: unlike cleanup and reconcile, no mode is not refused; it runs the dry-run against the current directory
        var result = run("repair");
        assertEquals(0, result.exit());
        assertEquals(List.of(), result.stderr());
        assertEquals("REPAIR_DRY_RUN=COMPLETED", result.stdout().getFirst());
    }

    /**
     * Proves that repair with two modes is a usage error.
     */
    @Test
    void repairRejectsConflictingModes() {
        run("repair", "--dry-run", "--execute", "x").assertIs(2, NONE, CONFLICT);
        run("repair", "--rollback", "x", "--show-plan", "y").assertIs(2, NONE, CONFLICT);
    }

    /**
     * Proves the exact output of a repair dry run on a fresh project.
     */
    @Test
    void repairDryRunOnAFreshProject() {
        run("repair", "--dry-run", "--project", project).assertIs(0, List.of("REPAIR_DRY_RUN=COMPLETED", "FINDINGS=1", "REPAIR_CANDIDATES=0", "MUTATIONS_PERFORMED=0", "NEXT_ACTION=no_action"), NONE);
    }

    /**
     * Proves that a blank plan or execution identifier selects no repair mode and the dry run runs.
     */
    @Test
    void repairTreatsABlankModeValueAsNoModeAndRunsTheDryRun() {
        // Records current behavior: a blank plan or execution id selects the mode for conflict checking but is then ignored
        var dryRun = List.of("REPAIR_DRY_RUN=COMPLETED", "FINDINGS=1", "REPAIR_CANDIDATES=0", "MUTATIONS_PERFORMED=0", "NEXT_ACTION=no_action");
        run("repair", "--show-plan", "", "--project", project).assertIs(0, dryRun, NONE);
        run("repair", "--execute", "", "--project", project).assertIs(0, dryRun, NONE);
        run("repair", "--rollback", "", "--project", project).assertIs(0, dryRun, NONE);
    }

    /**
     * Proves that repair rejects the JSON option as a usage error.
     */
    @Test
    void repairHasNoJsonOption() {
        run("repair", "--json", "--project", project).assertIs(2, NONE, List.of("Usage error in 'repair'. Run 'synesis help' for valid commands and options."));
    }

    /**
     * Proves that migrate without a mode runs the dry run against the working directory, which is not an initialized
     * project.
     */
    @Test
    void migrateWithoutAModeRunsTheDryRunAgainstTheCurrentDirectory() {
        // The command takes no --project; the working directory of the test JVM is the cli module, which is not an initialized project
        var dryRun = List.of("PROJECT_MIGRATION_RESULT=DRY_RUN", "PROJECT_SCHEMA=-1", "PROJECT_MIGRATION_STATE=PROJECT_NOT_INITIALIZED");
        run("migrate").assertIs(0, dryRun, NONE);
        run("migrate", "--dry-run").assertIs(0, dryRun, NONE);
    }

    /**
     * Proves that migrate with two modes is a usage error.
     */
    @Test
    void migrateRejectsConflictingModes() {
        run("migrate", "--dry-run", "--prepare").assertIs(2, NONE, CONFLICT);
        run("migrate", "--show-plan", "a", "--execute", "b").assertIs(2, NONE, CONFLICT);
    }

    /**
     * Proves that a failing migrate plan or execution prints the human-review marker on standard error.
     */
    @Test
    void migrateFailuresPrintTheReviewMarkerOnStderr() {
        var review = List.of("PROJECT_MIGRATION_RESULT=REQUIRES_HUMAN_REVIEW");
        run("migrate", "--show-plan", "").assertIs(10, NONE, review);
        run("migrate", "--execute", "").assertIs(10, NONE, review);
    }

    /**
     * Proves that provider migrate without a mode runs the dry run and prints its result in the expected shape.
     */
    @Test
    void providerMigrateWithoutAModeRunsTheDryRun() {
        // The provider outcome depends on the configuration visible from the working directory, so only its shape is pinned
        var dryRun = List.of("PROVIDER_MIGRATION_RESULT=DRY_RUN", "PROVIDERS_INSPECTED=1", "~PROVIDER_CODEX=[A-Z_]+");
        run("provider", "migrate").assertIs(0, dryRun, NONE);
        run("provider", "migrate", "--dry-run").assertIs(0, dryRun, NONE);
    }

    /**
     * Proves that provider migrate with two modes is a usage error that carries the usage line and then the error
     * shape.
     */
    @Test
    void providerMigrateRejectsConflictingModes() {
        // The provider commands add ERROR/MESSAGE/FIX after the old line (ADR-0103 decision 1, additive)
        var conflict = List.of("USAGE_ERROR=CONFLICTING_MODES", "ERROR=CONFLICTING_MODES",
                "MESSAGE=Only one of --dry-run, --prepare, --show-plan and --execute can be given.", "FIX=repeat the command with one of them");
        run("provider", "migrate", "--dry-run", "--prepare").assertIs(2, NONE, conflict);
        run("provider", "migrate", "--show-plan", "a", "--execute", "b").assertIs(2, NONE, conflict);
    }

    /**
     * Proves that a failing provider migrate prints the human-review marker followed by the error shape.
     */
    @Test
    void providerMigrateFailuresPrintTheReviewMarkerOnStderr() {
        run("provider", "migrate", "--show-plan", "").assertIs(10, NONE, List.of("PROVIDER_MIGRATION_RESULT=REQUIRES_HUMAN_REVIEW",
                "ERROR=PROVIDER_MIGRATION_REVIEW_REQUIRED", "MESSAGE=Provider configuration could not be migrated safely.",
                "FIX=run 'synesis provider migrate --dry-run' and read each provider it flags"));
    }

    // endregion
}
