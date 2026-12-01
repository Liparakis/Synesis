package org.synesis.workspace.test;

import java.nio.file.Files;
import java.nio.file.Path;

import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.provider.ProviderApplicationService;

/**
 * Installs real project provider integrations for tests that exercise agent admission or workspace
 * readiness.
 */
public final class ProviderTestSupport {

    // region Constants

    /**
     * The system property that holds the isolated home directory shared by every test of one JVM.
     */
    private static final String ISOLATED_HOME = "synesis.test.provider.home";

    /**
     * The system property that holds the placeholder launcher created for the CLI.
     */
    private static final String TEST_LAUNCHER = "synesis.test.launcher";

    /**
     * The system property that holds the placeholder launcher created for the MCP server.
     */
    private static final String TEST_MCP_LAUNCHER = "synesis.test.mcp.launcher";

    // endregion

    // region Installation

    /**
     * Not instantiable: this class only holds static helpers.
     */
    private ProviderTestSupport() {
    }

    /**
     * Installs one provider while isolating provider-global configuration from the developer's real
     * home directory.
     *
     * @param location initialized project location
     * @param provider canonical provider identifier
     * @throws Exception when the normal provider install cannot complete
     */
    public static void install(ProjectLocation location, String provider) throws Exception {
        isolateHome();
        ProviderApplicationService.ProviderResult result = new ProviderApplicationService().install(location, provider);
        if (result.exitCode() != 0 || !"BOUND".equals(result.values().get("SESSION_BINDING"))) {
            throw new IllegalStateException("Provider test installation did not bind a session: " + result.values());
        }
    }

    // endregion

    // region Helpers

    /**
     * Points {@code user.home} and the launcher properties at throwaway locations so that provider installs never
     * touch the developer's real files.
     */
    private static void isolateHome() throws Exception {
        String isolatedHome = System.getProperty(ISOLATED_HOME);
        if (isolatedHome == null) {
            Path home = Files.createTempDirectory("synesis-provider-test-home-");
            isolatedHome = home.toString();
            System.setProperty(ISOLATED_HOME, isolatedHome);
        }
        System.setProperty("user.home", isolatedHome);
        ensureLauncher("synesis.launcher", TEST_LAUNCHER);
        ensureLauncher("synesis.mcp.launcher", TEST_MCP_LAUNCHER);
    }

    /**
     * Makes sure {@code property} names an existing launcher file, creating a placeholder one when it does not.
     */
    private static void ensureLauncher(String property, String testProperty) throws Exception {
        String configured = System.getProperty(property);
        if (configured != null && Files.isRegularFile(Path.of(configured))) {
            return;
        }
        String existing = System.getProperty(testProperty);
        if (existing == null || !Files.isRegularFile(Path.of(existing))) {
            existing = Files.createTempFile(testProperty, ".launcher").toString();
            System.setProperty(testProperty, existing);
        }
        System.setProperty(property, existing);
    }

    // endregion
}
