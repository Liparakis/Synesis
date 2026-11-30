package org.synesis.workspace.lifecycle.repair;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import org.synesis.workspace.infrastructure.digest.Sha256;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.lifecycle.ProjectAdministrativeLayout;

/**
 * Service managing pre-mutation administrative file backups and exact rollback operations under
 * {@code %LOCALAPPDATA%\Synesis\workspaces\<project-id>\admin\repair-backups\<execution-id>\}.
 *
 * <p>One execution can back up several files, so the manifest lists every backup under {@code backups}, and a
 * rollback restores them all, newest first, each only after its backup still has the digest recorded when it was
 * taken. The manifest's top-level fields keep describing the first backup, so a manifest stays readable by builds that
 * know only one backup per execution. An execution id is a directory name, never a path.</p>
 *
 * @since 1.0
 */
final class RepairBackupService {

    // region Constants

    /**
     * File name of an execution's backup manifest.
     */
    private static final String MANIFEST = "manifest.json";

    /**
     * Manifest key listing every backup of the execution.
     */
    private static final String BACKUPS = "backups";

    /**
     * Suffix of a backup file.
     */
    private static final String BACKUP_SUFFIX = ".bak";

    /**
     * Shape of every execution id the repair service issues, and of nothing that names another directory.
     */
    private static final Pattern EXECUTION_ID = Pattern.compile("[A-Za-z0-9_-]+");

    // region Constructors

    /**
     * Creates a repair backup service.
     */
    RepairBackupService() {
    }

    // region Backup and rollback

    /**
     * Creates an atomic backup of a target administrative file prior to mutation.
     *
     * @param controlRoot control project root path
     * @param executionId execution ID
     * @param targetFile  target administrative file
     * @return backup file path
     * @throws IOException if backup fails
     */
    @SuppressWarnings("UnusedReturnValue")
    Path createBackup(Path controlRoot, String executionId, Path targetFile) throws IOException {
        Objects.requireNonNull(controlRoot, "controlRoot");
        Objects.requireNonNull(executionId, "executionId");
        Objects.requireNonNull(targetFile, "targetFile");
        if (!Files.exists(targetFile) || !Files.isRegularFile(targetFile)) {
            throw new IOException("Target is not a regular file for backup: " + targetFile);
        }

        var backupDir = backupDirectory(controlRoot, executionId);
        Files.createDirectories(backupDir);
        var backupFile = freeBackupFile(backupDir, targetFile.getFileName().toString());
        var contentHash = Sha256.hex(targetFile);
        Files.copy(targetFile, backupFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);

        var backup = new LinkedHashMap<String, Object>();
        backup.put("originalPath", targetFile.toAbsolutePath().normalize().toString());
        backup.put("backupPath", backupFile.toAbsolutePath().normalize().toString());
        backup.put("contentHash", contentHash);

        // Each backup used to overwrite the manifest, so a rollback restored only the last file an execution changed
        var manifestFile = backupDir.resolve(MANIFEST);
        var manifest = Files.exists(manifestFile) ? readManifest(manifestFile) : firstManifest(executionId, backup);
        var backups = new ArrayList<Object>(manifest.get(BACKUPS) instanceof List<?> listed ? listed : List.of());
        backups.add(backup);
        manifest.put(BACKUPS, backups);
        Files.writeString(manifestFile, ProviderJson.write(manifest), StandardCharsets.UTF_8);
        return backupFile;
    }

    /**
     * Rollback a previous repair execution run by restoring backed-up files.
     *
     * @param controlRoot control project root path
     * @param executionId execution ID
     * @throws IOException if rollback fails or manifest is invalid
     */
    void rollbackExecution(Path controlRoot, String executionId) throws IOException {
        Objects.requireNonNull(controlRoot, "controlRoot");
        Objects.requireNonNull(executionId, "executionId");
        // An id such as "../../elsewhere" used to read a manifest, and so restore files, from any directory
        var manifestFile = EXECUTION_ID.matcher(executionId).matches() ? backupDirectory(controlRoot, executionId).resolve(MANIFEST) : null;
        if (manifestFile == null || !Files.exists(manifestFile)) {
            throw new IOException("Backup manifest not found for execution: " + executionId);
        }

        var manifest = readManifest(manifestFile);
        var backups = manifest.get(BACKUPS) instanceof List<?> listed ? listed.reversed() : List.of(manifest);
        for (var backup : backups) {
            restore((Map<?, ?>) backup);
        }

        var journal = RepairExecutionJournal.open(controlRoot, executionId);
        journal.append(new RepairExecutionJournal.RepairExecutionRecord(executionId,
                "rollback",
                "rollback",
                "ROLLBACK",
                String.valueOf(manifest.get("originalPath")),
                RepairExecutionJournal.RepairExecutionRecord.ROLLED_BACK,
                System.currentTimeMillis(),
                "Successfully restored administrative file from backup"));
    }

    // region Manifest helpers

    /**
     * Restores one backup after checking its digest.
     *
     * @param backup manifest entry with {@code originalPath}, {@code backupPath} and {@code contentHash}
     * @throws IOException if the backup is missing, changed, or cannot be copied
     */
    private static void restore(Map<?, ?> backup) throws IOException {
        var originalPath = Path.of((String) backup.get("originalPath"));
        var backupPath = Path.of((String) backup.get("backupPath"));
        var expectedHash = (String) backup.get("contentHash");
        if (!Files.exists(backupPath)) {
            throw new IOException("Backup file missing for rollback: " + backupPath);
        }

        var actualBackupHash = Sha256.hex(backupPath);
        if (!expectedHash.equals(actualBackupHash)) {
            throw new IOException("Backup file hash mismatch for rollback: expected " + expectedHash + " but found " + actualBackupHash);
        }

        Files.createDirectories(originalPath.getParent());
        Files.copy(backupPath, originalPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
    }

    /**
     * Builds the manifest of an execution's first backup, its top-level fields in the earlier single-backup form.
     *
     * @param executionId execution ID
     * @param backup      the first backup
     * @return the manifest
     */
    private static Map<String, Object> firstManifest(String executionId, Map<String, Object> backup) {
        var manifest = new LinkedHashMap<String, Object>();
        manifest.put("executionId", executionId);
        manifest.putAll(backup);
        manifest.put("createdAtEpochMillis", System.currentTimeMillis());
        return manifest;
    }

    /**
     * Reads a manifest.
     *
     * @param manifestFile manifest file
     * @return its fields in persisted order
     * @throws IOException if it cannot be read or is not a JSON object
     */
    private static Map<String, Object> readManifest(Path manifestFile) throws IOException {
        if (!(ProviderJson.parse(Files.readString(manifestFile, StandardCharsets.UTF_8)) instanceof Map<?, ?> map)) {
            throw new IOException("Backup manifest is not an object: " + manifestFile);
        }

        return new LinkedHashMap<>(ProviderJson.stringKeyedObject(map));
    }

    /**
     * Picks a backup file name not used yet in the execution, {@code <name>.bak} first.
     *
     * @param backupDir execution's backup directory
     * @param fileName  name of the file backed up
     * @return a free backup path
     */
    private static Path freeBackupFile(Path backupDir, String fileName) {
        var candidate = backupDir.resolve(fileName + BACKUP_SUFFIX);
        for (var index = 2; Files.exists(candidate); index++) {
            candidate = backupDir.resolve(fileName + "." + index + BACKUP_SUFFIX);
        }

        return candidate;
    }

    /**
     * Locates an execution's backup directory.
     *
     * @param controlRoot control project root path
     * @param executionId execution ID
     * @return backup directory
     */
    private static Path backupDirectory(Path controlRoot, String executionId) {
        return ProjectAdministrativeLayout.repairBackups(controlRoot, executionId);
    }
}
