package org.synesis.workspace.lifecycle.repair;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.lifecycle.ProjectAdministrativeLayout;

/**
 * File lock ensuring single repair executor per project admin root outside control checkout under
 * {@code %LOCALAPPDATA%\Synesis\workspaces\<project-id>\admin\repair-execution.lock}.
 *
 * <p>The OS lock on the file is the authority, so a holder that dies releases it with its process; the file's JSON
 * names the holder for diagnosis only.</p>
 *
 * @since 1.0
 */
final class RepairExecutionLock implements AutoCloseable {

    // region Constants

    /**
     * Lock files this JVM holds, because a second channel on one of them must never be opened.
     */
    private static final Set<Path> HELD_IN_THIS_JVM = ConcurrentHashMap.newKeySet();

    // region Fields

    /**
     * The lock file.
     */
    private final Path lockFilePath;

    /**
     * Open channel the OS lock is held through.
     */
    private final FileChannel channel;

    /**
     * The OS lock.
     */
    private final FileLock fileLock;

    // region Constructors

    /**
     * Wraps a held lock.
     *
     * @param lockFilePath lock file
     * @param channel      its channel
     * @param fileLock     the OS lock
     */
    private RepairExecutionLock(Path lockFilePath, FileChannel channel, FileLock fileLock) {
        this.lockFilePath = lockFilePath;
        this.channel = channel;
        this.fileLock = fileLock;
    }

    // region Public methods

    /**
     * Attempts to acquire exclusive repair execution lock.
     *
     * @param controlRoot control project root path
     * @param planId      repair plan ID
     * @return acquired lock instance
     * @throws IOException if lock is held by another process or acquisition fails
     */
    public static RepairExecutionLock acquire(Path controlRoot, String planId) throws IOException {
        Objects.requireNonNull(controlRoot, "controlRoot");
        Objects.requireNonNull(planId, "planId");

        Path lockPath = ProjectAdministrativeLayout.repairExecutionLock(controlRoot);
        Files.createDirectories(lockPath.getParent());

        // A second channel on a file this JVM already locks must never be opened: on some platforms closing it would
        // release the first holder's lock
        Path heldKey = lockPath.toAbsolutePath().normalize();
        if (!HELD_IN_THIS_JVM.add(heldKey)) {
            throw new IOException("Repair execution lock already held for project: " + lockPath);
        }

        FileChannel fc;
        try {
            fc = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        } catch (IOException | RuntimeException failure) {
            HELD_IN_THIS_JVM.remove(heldKey);
            throw failure;
        }

        try {
            FileLock fl = fc.tryLock();
            if (fl == null) {
                throw new IOException("Repair execution lock already held for project: " + lockPath);
            }

            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("acquiredAtEpochMillis", System.currentTimeMillis());
            metadata.put("pid", ProcessHandle.current().pid());
            metadata.put("planId", planId);
            metadata.put("controlRepositoryPath", controlRoot.toAbsolutePath().normalize().toString());

            byte[] payload = ProviderJson.write(metadata).getBytes(StandardCharsets.UTF_8);
            fc.truncate(0);
            var buffer = ByteBuffer.wrap(payload);
            while (buffer.hasRemaining()) {
                if (fc.write(buffer) == 0) {
                    throw new IOException("repair lock metadata write made no progress");
                }
            }
            fc.force(true);

            return new RepairExecutionLock(lockPath, fc, fl);
        } catch (IOException | RuntimeException failure) {
            try {
                fc.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            } finally {
                HELD_IN_THIS_JVM.remove(heldKey);
            }
            throw failure;
        }
    }

    /**
     * Releases the lock and removes the file.
     *
     * @throws IOException if releasing or closing fails
     */
    @Override
    public void close() throws IOException {
        try {
            if (fileLock != null && fileLock.isValid()) {
                fileLock.release();
            }
            if (channel != null && channel.isOpen()) {
                channel.close();
            }
        } finally {
            try {
                Files.deleteIfExists(lockFilePath);
            } catch (IOException ignored) {
                // A leftover file without its OS lock is what the doctor reports as a stale lock
            } finally {
                HELD_IN_THIS_JVM.remove(lockFilePath.toAbsolutePath().normalize());
            }
        }
    }
}
