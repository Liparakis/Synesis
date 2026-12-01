package org.synesis.link.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.junit.jupiter.api.Test;
import org.synesis.link.demo.DemoWorkRequest;
import org.synesis.link.demo.DemoWorkResult;
import org.synesis.link.demo.DemoWorkStatus;
import org.synesis.link.protocol.ProtocolVersion;

/**
 * Verifies authenticated demo-work binding ownership and lifecycle rules.
 */
final class DemoWorkBindingTest {

    // region Helpers

    /**
     * Returns the session.
     */
    private static PeerSession session(StubWork binding) {
        var session = new PeerSession("local", "remote", new byte[]{1}, UUID.randomUUID(), 1, 1, ProtocolVersion.V1, java.time.Instant.EPOCH);
        session.attachControl(binding);
        return session;
    }

    // endregion

    // region Tests

    /**
     * Proves that a demo work request on a session whose control stream is not ready fails with an illegal state.
     */
    @Test
    void applicationWorkRequiresControlReadiness() {
        PeerSession session = session(new StubWork(false));
        assertThrows(IllegalStateException.class, () -> session.requestDemoWork(new DemoWorkRequest(UUID.randomUUID(), "describe-session")));
    }

    /**
     * Proves that a ready session passes one demo work request to the control binding and returns its OK result.
     */
    @Test
    void readySessionDelegatesOneBoundedRequest() {
        var binding = new StubWork(true);
        PeerSession session = session(binding);
        DemoWorkResult result = session.requestDemoWork(new DemoWorkRequest(UUID.randomUUID(), "describe-session")).toCompletableFuture().join();
        assertEquals(DemoWorkStatus.OK, result.status());
    }

    // endregion

    // region Nested types

    /**
     * Provides controlled demo-work state for binding tests.
     */
    @SuppressWarnings("ClassCanBeRecord")
    private static final class StubWork implements PeerSession.ControlBinding {

        /**
         * The ready.
         */
        private final boolean ready;

        /**
         * Creates the stub work.
         */
        private StubWork(boolean ready) {
            this.ready = ready;
        }

        /**
         * Tells whether ready.
         */
        @Override
        public boolean isReady() {
            return ready;
        }

        /**
         * Closes the gracefully.
         */
        @Override
        public CompletionStage<Void> closeGracefully(SessionCloseReason reason) {
            return CompletableFuture.completedFuture(null);
        }

        /**
         * Returns the terminal completion.
         */
        @Override
        public CompletionStage<Void> terminalCompletion() {
            return CompletableFuture.completedFuture(null);
        }

        /**
         * Closes the reason.
         */
        @Override
        public SessionCloseReason closeReason() {
            return null;
        }

        /**
         * Returns the liveness state.
         */
        @Override
        public LivenessState livenessState() {
            return LivenessState.LIVE;
        }

        /**
         * Returns the liveness metrics.
         */
        @Override
        public LivenessMetrics livenessMetrics() {
            return new LivenessMetrics(0, 0, 0, 0, 0, Duration.ZERO, Duration.ZERO, 0, 0, 0, 0, 0);
        }

        /**
         * Adds the liveness listener.
         */
        @Override
        public void addLivenessListener(LivenessListener listener) {
        }

        /**
         * Removes the liveness listener.
         */
        @Override
        public void removeLivenessListener(LivenessListener listener) {
        }

        /**
         * Returns the demo work binding.
         */
        @Override
        public PeerSession.DemoWorkBinding demoWorkBinding() {
            return request -> CompletableFuture.completedFuture(new DemoWorkResult(request.requestId(), DemoWorkStatus.OK, "control-ready"));
        }
    }

    // endregion
}
