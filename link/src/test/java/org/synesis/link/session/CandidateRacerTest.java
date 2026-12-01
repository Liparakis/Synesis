package org.synesis.link.session;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.InetAddress;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.synesis.link.candidate.Candidate;
import org.synesis.link.candidate.CandidateCancellation;
import org.synesis.link.candidate.CandidatePair;
import org.synesis.link.candidate.CandidateType;
import org.synesis.link.candidate.ConnectionPolicy;

/**
 * Tests authenticated winner selection and loser cancellation.
 */
final class CandidateRacerTest {

    // region Helpers

    /**
     * Returns the pair.
     */
    private static CandidatePair pair(String address, int priority) throws Exception {
        var local = new Candidate(CandidateType.MANUAL, InetAddress.getByName(address), 4433, priority);
        var remote = new Candidate(CandidateType.MANUAL, InetAddress.getByName("198.51.100.2"), 4433, priority);
        return new CandidatePair(local, remote);
    }

    /**
     * Returns the usable session.
     */
    private static PeerSession usableSession() {
        var session = new PeerSession("local", "remote", new byte[]{1}, UUID.randomUUID(), 1, 1, org.synesis.link.protocol.ProtocolVersion.V1, Instant.now());
        session.attachControl(new PeerSession.ControlBinding() {
            private final CompletableFuture<Void> terminal = new CompletableFuture<>();

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public java.util.concurrent.CompletionStage<Void> closeGracefully(SessionCloseReason reason) {
                terminal.complete(null);
                return terminal;
            }

            @Override
            public java.util.concurrent.CompletionStage<Void> terminalCompletion() {
                return terminal;
            }

            @Override
            public SessionCloseReason closeReason() {
                return null;
            }

            @Override
            public LivenessState livenessState() {
                return LivenessState.LIVE;
            }

            @Override
            public LivenessMetrics livenessMetrics() {
                return new LivenessMetrics(0, 0, 0, 0, 0, java.time.Duration.ZERO, java.time.Duration.ZERO, 0, 0, 0, 0, 0);
            }

            @Override
            public void addLivenessListener(LivenessListener listener) {
            }

            @Override
            public void removeLivenessListener(LivenessListener listener) {
            }
        });
        return session;
    }

    // endregion

    // region Tests

    /**
     * Proves that when an earlier attempt is still pending a later attempt that authenticates wins the race and the
     * pending attempt is cancelled.
     */
    @Test
    void laterAuthenticatedAttemptWinsAfterEarlierFailure() throws Exception {
        PeerSession winner = usableSession();
        CandidatePair first = pair("192.0.2.1", 1);
        CandidatePair second = pair("192.0.2.2", 2);
        var cancelled = new AtomicInteger();
        CompletableFuture<PeerSession> pending = new CompletableFuture<>();

        try (CandidateRacer racer = new CandidateRacer(new ConnectionPolicy(4, 4, 2, java.time.Duration.ZERO, java.time.Duration.ofSeconds(1), java.time.Duration.ofSeconds(3), 16))) {
            CandidateRacer.Operation operation = racer.race(List.of(first, second), "remote", pair -> {
                if (pair.equals(first)) {
                    return new StubAttempt(pending, cancelled);
                }
                return new StubAttempt(CompletableFuture.completedFuture(winner), cancelled);
            });
            DirectConnectionResult result = operation.completion().toCompletableFuture().get(2, TimeUnit.SECONDS);
            assertEquals(winner, result.session());
            assertEquals(1, cancelled.get());
        }
    }

    /**
     * Proves that an attempt that times out is cancelled, so it cannot connect after the race stopped waiting for
     * it, and the race reports no session.
     */
    @Test
    void anAttemptThatTimesOutIsCancelledSoItCannotConnectOnceTheRaceStoppedWaitingForIt() throws Exception {
        var cancelled = new AtomicInteger();

        try (CandidateRacer racer = new CandidateRacer(new ConnectionPolicy(4, 4, 1, java.time.Duration.ZERO, java.time.Duration.ofMillis(100), java.time.Duration.ofSeconds(2), 16))) {
            DirectConnectionResult result = racer.race(List.of(pair("192.0.2.1", 1)), "remote", pair -> new StubAttempt(new CompletableFuture<>(), cancelled)).completion().toCompletableFuture().get(2, TimeUnit.SECONDS);
            assertEquals(null, result.session());
            assertEquals(1, cancelled.get());
        }
    }

    // endregion

    // region Nested types

    /**
     * Represents one controllable candidate connection attempt.
     */
    private record StubAttempt(CompletableFuture<PeerSession> result, AtomicInteger cancelled) implements ConnectionAttempt {

        /**
         * Connects the cancellation.
         */
        @Override
        public CompletableFuture<PeerSession> connect(CandidateCancellation cancellation) {
            return result;
        }

        /**
         * Cancels.
         */
        @Override
        public void cancel() {
            cancelled.incrementAndGet();
            result.cancel(false);
        }
    }

    // endregion
}
