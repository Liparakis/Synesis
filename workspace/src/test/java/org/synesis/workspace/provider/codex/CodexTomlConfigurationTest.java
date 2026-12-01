package org.synesis.workspace.provider.codex;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies that the Codex TOML editor changes only the Synesis table.
 */
final class CodexTomlConfigurationTest {

    /**
     * Proves that upserting the Synesis table leaves every other line byte-for-byte intact even when the file mixes
     * LF and CRLF newlines.
     */
    @Test
    void replacesOnlyTheSynesisTableInAFileThatMixesNewlines(@TempDir Path home) throws Exception {
        var config = home.resolve("config.toml");
        // Offsets used to assume one newline width for the whole file, so a mixed file was cut in the wrong places
        var before = "model = 'o3'\r\n# note\n[profiles.a]\r\nx = 1\n[mcp_servers.synesis]\r\ncommand = 'old'\r\nkeep = true\n[after]\nz = 2\n";
        Files.writeString(config, before);

        var result = CodexTomlConfiguration.upsert(config, null);

        var after = Files.readString(config);
        assertEquals(CodexTomlConfiguration.Outcome.UP_TO_DATE, result.outcome());
        assertTrue(after.startsWith("model = 'o3'\r\n# note\n[profiles.a]\r\nx = 1\n[mcp_servers.synesis]"), after);
        assertTrue(after.contains("keep = true"), after);
        assertTrue(after.endsWith("[after]\nz = 2\n"), after);
    }
}
