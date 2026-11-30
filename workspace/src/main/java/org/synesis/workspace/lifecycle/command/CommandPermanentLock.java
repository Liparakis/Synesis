package org.synesis.workspace.lifecycle.command;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * Holds an OS file lock while preserving the permanent lock object on disk.
 *
 * <p>Not built on {@code BoundedFileLock}: that helper opens with {@code CREATE}, raises different
 * timeout and interrupt messages, and does not require a pre-existing regular lock object, while
 * callers here depend on {@code COMMAND_LOCK_OBJECT_INVALID}, {@code COMMAND_LOCK_TIMEOUT}, and
 * {@code COMMAND_LOCK_INTERRUPTED}.</p>
 */
final class CommandPermanentLock implements AutoCloseable {

    // region Constants

    /**
     * How long acquisition waits for another holder.
     */
    private static final long ACQUIRE_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(2);

    /**
     * Pause between acquisition attempts.
     */
    private static final long RETRY_PAUSE_NANOS = TimeUnit.MILLISECONDS.toNanos(10L);

    // region Fields

    /**
     * Channel the OS lock is held through.
     */
    private final FileChannel channel;

    /**
     * The OS lock.
     */
    private final FileLock lock;

    // region Constructors

    /**
     * Wraps a held lock.
     *
     * @param channel lock file channel
     * @param lock    the OS lock
     */
    private CommandPermanentLock(FileChannel channel, FileLock lock) {
        this.channel = channel;
        this.lock = lock;
    }

    // region Package methods

    /**
     * Creates or opens one permanent regular lock file and acquires it.
     *
     * @param path permanent lock path
     * @return held lock handle
     * @throws IOException if the object is invalid or cannot be locked
     */
    static CommandPermanentLock open(Path path) throws IOException {
        Objects.requireNonNull(path, "path");
        Path normalized = path.toAbsolutePath().normalize();
        Files.createDirectories(Objects.requireNonNull(normalized.getParent(), "lock parent"));
        if (Files.exists(normalized) && (!Files.isRegularFile(normalized) || Files.isSymbolicLink(normalized))) {
            throw new IOException("COMMAND_LOCK_OBJECT_INVALID");
        }

        try {
            Files.createFile(normalized);
        } catch (FileAlreadyExistsException exists) {
            // Another process may have published the object between the check and the create; acquire validates it again
        }

        return acquire(normalized);
    }

    // region Acquisition

    /**
     * Validates the lock object and takes its OS lock, retrying for a bounded time.
     *
     * @param normalized lock path
     * @return the held lock
     * @throws IOException {@code COMMAND_LOCK_OBJECT_INVALID}, {@code COMMAND_LOCK_TIMEOUT} or
     *                     {@code COMMAND_LOCK_INTERRUPTED}, or an I/O failure
     */
    private static CommandPermanentLock acquire(Path normalized) throws IOException {
        if (!Files.isRegularFile(normalized) || Files.isSymbolicLink(normalized)) {
            throw new IOException("COMMAND_LOCK_OBJECT_INVALID");
        }
        var channel = FileChannel.open(normalized, StandardOpenOption.WRITE);
        var deadline = System.nanoTime() + ACQUIRE_TIMEOUT_NANOS;
        try {
            while (true) {
                try {
                    var lock = channel.tryLock();
                    if (lock != null) {
                        return new CommandPermanentLock(channel, lock);
                    }
                } catch (OverlappingFileLockException ignored) {
                    // Another thread of this process holds the object
                }
                if (System.nanoTime() >= deadline) {
                    throw new IOException("COMMAND_LOCK_TIMEOUT");
                }
                LockSupport.parkNanos(RETRY_PAUSE_NANOS);
                if (Thread.interrupted()) {
                    Thread.currentThread().interrupt();
                    throw new IOException("COMMAND_LOCK_INTERRUPTED");
                }
            }
        } catch (IOException failure) {
            channel.close();
            throw failure;
        }
    }

    /**
     * Returns whether this process still holds the lock.
     *
     * @return true while the OS lock is valid
     */
    boolean isHeld() {
        return lock.isValid();
    }

    /**
     * Releases the OS lock but intentionally leaves the lock file in place.
     *
     * @throws IOException if releasing or closing fails
     */
    @Override
    public void close() throws IOException {
        try {
            lock.release();
        } finally {
            channel.close();
        }
    }

}
