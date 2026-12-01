package org.synesis.workspace.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies that a requested plan id can name only a file in the plans directory.
 */
class AdministrativePlanFilesTest {

    /**
     * Proves a plan id that climbs out of the plans directory is reported as not found even when the target file exists.
     */
    @Test
    void planIdThatLeavesThePlansDirectoryIsNotFound(@TempDir Path temp) throws Exception {
        var plans = Files.createDirectories(temp.resolve("plans"));
        Files.writeString(temp.resolve("escape.json"), "{}");

        var failure = assertThrows(IOException.class, () -> AdministrativePlanFiles.<Map<String, Object>>load(
                temp, plans, "Cleanup", "../escape", raw -> Map.of(), plan -> plan));

        assertEquals("Cleanup plan not found: ../escape", failure.getMessage());
    }
}
