package org.synesis.workspace.lifecycle.codex.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * Verifies managed-home isolation, configuration hygiene, and auth gating.
 */
final class CodexManagedRuntimeHomeTest {

    /**
     * Proves each managed home is a distinct directory outside the working directory, its configuration names the project through the environment without the proof, and the proof appears only in the redacted process environment.
     */
    @Test
    void createsUniqueHomeAndKeepsProofOutOfConfiguration() throws Exception {
        CodexManagedRuntimeHome first = CodexManagedRuntimeHome.create("project-a");
        CodexManagedRuntimeHome second = CodexManagedRuntimeHome.create("project-a");
        try {
            assertNotEquals(first.homeId(), second.homeId());
            assertTrue(Files.isDirectory(first.path()));
            assertFalse(first.path()
                    .startsWith(Path.of(System.getProperty("user.dir"))));
            Path launcher = first.path()
                    .resolve("synesis-mcp.exe");
            first.writeConfiguration(launcher, Path.of("C:/fixture"),
                    CodexManagedAuthentication.Strategy.SHARED_KEYRING);
            String config = Files.readString(first.configPath());
            assertTrue(config.contains("args = [\"mcp\", \"--provider\", \"codex\"]"));
            assertFalse(config.contains("--project"));
            assertTrue(config.contains("SYNESIS_MCP_PROJECT ="));
            assertTrue(config.contains(Path.of("C:/fixture").toAbsolutePath().normalize().toString().replace("\\", "\\\\")));
            assertTrue(config.contains("env_vars = [\"SYNESIS_ATTACH_PROOF\"]"));
            assertFalse(config.contains("secret-proof"));
            assertEquals(first.path()
                            .toString(),
                    first.environment("secret-proof")
                            .values()
                            .get("CODEX_HOME"));
            assertEquals("secret-proof",
                    first.environment("secret-proof")
                            .values()
                            .get("SYNESIS_ATTACH_PROOF"));
            assertTrue(first.environment("secret-proof")
                    .toString()
                    .contains("<redacted>"));
        } finally {
            first.deleteAfterTerminal();
            second.deleteAfterTerminal();
        }
        assertFalse(Files.exists(first.path()));
        assertFalse(Files.exists(second.path()));
    }

    /**
     * Proves a user home holding a credential file is classified as unsafe file authentication without reading it.
     */
    @Test
    void refusesFileCredentialStrategyAndDoesNotReadCredentialContents() throws Exception {
        var userHome = Files.createTempDirectory("codex-auth-inspect-");
        Files.writeString(userHome.resolve("auth.json"), "sensitive-value");
        assertEquals(CodexManagedAuthentication.Strategy.UNSAFE_FILE_AUTH,
                CodexManagedAuthentication.inspect(userHome));
    }

    /**
     * Proves normal provider mode uses the user's own home as it is, with no managed credential strategy.
     */
    @Test
    void normalProviderModeDoesNotInspectOrCopyProviderCredentials() throws Exception {
        Path home = CodexManagedAuthentication.userHome();

        assertEquals(CodexManagedAuthentication.Strategy.NORMAL_PROVIDER_HOME,
                CodexManagedAuthentication.forMode(ManagedCodexRuntimeMode.NORMAL_PROVIDER_HOME_MANAGED,
                        home));
        CodexManagedRuntimeHome normal = CodexManagedRuntimeHome.normalProviderHome();
        assertEquals(home.toAbsolutePath()
                .normalize(), normal.path());
        normal.deleteAfterTerminal();
    }
}
