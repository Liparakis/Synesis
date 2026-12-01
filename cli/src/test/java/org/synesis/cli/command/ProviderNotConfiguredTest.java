package org.synesis.cli.command;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Records how the provider commands report a directory that is not an initialized project.
 */
class ProviderNotConfiguredTest {

    // region Constants

    /**
     * The error shape every project-bound provider command prints for a directory that is not an initialized project.
     */
    private static final List<String> NOT_CONFIGURED = CliHarness.shaped("PROJECT_NOT_CONFIGURED");

    // endregion

    // region Fields

    /**
     * The directory that holds the empty project and the profile of each test.
     */
    @TempDir
    Path tmp;

    // endregion

    // region Tests

    /**
     * Proves that list, install, status and uninstall each refuse an uninitialized project with PROJECT_NOT_CONFIGURED.
     */
    @Test
    void everyProjectBoundProviderCommandReportsProjectNotConfigured() throws Exception {
        var empty = Files.createDirectories(tmp.resolve("empty"));
        var profile = tmp.resolve("profile");
        for (String[] command : new String[][]{{"provider", "list"}, {"provider", "install", "codex"}, {"provider", "status", "codex"}, {"provider", "uninstall", "codex"}}) {
            var arguments = Stream.concat(Arrays.stream(command), Stream.of("--project", empty.toString())).toArray(String[]::new);
            CliHarness.run(profile, arguments).assertIs(10, List.of(), NOT_CONFIGURED);
        }
    }

    /**
     * Proves that a global uninstall combined with a project option is refused as a conflicting uninstall scope.
     */
    @Test
    void globalUninstallConflictsWithAProjectOption() throws Exception {
        var empty = Files.createDirectories(tmp.resolve("empty"));
        CliHarness.run(tmp.resolve("profile"), "provider", "uninstall", "codex", "--global", "--project", empty.toString()).assertIs(2, List.of(), CliHarness.shaped("CONFLICTING_UNINSTALL_SCOPE"));
    }

    // endregion
}
