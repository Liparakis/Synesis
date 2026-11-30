package org.synesis.workspace.lifecycle.command;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Acquires command protection in process-local and permanent filesystem order.
 *
 * <p>The process-wide admission mutex of the namespace is taken first and held for the whole permit, then the
 * worktree's permanent lock; release runs in reverse. Both waits are bounded, so a stuck holder fails admission
 * instead of hanging it. A permit must be closed on the thread that acquired it.</p>
 */
public final class ProjectCommandProtectionService {

    // region Constants

    /**
     * Process-wide admission mutex of each namespace root.
     */
    private static final ConcurrentHashMap<Path, ReentrantLock> ADMISSION_LOCKS = new ConcurrentHashMap<>();

    /**
     * How long admission waits for the mutex, in seconds.
     */
    private static final long ADMISSION_TIMEOUT_SECONDS = 2L;

    // region Fields

    /**
     * Host-wide command namespace root.
     */
    private final Path namespaceRoot;

    // region Constructors

    /**
     * Creates a protection service for one host-wide command namespace.
     *
     * @param namespaceRoot host-wide command namespace root
     */
    public ProjectCommandProtectionService(Path namespaceRoot) {
        this.namespaceRoot = Objects.requireNonNull(namespaceRoot, "namespaceRoot").toAbsolutePath().normalize();
    }

    // region Public methods

    /**
     * Acquires namespace and physical-worktree protection with bounded waiting.
     *
     * @param identity verified worktree identity
     * @return held protection permit
     * @throws IOException if protection cannot be acquired
     */
    public ProtectionPermit acquire(PhysicalWorktreeIdentity identity) throws IOException {
        Objects.requireNonNull(identity, "identity");
        var admission = ADMISSION_LOCKS.computeIfAbsent(namespaceRoot, ignored -> new ReentrantLock());
        try {
            if (!admission.tryLock(ADMISSION_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IOException("COMMAND_ADMISSION_MUTEX_TIMEOUT");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("COMMAND_ADMISSION_MUTEX_INTERRUPTED", interrupted);
        }
        ProjectCommandNamespace namespace = null;
        CommandPermanentLock worktreeLock = null;
        try {
            namespace = ProjectCommandNamespace.open(namespaceRoot);
            namespace.reconcileIndex();
            namespace.publishScope(identity);
            var worktreeLockPath = namespace.worktreeLockPath(identity.locator());
            namespace.close();
            namespace = null;
            worktreeLock = CommandPermanentLock.open(worktreeLockPath);
            return new ProtectionPermit(admission, worktreeLock);
        } catch (IOException | RuntimeException failure) {
            if (worktreeLock != null) {
                worktreeLock.close();
            }
            if (namespace != null) {
                namespace.close();
            }
            admission.unlock();
            if (failure instanceof IOException ioFailure) {
                throw ioFailure;
            }
            throw failure;
        }
    }

    // region Nested types

    /**
     * Owns one command-protection acquisition and releases all resources in reverse order.
     */
    public static final class ProtectionPermit implements AutoCloseable {

        /**
         * The namespace's admission mutex, held by this permit.
         */
        private final ReentrantLock admission;

        /**
         * The worktree's permanent lock, held by this permit.
         */
        private final CommandPermanentLock worktreeLock;

        /**
         * Whether the permit was released.
         */
        private boolean closed;

        /**
         * Wraps the held locks.
         *
         * @param admission    admission mutex
         * @param worktreeLock worktree lock
         */
        private ProtectionPermit(ReentrantLock admission, CommandPermanentLock worktreeLock) {
            this.admission = admission;
            this.worktreeLock = worktreeLock;
        }

        /**
         * Returns whether the worktree lock remains held.
         *
         * @return true while protection is active
         */
        public boolean isHeld() {
            return !closed && worktreeLock.isHeld();
        }

        /**
         * Releases worktree protection, namespace protection, and the process mutex.
         *
         * @throws IOException if the worktree lock cannot be released; the mutex is released anyway
         */
        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            IOException failure = null;
            try {
                worktreeLock.close();
            } catch (IOException closeFailure) {
                failure = closeFailure;
            }
            admission.unlock();
            if (failure != null) {
                throw failure;
            }
        }
    }
}
