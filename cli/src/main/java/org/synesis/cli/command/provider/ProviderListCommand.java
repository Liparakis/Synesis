package org.synesis.cli.command.provider;

import java.nio.file.Path;
import java.util.concurrent.Callable;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.ProjectOptions;
import org.synesis.cli.exit.ExitCodes;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Lists implemented project-local providers.
 */
@Command(name = "list", description = "List provider integrations.", mixinStandardHelpOptions = true)
public final class ProviderListCommand implements Callable<Integer> {

    // region Fields

    /**
     * The composed CLI runtime.
     */
    private final CliRuntime runtime;

    /**
     * Project directory.
     */
    @Option(names = "--project", description = "Project directory.")
    private String project;

    // endregion

    // region Constructors

    /**
     * Creates the command.
     *
     * @param runtime composed runtime
     */
    public ProviderListCommand(CliRuntime runtime) {
        this.runtime = runtime;
    }

    // endregion

    // region Public methods

    /**
     * Lists providers.
     *
     * @return exit code
     */
    @Override
    public Integer call() {
        try {
            var location = ProjectOptions.locate(runtime, project);
            var rows = runtime.providerService().list(location);
            runtime.terminal().stdout("PROVIDER_COUNT=" + rows.size());
            for (int i = 0; i < rows.size(); i++) {
                var row = rows.get(i);
                runtime.terminal().stdout("PROVIDER_" + (i + 1) + "_ID=" + row.id());
                runtime.terminal().stdout("PROVIDER_" + (i + 1) + "_SUPPORT_LEVEL=" + row.supportLevel());
                runtime.terminal().stdout("PROVIDER_" + (i + 1) + "_STATUS=" + row.status());
            }
            return ExitCodes.OK;
        } catch (Exception failure) {
            return ProjectOptions.refuse(runtime, failure);
        }
    }

    // endregion
}
