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

    @Test
    void rollbackRestoresEveryFileBackedUpUnderOneExecution(@TempDir Path tempDir) throws Exception {
        Path root = initialized(tempDir);
        Path admin = ProjectAdministrativeLayout.adminDirectory(root);
        Path first = admin.resolve("first.lock");
        Path second = admin.resolve("second.lock");
        Files.writeString(first, "first-original");
        Files.writeString(second, "second-original");
        RepairBackupService service = new RepairBackupService();

        service.createBackup(root, "exec-1", first);
        service.createBackup(root, "exec-1", second);
        Files.writeString(first, "first-changed");
        Files.writeString(second, "second-changed");
        service.rollbackExecution(root, "exec-1");

        assertEquals("first-original", Files.readString(first));
        assertEquals("second-original", Files.readString(second));
    }

    @Test
    void rollbackRefusesAnExecutionIdThatIsAPath(@TempDir Path tempDir) throws Exception {
        Path root = initialized(tempDir);

        IOException refused = assertThrows(IOException.class, () -> new RepairBackupService().rollbackExecution(root, "../x"));

        assertEquals("Backup manifest not found for execution: ../x", refused.getMessage());
    }

    @Test
    void rollbackStillRestoresTheOneFileOfALegacyManifest(@TempDir Path tempDir) throws Exception {
        Path root = initialized(tempDir);
        Path target = ProjectAdministrativeLayout.adminDirectory(root).resolve("legacy.lock");
        Files.writeString(target, "legacy-changed");
        Path backupDir = ProjectAdministrativeLayout.repairBackups(root, "exec-legacy");
        Files.createDirectories(backupDir);
        Path backup = backupDir.resolve("legacy.lock.bak");
        Files.writeString(backup, "legacy-original");
        Files.writeString(backupDir.resolve("manifest.json"), "{\"executionId\":\"exec-legacy\",\"originalPath\":" + json(target) + ",\"backupPath\":" + json(backup)
                + ",\"contentHash\":\"" + Sha256.hex(backup) + "\"}");

        new RepairBackupService().rollbackExecution(root, "exec-legacy");

        assertEquals("legacy-original", Files.readString(target));
    }

    private static String json(Path path) {
        return "\"" + path.toAbsolutePath().normalize().toString().replace("\\", "\\\\") + "\"";
    }

    private static Path initialized(Path tempDir) throws Exception {
        new ProjectApplicationService().init(tempDir);
        Files.createDirectories(ProjectAdministrativeLayout.adminDirectory(tempDir));
        return tempDir;
    }
}
