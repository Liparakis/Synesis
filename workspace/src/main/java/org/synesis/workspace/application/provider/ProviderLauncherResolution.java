package org.synesis.workspace.application.provider;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Decides which Synesis executable provider hooks and MCP entries invoke. A launcher on the
 * {@code PATH} wins, then an explicitly configured one, then the per-user install location, and the
 * Windows native launcher is preferred over the script of the same name. An MCP entry runs the same
 * build as the hooks, so one agent never talks to two versions. The answer is written into
 * files outside the repository, so it must not depend on the caller's working directory. It is
 * separate from {@link ProviderApplicationService} so the search order can be read and tested on
 * its own.
 */
final class ProviderLauncherResolution {

    // region Constants

    /**
     * The Windows native CLI launcher.
     */
    private static final String NATIVE_LAUNCHER = "synesis.exe";

    /**
     * The Windows script CLI launcher, which installations before the native one have.
     */
    private static final String SCRIPT_LAUNCHER = "synesis.cmd";

    /**
     * The CLI launcher on every other platform.
     */
    private static final String UNIX_LAUNCHER = "synesis";

    /**
     * The Windows native MCP launcher.
     */
    private static final String WINDOWS_MCP_LAUNCHER = "synesis-mcp.exe";

    /**
     * The MCP launcher on every other platform.
     */
    private static final String UNIX_MCP_LAUNCHER = "synesis-mcp";

    /**
     * The system property that configures the CLI launcher; the {@link #LAUNCHER_ENVIRONMENT} variable is its default.
     */
    private static final String LAUNCHER_PROPERTY = "synesis.launcher";

    /**
     * The environment variable that configures the CLI launcher.
     */
    private static final String LAUNCHER_ENVIRONMENT = "SYNESIS_LAUNCHER";

    /**
     * The system property that configures the MCP launcher; the {@link #MCP_LAUNCHER_ENVIRONMENT} variable is its
     * default.
     */
    private static final String MCP_LAUNCHER_PROPERTY = "synesis.mcp.launcher";

    /**
     * The environment variable that configures the MCP launcher.
     */
    private static final String MCP_LAUNCHER_ENVIRONMENT = "SYNESIS_MCP_LAUNCHER";

    // endregion

    // region Constructors

    /**
     * Not instantiable: every operation is static.
     */
    private ProviderLauncherResolution() {
    }

    // endregion

    // region Resolution

    /**
     * Resolves the CLI launcher provider hooks run: the first on {@code PATH}, else a configured one that exists, else
     * the per-user install's.
     *
     * @return absolute launcher path, which may not exist when nothing is installed
     */
    static Path launcher() {
        var windows = isWindows();
        var path = System.getenv("PATH");
        if (path != null) {
            for (var entry : path.split(File.pathSeparator)) {
                if (entry.isBlank()) {
                    continue;
                }

                var candidate = launcherIn(Path.of(entry), windows);
                if (candidate != null) {
                    return candidate;
                }
            }
        }

        var configured = existing(System.getProperty(LAUNCHER_PROPERTY, System.getenv(LAUNCHER_ENVIRONMENT)));
        if (configured != null) {
            return configured;
        }

        var installed = launcherIn(stableLauncher(SCRIPT_LAUNCHER).getParent(), windows);
        return installed != null ? installed : stableLauncher(windows ? SCRIPT_LAUNCHER : UNIX_LAUNCHER);
    }

    /**
     * Returns the launcher a provider hook should run from one directory, or {@code null} when the
     * directory has none.
     *
     * <p>On Windows the native launcher is preferred over the script of the same name: a hook runs
     * on every intercepted edit, and the script starts two shells and a PowerShell host before the
     * runtime. The script remains the answer for installations that predate the native launcher.</p>
     *
     * @param directory directory that may hold Synesis launchers
     * @param windows   whether Windows launcher names apply
     * @return absolute launcher path, or {@code null}
     */
    static Path launcherIn(Path directory, boolean windows) {
        for (var name : windows ? List.of(NATIVE_LAUNCHER, SCRIPT_LAUNCHER) : List.of(UNIX_LAUNCHER)) {
            var candidate = directory.resolve(name).toAbsolutePath().normalize();
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }

        return null;
    }

    /**
     * Resolves the MCP launcher of the build the provider hooks run, from {@link #launcher()}: the native stdio MCP
     * launcher beside it when that build has one, otherwise the CLI launcher itself (a development build).
     *
     * @return native MCP launcher or development fallback
     */
    static Path mcpLauncherPath() {
        return mcpLauncher(launcher(), System.getProperty(MCP_LAUNCHER_PROPERTY, System.getenv(MCP_LAUNCHER_ENVIRONMENT)), isWindows());
    }

    /**
     * Returns the MCP launcher for the build whose CLI launcher is {@code cli}, unless one is configured.
     *
     * <p>The installed launcher is not preferred over {@code cli}: it starts whichever version is activated, so a
     * build run from {@code PATH} had its hooks on itself and its agents' MCP servers on the installed, older build.
     * That older server could not read an entry type the newer build wrote and failed every call (PC + VM run,
     * 2026-10-18, ADR-0098 step 5 designer item 23).</p>
     *
     * @param cli        the CLI launcher the hooks run
     * @param configured explicitly configured MCP launcher, or {@code null}
     * @param windows    whether Windows launcher names apply
     * @return absolute MCP launcher
     */
    static Path mcpLauncher(Path cli, String configured, boolean windows) {
        var configuredPath = existing(configured);
        if (configuredPath != null) {
            return configuredPath;
        }

        var executable = windows ? WINDOWS_MCP_LAUNCHER : UNIX_MCP_LAUNCHER;
        var candidate = cli.getParent() == null ? Path.of(executable) : cli.getParent().resolve(executable);
        return Files.isRegularFile(candidate) ? candidate.toAbsolutePath().normalize() : cli;
    }

    // endregion

    // region Helpers

    /**
     * Turns a configured launcher into a path when it names an existing file.
     *
     * @param configured configured path text, or {@code null}
     * @return absolute path, or {@code null} when absent or not a file
     */
    private static Path existing(String configured) {
        if (configured == null) {
            return null;
        }

        var path = Path.of(configured);
        return Files.isRegularFile(path) ? path.toAbsolutePath().normalize() : null;
    }

    /**
     * Whether this computer runs Windows.
     *
     * @return whether Windows launcher names apply
     */
    private static boolean isWindows() {
        return osName().contains("win");
    }

    /**
     * The lower-case operating system name.
     *
     * @return the name, empty when unknown
     */
    private static String osName() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    }

    /**
     * The per-user install location of one launcher: under {@code LOCALAPPDATA} on Windows, Application Support on
     * macOS, and {@code XDG_DATA_HOME} elsewhere.
     *
     * @param executable the launcher's file name
     * @return the absolute path, which may not exist
     */
    private static Path stableLauncher(String executable) {
        String base;
        if (isWindows()) {
            base = System.getenv("LOCALAPPDATA");
            if (base == null || base.isBlank()) {
                base = Path.of(System.getProperty("user.home"), "AppData", "Local").toString();
            }
        } else if (osName().contains("mac")) {
            base = Path.of(System.getProperty("user.home"), "Library", "Application Support").toString();
        } else {
            base = System.getenv("XDG_DATA_HOME");
            if (base == null || base.isBlank()) {
                base = Path.of(System.getProperty("user.home"), ".local", "share").toString();
            }
        }
        return Path.of(base, "Synesis", "bin", executable).toAbsolutePath().normalize();
    }

    // endregion
}
