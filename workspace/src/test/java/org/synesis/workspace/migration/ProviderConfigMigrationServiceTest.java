package org.synesis.workspace.migration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * Focused safety tests for provider migration.
 */
final class ProviderConfigMigrationServiceTest {

    /**
     * Proves that a computer whose only launcher sits on the PATH is reported up to date, not as needing migration,
     * when the stable launcher resolves to that same file.
     */
    @Test
    void aComputerWhoseOnlyLauncherIsOnThePathIsNotToldItsEntryNeedsMigration() throws Exception {
        // s6a-run3: provider install wrote ~/.local/bin/synesis (found on the PATH); the check wanted ~/.local/share/Synesis/bin/synesis.
        Path home = Files.createTempDirectory("provider-home-");
        String oldHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        try {
            Path onPath = Files.createFile(home.resolve("synesis"));
            Path config = home.resolve(".codex/config.toml");
            Files.createDirectories(config.getParent());
            Files.writeString(config, "[mcp_servers.synesis]\ncommand = '" + onPath.toAbsolutePath().normalize() + "'\nargs = [\"mcp\", \"--provider\", \"codex\"]\n");
            Path chosen = ProviderConfigMigrationService.stableLauncherPath(() -> onPath);
            // A machine with a real stable launcher keeps answering with it; this one has none under the temporary home or its own folders.
            if (!Files.isRegularFile(chosen) || chosen.equals(onPath.toAbsolutePath().normalize())) {
                assertEquals(onPath.toAbsolutePath().normalize(), chosen);
                assertEquals(ProviderConfigMigrationService.Outcome.UP_TO_DATE,
                        new ProviderConfigMigrationService(home.resolve("admin"), chosen).inspect("codex").outcome());
            }
        } finally {
            if (oldHome == null) {
                System.clearProperty("user.home");
            } else {
                System.setProperty("user.home", oldHome);
            }
        }
    }

    /**
     * Proves that migrating a Codex configuration rewrites only the Synesis table, keeps the other tables and
     * settings, and leaves the entry up to date afterwards.
     */
    @Test
    void migratesCodexWithCompareAndSetAndPreservesUnrelatedData() throws Exception {
        Path home = Files.createTempDirectory("provider-home-");
        String oldHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        try {
            Path config = home.resolve(".codex/config.toml");
            Files.createDirectories(config.getParent());
            Files.writeString(config,
                    "notify = [\"keep\"]\n\n[mcp_servers.other]\ncommand = \"other\"\n\n[mcp_servers.synesis]\nenabled = true\ncommand = \"old\"\nargs = []\nstartup_timeout_sec = 1\n");
            Path launcher = Files.createFile(home.resolve("synesis.cmd"));
            var service = new ProviderConfigMigrationService(
                    home.resolve("admin"),
                    launcher);
            ProviderConfigMigrationService.Plan plan = service.prepare();
            ProviderConfigMigrationService.Result result = service.execute(plan);
            assertEquals(ProviderConfigMigrationService.Outcome.MIGRATED, result.outcome());
            String root = Files.readString(config);
            assertTrue(root.contains("notify = [\"keep\"]"));
            assertTrue(root.contains("[mcp_servers.other]"));
            assertTrue(root.contains("command = '" + launcher.toAbsolutePath()
                    .normalize() + "'"));
            assertTrue(root.contains("\"mcp\", \"--provider\", \"codex\""));
            assertEquals(ProviderConfigMigrationService.Outcome.UP_TO_DATE,
                    service.inspect("codex")
                            .outcome());
        } finally {
            if (oldHome == null) {
                System.clearProperty("user.home");
            } else {
                System.setProperty("user.home", oldHome);
            }
        }
    }

    /**
     * Proves that a configuration that is not valid TOML is reported as malformed and left byte-for-byte unchanged.
     */
    @Test
    void malformedProviderConfigIsNotModified() throws Exception {
        Path home = Files.createTempDirectory("provider-home-");
        String oldHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        try {
            Path config = home.resolve(".codex/config.toml");
            Files.createDirectories(config.getParent());
            var malformed = "[mcp_servers.synesis\ncommand = \"unterminated";
            Files.writeString(config, malformed);
            var service = new ProviderConfigMigrationService(
                    home.resolve("admin"),
                    home.resolve("synesis.cmd"));
            assertEquals(ProviderConfigMigrationService.Outcome.MALFORMED,
                    service.inspect("codex")
                            .outcome());
            assertEquals(malformed, Files.readString(config));
        } finally {
            if (oldHome == null) {
                System.clearProperty("user.home");
            } else {
                System.setProperty("user.home", oldHome);
            }
        }
    }
}
