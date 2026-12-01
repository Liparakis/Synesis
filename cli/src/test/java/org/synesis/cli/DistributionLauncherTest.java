package org.synesis.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Verifies the generated platform launcher smoke path.
 */
@Timeout(45)
public final class DistributionLauncherTest {

    // region Helpers

    /**
     * Locates the generated platform launcher of the installed distribution, whether Gradle runs from the module or the
     * repository root.
     */
    public static Path launcher() {
        var executable = isWindows() ? "synesis.bat" : "synesis";
        var local = Path.of("build", "install", "synesis", "bin", executable);
        return Files.exists(local) ? local.toAbsolutePath() : Path.of("cli").resolve(local).toAbsolutePath();
    }

    /**
     * Starts the launcher with a profile directory and arguments, quoting arguments that cmd.exe would otherwise
     * interpret on Windows.
     */
    public static Process start(Path launcher, Path profile, String... arguments) throws IOException {
        var command = new java.util.ArrayList<String>();
        if (isWindows()) {
            command.add("cmd.exe");
            command.add("/c");
        }
        command.add(launcher.toString());
        for (String argument : arguments) {
            command.add(isWindows() && argument.matches(".*[&*].*") ? "\"" + argument + "\"" : argument);
        }
        var builder = new ProcessBuilder(command);
        builder.environment().put("SYNESIS_LINK_PROFILE", profile.toString());
        builder.redirectErrorStream(true);
        return builder.start();
    }

    /**
     * Tells whether the tests run on Windows, where the launcher is a batch file.
     */
    private static boolean isWindows() {
        return System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win");
    }

    /**
     * Reads everything the process printed, standard error included.
     */
    public static String output(Process process) throws IOException {
        return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    // endregion

    // region Tests

    /**
     * Proves that the generated launcher prints usage, a version that matches the embedded one, and a node identity.
     */
    @Test
    void generatedLauncherSupportsHelpVersionAndIdentity() throws Exception {
        var profile = Files.createTempDirectory("synesis-launcher-profile");
        var launcher = launcher();
        var help = start(launcher, profile, "--help");
        assertEquals(0, help.waitFor());
        assertTrue(output(help).contains("Usage: synesis"));

        var version = start(launcher, profile, "--version");
        assertEquals(0, version.waitFor());
        var rootVersion = output(version);
        var versionDetails = start(launcher, profile, "version");
        assertEquals(0, versionDetails.waitFor());
        var embeddedVersion = output(versionDetails).lines().filter(line -> line.startsWith("SYNESIS_VERSION=")).findFirst().orElseThrow().substring("SYNESIS_VERSION=".length());
        assertTrue(rootVersion.contains("synesis " + embeddedVersion));

        var identity = start(launcher, profile, "identity", "show");
        assertEquals(0, identity.waitFor());
        assertTrue(output(identity).contains("NODE_ID=sl1-"));
    }

    // endregion
}
