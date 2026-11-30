package org.synesis.workspace.infrastructure.filesystem;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Owns one exclusive operating-system file lock with bounded acquisition.
 *
 * <p>The lock file is opened without following a link, so a planted link cannot make the lock create or lock a file
 * elsewhere. Acquisition polls instead of blocking, because a blocking lock cannot be given up after a timeout.
 */
public final class BoundedFileLock implements AutoCloseable {

    // region Constants

    /**
     * Pause between two attempts to take the lock.
     */
    private static final Duration RETRY_INTERVAL = Duration.ofMillis(10);

    // endregion

    // region Fields

    /**
     * The open lock file, owned by this handle and closed with it.
     */
    private final FileChannel channel;

    /**
     * The operating-system lock held on {@link #channel}.
     */
    private final FileLock lock;

    // endregion

    // region Constructors

    /**
     * Wraps an acquired lock.
     *
     * @param channel the open lock file
     * @param lock    the lock held on it
     */
    private BoundedFileLock(FileChannel channel, FileLock lock) {
        this.channel = channel;
        this.lock = lock;
    }

    // endregion

    // region Public methods

    /**
     * Acquires an exclusive lock on a file, retrying until the timeout expires.
     *
     * @param path    lock-file path
     * @param timeout maximum wait for another process or thread to release the lock
     * @return held lock handle
     * @throws IOException              when the lock cannot be opened or acquired
     * @throws IllegalArgumentException when the timeout is not positive
     */
    public static BoundedFileLock acquire(Path path, Duration timeout) throws IOException {
        var normalized = Objects.requireNonNull(path, "path").toAbsolutePath().normalize();
        var wait = Objects.requireNonNull(timeout, "timeout");
        if (wait.isNegative() || wait.isZero()) {
            throw new IllegalArgumentException("lock timeout must be positive");
        }

        var parent = normalized.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        var channel = FileChannel.open(normalized, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            return new BoundedFileLock(channel, lockBefore(channel, System.nanoTime() + wait.toNanos()));
        } catch (IOException | RuntimeException failure) {
            try {
                channel.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }

            throw failure;
        }
    }

    /**
     * Reports whether this handle still owns its lock.
     *
     * @return whether the operating-system lock is valid
     */
    public boolean isHeld() {
        return lock.isValid();
    }

    /**
     * Releases the operating-system lock and its channel.
     *
     * @throws IOException when the lock or channel cannot be closed
     */
    @Override
    public void close() throws IOException {
        try {
            if (lock.isValid()) {
                lock.release();
            }
        } finally {
            channel.close();
        }
    }

    // endregion

    // region Acquisition

    /**
     * Polls for the lock until it is free or the deadline passes.
     *
     * @param channel  the open lock file
     * @param deadline {@link System#nanoTime()} value after which acquisition gives up
     * @return the acquired lock
     * @throws IOException when the deadline passes, the thread is interrupted or the lock cannot be attempted
     */
    private static FileLock lockBefore(FileChannel channel, long deadline) throws IOException {
        while (true) {
            try {
                var acquired = channel.tryLock();
                if (acquired != null) {
                    return acquired;
                }
            } catch (OverlappingFileLockException heldInThisProcess) {
                // A second thread in this JVM must wait for the same OS-level lock
            }

            var remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new IOException("file lock acquisition timed out");
            }

            try {
                TimeUnit.NANOSECONDS.sleep(Math.min(remaining, RETRY_INTERVAL.toNanos()));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("file lock acquisition interrupted", interrupted);
            }
        }
    }

    // endregion
}
