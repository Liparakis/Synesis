package org.synesis.workspace.lifecycle.repair;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.infrastructure.digest.Sha256;
import org.synesis.workspace.lifecycle.ProjectAdministrativeLayout;

/**
 * Exercises backing up several files under one execution and rolling them back.
 */
class RepairBackupServiceTest {

    // region Tests

    /**
     * Proves two files backed up under one execution id are both restored to their original content by one rollback.
     */
    @Test
    void rollbackRestoresEveryFileBackedUpUnderOneExecution(@TempDir Path tempDir) throws Exception {
        Path root = initialized(tempDir);
        Path admin = ProjectAdministrativeLayout.adminDirectory(root);
        var first = admin.resolve("first.lock");
        var second = admin.resolve("second.lock");
        Files.writeString(first, "first-original");
        Files.writeString(second, "second-original");
        var service = new RepairBackupService();

        service.createBackup(root, "exec-1", first);
        service.createBackup(root, "exec-1", second);
        Files.writeString(first, "first-changed");
        Files.writeString(second, "second-changed");
        service.rollbackExecution(root, "exec-1");

        assertEquals("first-original", Files.readString(first));
        assertEquals("second-original", Files.readString(second));
    }

    /**
     * Proves an execution id that climbs out of the backup directory is refused as having no manifest.
     */
    @Test
    void rollbackRefusesAnExecutionIdThatIsAPath(@TempDir Path tempDir) throws Exception {
        Path root = initialized(tempDir);

        IOException refused = assertThrows(IOException.class, () -> new RepairBackupService().rollbackExecution(root, "../x"));

        assertEquals("Backup manifest not found for execution: ../x", refused.getMessage());
    }

    /**
     * Proves a manifest in the older single-file format is still honoured and restores its one file.
     */
    @Test
    void rollbackStillRestoresTheOneFileOfALegacyManifest(@TempDir Path tempDir) throws Exception {
        Path root = initialized(tempDir);
        Path target = ProjectAdministrativeLayout.adminDirectory(root).resolve("legacy.lock");
        Files.writeString(target, "legacy-changed");
        Path backupDir = ProjectAdministrativeLayout.repairBackups(root, "exec-legacy");
        Files.createDirectories(backupDir);
        var backup = backupDir.resolve("legacy.lock.bak");
        Files.writeString(backup, "legacy-original");
        Files.writeString(backupDir.resolve("manifest.json"), "{\"executionId\":\"exec-legacy\",\"originalPath\":" + json(target) + ",\"backupPath\":" + json(backup)
                + ",\"contentHash\":\"" + Sha256.hex(backup) + "\"}");

        new RepairBackupService().rollbackExecution(root, "exec-legacy");

        assertEquals("legacy-original", Files.readString(target));
    }

    // endregion

    // region Helpers

    /**
     * Renders the absolute normalised path as a JSON string with escaped backslashes.
     */
    private static String json(Path path) {
        return "\"" + path.toAbsolutePath().normalize().toString().replace("\\", "\\\\") + "\"";
    }

    /**
     * Initialises a project at the directory and creates its administrative directory.
     */
    private static Path initialized(Path tempDir) throws Exception {
        new ProjectApplicationService().init(tempDir);
        Files.createDirectories(ProjectAdministrativeLayout.adminDirectory(tempDir));
        return tempDir;
    }

    // endregion
}
