package org.synesis.projectrecord.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies strict local project configuration persistence and allowlisting.
 */
final class ProjectConfigTest {

    /**
     * A saved configuration loads back unchanged, and an unknown key fails the load.
     *
     * @param directory configuration directory
     * @throws Exception if saving or loading fails unexpectedly
     */
    @Test
    void persistsAllowlistAndRejectsUnknownKeys(@TempDir Path directory) throws Exception {
        var peer = "sl1-" + "a".repeat(64);
        var config = new ProjectConfig(UUID.randomUUID(), Set.of(peer));
        var path = directory.resolve("project.conf");
        config.save(path);
        var loaded = ProjectConfig.load(path);
        assertEquals(config.projectId(), loaded.projectId());
        assertEquals(Set.of(peer), loaded.peerNodeIds());
        Files.writeString(path, "projectId=" + config.projectId() + "\nunknown=value\n");
        assertThrows(IOException.class, () -> ProjectConfig.load(path));
    }
}
