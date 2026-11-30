package org.synesis.cli.command;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.Callable;

import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.ProjectOptions;
import org.synesis.cli.exit.ExitCodes;

import org.synesis.projectrecord.domain.ProjectConstraint;

import org.synesis.workspace.application.constraint.ConstraintApplicationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.ProjectApplicationService;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Creates a signed typed project constraint.
 */
@Command(name = "create", description = "Create a project constraint.", mixinStandardHelpOptions = true)
@SuppressWarnings("DuplicatedCode")
public final class ConstraintCreateCommand implements Callable<Integer> {

    // region Fields

    /**
     * The composed CLI runtime.
     */
    private final CliRuntime runtime;

    /**
     * Short constraint title.
     */
    @Option(names = "--title", required = true, description = "Short constraint title.")
    private String title;

    /**
     * Reason the constraint exists.
     */
    @Option(names = "--rationale", required = true, description = "Reason the constraint exists.")
    private String rationale;

    /**
     * Repository-relative path or pattern covered, such as src/protocol/**.
     */
    @Option(names = "--scope", required = true, description = "Repository-relative path or pattern covered, such as src/protocol/**.")
    private String scope;

    /**
     * Effect on matching actions: block or warn (default: block).
     */
    @Option(names = "--effect", defaultValue = "block", description = "Effect on matching actions: block or warn (default: block).")
    private String effect;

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
    public ConstraintCreateCommand(CliRuntime runtime) {
        this.runtime = runtime;
    }

    // endregion

    // region Public methods

    /**
     * Creates a constraint.
     *
     * @return stable exit code
     */
    @Override
    public Integer call() {
        try {
            var location = ProjectOptions.locate(runtime, project, profile);
            ProjectConstraint.Effect parsed = "warn".equalsIgnoreCase(effect) ? ProjectConstraint.Effect.WARN : ProjectConstraint.Effect.BLOCK;
            var result = runtime.constraintService().create(location, title, rationale, scope, parsed);
            runtime.terminal().stdout("PROJECT_ID=" + result.projectId());
            runtime.terminal().stdout("RECORD_ID=" + result.recordId());
            runtime.terminal().stdout("DIGEST=" + result.digest());
            runtime.terminal().stdout("STATUS=" + result.status());
            runtime.terminal().stdout("CONSTRAINT_EFFECT=" + result.effect());
            runtime.terminal().stdout("CONSTRAINT_SCOPE=" + result.scope());
            runtime.terminal().stdout("SIGNATURE_VALID=true");
            return ExitCodes.OK;
        } catch (ConstraintApplicationService.ApplicationException failure) {
            runtime.terminal().stderr("ERROR=" + failure.code());
            return ExitCodes.LOCAL_CONFIGURATION;
        } catch (ProjectApplicationService.ProjectApplicationException failure) {
            runtime.terminal().stderr("ERROR=" + failure.code());
            return ExitCodes.LOCAL_CONFIGURATION;
        } catch (RuntimeException failure) {
            runtime.terminal().stderr("ERROR=RECORD_INVALID");
            return ExitCodes.LOCAL_CONFIGURATION;
        } catch (IOException e) {
            runtime.terminal().stderr("ERROR=PROJECT_STORAGE_FAILED");
            return ExitCodes.LOCAL_CONFIGURATION;
        }
    }

    // endregion
}
