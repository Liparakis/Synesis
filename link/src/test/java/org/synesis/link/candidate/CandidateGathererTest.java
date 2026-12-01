package org.synesis.link.candidate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Tests bounded provider isolation, partial success, and cancellation.
 */
final class CandidateGathererTest {

    // region Tests

    /**
     * Proves that a provider that fails is reported as a diagnostic while the candidates of the provider that
     * succeeded are still returned.
     */
    @Test
    void oneProviderFailureDoesNotSuppressAnotherProvider() throws Exception {
        var candidate = new Candidate(CandidateType.MANUAL, InetAddress.getByName("192.0.2.9"), 4433, 1);
        CandidateProvider good = new StubProvider("good", CompletableFuture.completedFuture(List.of(candidate)));
        CandidateProvider bad = new StubProvider("bad", CompletableFuture.failedFuture(new IllegalStateException("not safe to log")));

        try (CandidateGatherer gatherer = new CandidateGatherer(CandidateGatheringPolicy.defaults())) {
            CandidateGatheringResult result = gatherer.gather(List.of(good, bad)).completion().toCompletableFuture().get(2, TimeUnit.SECONDS);
            assertEquals(List.of(candidate), result.candidates());
            assertEquals(1, result.diagnostics().stream().filter(diagnostic -> diagnostic.providerId().equals("bad")).count());
        }
    }

    /**
     * Proves that cancelling a gathering succeeds once, fails the second time, and completes with a cancelled
     * diagnostic without waiting for the provider.
     */
    @Test
    void cancellationCompletesOnceWithoutWaitingForProvider() throws Exception {
        CompletableFuture<List<Candidate>> pending = new CompletableFuture<>();
        try (CandidateGatherer gatherer = new CandidateGatherer(CandidateGatheringPolicy.defaults())) {
            CandidateGatheringOperation operation = gatherer.gather(List.of(new StubProvider("pending", pending)));
            assertTrue(operation.cancel());
            assertFalse(operation.cancel());
            CandidateGatheringResult result = operation.completion().toCompletableFuture().get(2, TimeUnit.SECONDS);
            assertEquals(CandidateProviderFailureCategory.CANCELLED, result.diagnostics().getFirst().category());
        }
    }

    // endregion

    // region Nested types

    /**
     * Supplies deterministic provider candidates to gatherer tests.
     */
    private record StubProvider(String id, CompletableFuture<List<Candidate>> result) implements CandidateProvider {

        /**
         * Gathers the cancellation.
         */
        @Override
        public CompletableFuture<List<Candidate>> gather(CandidateCancellation cancellation) {
            return result;
        }
    }

    // endregion
}
