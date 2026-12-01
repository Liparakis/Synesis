package org.synesis.workspace.lifecycle.codex.state;

import org.synesis.workspace.lifecycle.codex.protocol.LifecycleControlRequestEnvelope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests durable-before-mutation idempotency and restart ambiguity.
 */
class LifecycleIdempotencyLedgerTest {

    // region Fields

    /**
     * Temporary directory holding the ledger files.
     */
    @TempDir
    Path temp;

    // endregion

    // region Tests

    /**
     * Proves a first request is new, the same request is in progress, and the same id with different input is refused as a conflict.
     */
    @Test
    void duplicateAndConflictAreResolvedByCanonicalDigest() throws Exception {
        var file = temp.resolve("ledger.json");
        var ledger = new LifecycleIdempotencyLedger(file);
        UUID requestId = UUID.randomUUID();
        LifecycleControlRequestEnvelope request = request(requestId, "input");

        assertEquals(LifecycleIdempotencyLedger.Disposition.NEW,
                ledger.prepare(request, 0L)
                        .disposition());
        assertEquals(LifecycleIdempotencyLedger.Disposition.IN_PROGRESS,
                ledger.prepare(request, 0L)
                        .disposition());
        assertThrows(LifecycleIdempotencyLedger.IdempotencyConflictException.class,
                () -> ledger.prepare(request(requestId, "different"), 0L));
    }

    /**
     * Proves a state-changing entry still in progress is ambiguous after the ledger is reopened.
     */
    @Test
    void restartTurnsInProgressStateChangingEntryAmbiguous() throws Exception {
        var file = temp.resolve("ledger.json");
        var first = new LifecycleIdempotencyLedger(file);
        LifecycleControlRequestEnvelope request = request(UUID.randomUUID(), "input");
        first.prepare(request, 0L);

        var restarted = new LifecycleIdempotencyLedger(file);
        assertEquals(LifecycleIdempotencyLedger.State.AMBIGUOUS,
                restarted.find(request.requestId())
                        .orElseThrow()
                        .state());
    }

    /**
     * Proves a failed first write is reported and leaves no entry behind.
     */
    @Test
    void initialDurabilityFailureRemovesUncommittedEntry() throws Exception {
        var called = new AtomicBoolean();
        var ledger = new LifecycleIdempotencyLedger(temp.resolve("unused.json"),
                _ -> {
                    called.set(true);
                    throw new java.io.IOException("disk full");
                });
        LifecycleControlRequestEnvelope request = request(UUID.randomUUID(), "input");
        assertThrows(java.io.IOException.class, () -> ledger.prepare(request, 0L));
        assertTrue(called.get());
        assertFalse(
                ledger.find(request.requestId())
                        .isPresent());
    }

    /**
     * Proves a store that reports success without committing is detected, because the entry cannot be verified as committed.
     */
    @Test
    void successfulWriteCallbackWithoutCommittedFileFailsVerification() throws Exception {
        var file = temp.resolve("missing-after-success.json");
        var ledger = new LifecycleIdempotencyLedger(file, _ -> {
            // Simulate a broken store that reports success without committing
            // a readable durable representation
        });
        LifecycleControlRequestEnvelope request = request(UUID.randomUUID(), "input");

        assertEquals(LifecycleIdempotencyLedger.Disposition.NEW,
                ledger.prepare(request, 0L)
                        .disposition());
        assertFalse(ledger.verifyCommitted(request.requestId(), request.digest(), 0L));
    }

    // endregion

    // region Helpers

    /**
     * Builds a start request with the id and input under a fixed authority, expiring in a minute.
     */
    private static LifecycleControlRequestEnvelope request(UUID id, String input) {
        return new LifecycleControlRequestEnvelope(id,
                "host",
                new LifecycleControlRequestEnvelope.AuthorityContext(
                        "project", "codex", "connection", "session", "fingerprint", 1, "agt_participant",
                        UUID.randomUUID()
                                .toString(), 1L, "worktree", "worktree", "git", "branch", "a".repeat(40),
                        "supervisor", "worker"),
                LifecycleControlRequestEnvelope.Operation.START,
                0L,
                null,
                null,
                true,
                input,
                Instant.now()
                        .plusSeconds(60)
                        .toEpochMilli(),
                Map.of());
    }

    // endregion
}
