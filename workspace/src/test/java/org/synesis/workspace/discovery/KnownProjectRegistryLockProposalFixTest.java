package org.synesis.workspace.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies that the registry waits a bounded time for a file lock another holder has, instead of failing at once or
 * waiting forever.
 */
final class KnownProjectRegistryLockProposalFixTest {

    // region Constants

    /**
     * How long the competing holder keeps the lock, well inside {@link KnownProjectRegistry#LOCK_TIMEOUT}.
     */
    private static final long HOLD_MILLIS = 300;

    // endregion

    // region Tests

    /**
     * A registry read that meets a held lock waits for its release and then succeeds.
     *
     * @param root temporary state root
     * @throws Exception when the test setup fails
     */
    @Test
    void readWaitsForAHeldLockAndSucceedsOnceItIsReleased(@TempDir Path root) throws Exception {
        var registryFile = root.resolve("registry.json");
        var lockFile = root.resolve("registry.lock");
        Files.createFile(lockFile);

        try (var channel = FileChannel.open(lockFile, StandardOpenOption.WRITE)) {
            var held = channel.lock();
            var read = CompletableFuture.supplyAsync(() -> {
                try {
                    return new KnownProjectRegistry(registryFile).projects(Set.of());
                } catch (KnownProjectRegistry.RegistryException failure) {
                    throw new IllegalStateException(failure);
                }
            });
            TimeUnit.MILLISECONDS.sleep(HOLD_MILLIS);
            held.release();

            assertEquals(List.of(), read.get(KnownProjectRegistry.LOCK_TIMEOUT.toSeconds(), TimeUnit.SECONDS));
        }
    }

    // endregion
}
