package org.synesis.workspace.application.provider.continuity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Verifies durable uniqueness and lawful release of provider-thread ownership.
 */
final class ProviderThreadOwnershipStoreTest {

    // region Constants

    /**
     * A second binding session that competes for the thread.
     */
    private static final String BINDING_B = "binding-b";

    /**
     * The binding session that acquires the thread first.
     */
    private static final String BINDING_A = "binding-a";

    /**
     * The provider thread whose ownership the tests acquire.
     */
    private static final String THREAD = "thread-x";

    // endregion

    // region Tests

    /**
     * The owning binding can acquire and read its thread again, and another binding conflicts.
     */
    @Test
    void sameBindingCanReadItsOwnerButAnotherBindingConflicts() throws Exception {
        Path directory = Files.createTempDirectory("synesis-provider-thread-owner-");
        var store = new ProviderThreadOwnershipStore(directory);

        var owner = store.acquire("project", "codex", THREAD, BINDING_A);

        assertEquals(BINDING_A, owner.bindingSessionId());
        assertEquals(owner, store.acquire("project", "codex", THREAD, BINDING_A));
        assertThrows(java.io.IOException.class,
                () -> store.acquire("project", "codex", THREAD, BINDING_B));
        assertEquals(THREAD,
                store.findByBinding("codex", BINDING_A)
                        .orElseThrow()
                        .providerThreadId());
    }

    /**
     * Two bindings that race for a thread leave exactly one durable winner.
     */
    @Test
    void concurrentBindingsHaveExactlyOneDurableWinner() throws Exception {
        Path directory = Files.createTempDirectory("synesis-provider-thread-race-");
        var first = new ProviderThreadOwnershipStore(directory);
        var second = new ProviderThreadOwnershipStore(directory);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var futures = new ArrayList<java.util.concurrent.Future<Boolean>>();
            futures.add(executor.submit(() -> attempt(first, BINDING_A, ready, start)));
            futures.add(executor.submit(() -> attempt(second, BINDING_B, ready, start)));
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            int winners = 0;
            for (var future : futures) {
                if (future.get(5, TimeUnit.SECONDS)) {
                    winners++;
                }
            }
            assertEquals(1, winners);
        }
        var durable = first.find("codex", THREAD)
                .orElseThrow();
        assertEquals(ProviderThreadOwnershipRecord.Status.ACTIVE, durable.status());
    }

    /**
     * Releasing a thread leaves a tombstone that no binding can acquire again.
     */
    @Test
    void releaseLeavesNonReusableTombstone() throws Exception {
        Path directory = Files.createTempDirectory("synesis-provider-thread-release-");
        var store = new ProviderThreadOwnershipStore(directory);
        store.acquire("project", "codex", THREAD, BINDING_A);

        var released = store.release("codex", THREAD, BINDING_A);

        assertEquals(ProviderThreadOwnershipRecord.Status.RELEASED, released.status());
        assertThrows(java.io.IOException.class,
                () -> store.acquire("project", "codex", THREAD, BINDING_B));
    }

    /**
     * Marking persistence ready is durable and idempotent, and does not change the ownership.
     */
    @Test
    void persistenceReadyIsDurableAndIdempotentWithoutChangingOwnership() throws Exception {
        Path directory = Files.createTempDirectory("synesis-provider-thread-persistence-");
        var store = new ProviderThreadOwnershipStore(directory);
        var owner = store.acquire("project", "codex", THREAD, BINDING_A);

        var persisted = store.markPersistenceReady("project", "codex", THREAD, BINDING_A);
        var repeated = store.markPersistenceReady("project", "codex", THREAD, BINDING_A);

        assertTrue(persisted.persistenceReady());
        assertEquals(persisted, repeated);
        assertEquals(owner.projectId(), repeated.projectId());
        assertEquals(owner.providerThreadId(), repeated.providerThreadId());
        assertEquals(owner.bindingSessionId(), repeated.bindingSessionId());
        assertTrue(new ProviderThreadOwnershipStore(directory).find("codex", THREAD)
                .orElseThrow()
                .persistenceReady());
    }

    /**
     * A persistence completion for the wrong thread or binding cannot mark another owner ready.
     */
    @Test
    void wrongPersistenceCompletionCannotMarkAnotherOwnerReady() throws Exception {
        Path directory = Files.createTempDirectory("synesis-provider-thread-persistence-scope-");
        var store = new ProviderThreadOwnershipStore(directory);
        store.acquire("project", "codex", THREAD, BINDING_A);

        assertThrows(java.io.IOException.class,
                () -> store.markPersistenceReady("project", "codex", "thread-other", BINDING_A));
        assertThrows(java.io.IOException.class,
                () -> store.markPersistenceReady("project", "codex", THREAD, BINDING_B));
        assertTrue(!store.find("codex", THREAD)
                .orElseThrow()
                .persistenceReady());
    }

    // endregion

    // region Helpers

    /**
     * Tries to acquire the thread for the binding once both competitors are ready and the start signal is given, and
     * tells whether it won.
     */
    private static boolean attempt(ProviderThreadOwnershipStore store, String binding,
            CountDownLatch ready,
            CountDownLatch start) {
        ready.countDown();
        try {
            start.await(5, TimeUnit.SECONDS);
            store.acquire("project", "codex", THREAD, binding);
            return true;
        } catch (Exception expectedForLoser) {
            return false;
        }
    }

    // endregion
}
