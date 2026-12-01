package org.synesis.link.session;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import org.junit.jupiter.api.Test;
import org.synesis.link.protocol.ProtocolVersion;

/**
 * Verifies authenticated application-stream binding ownership and state.
 */
final class ApplicationStreamBindingTest {

    // region Helpers

    /**
     * Returns the session.
     */
    private static PeerSession session(boolean ready, boolean terminal) {
        var session = new PeerSession("local", "remote", new byte[]{1}, UUID.randomUUID(), 1, 1, ProtocolVersion.V1, java.time.Instant.EPOCH);
        session.attachControl(new StubControl(ready, terminal));
        return session;
    }

    // endregion

    // region Tests

    /**
     * Proves that an application request on a session whose control stream is not ready fails with an illegal state.
     */
    @Test
    void applicationExchangeRequiresControlReadiness() {
        PeerSession session = session(false, false);
        assertThrows(IllegalStateException.class, () -> session.requestApplication(new byte[]{1}));
    }

    /**
     * Proves that a ready session passes the payload to the control binding, returns its reply and reports the
     * remote node ID.
     */
    @Test
    void readySessionDelegatesOpaquePayloadAndExposesIdentity() {
        var expected = new byte[]{3, 2, 1};
        PeerSession session = session(true, false);
        assertEquals("remote", session.remoteNodeId());
        assertArrayEquals(expected, session.requestApplication(new byte[]{1, 2, 3}).toCompletableFuture().join());
    }

    /**
     * Proves that a session whose control stream has ended fails a new application request.
     */
    @Test
    void terminalBindingRejectsNewExchange() {
        PeerSession session = session(true, true);
        assertThrows(CompletionException.class, () -> session.requestApplication(new byte[]{1}).toCompletableFuture().join());
    }

    // endregion

    // region Nested types

    /**
     * Provides a controlled authenticated binding for stream tests.
     */
    @SuppressWarnings("ClassCanBeRecord")
    private static final class StubControl implements PeerSession.ControlBinding {

        // region Fields

        /**
         * The ready.
         */
        private final boolean ready;

        /**
         * The terminal.
         */
        private final boolean terminal;

        // endregion

        // region Constructors

        /**
         * Creates the stub control.
         */
        private StubControl(boolean ready, boolean terminal) {
            this.ready = ready;
            this.terminal = terminal;
        }

        // endregion

        // region Helpers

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
            return terminal ? CompletableFuture.completedFuture(null) : new CompletableFuture<>();
        }

        /**
         * Closes the reason.
         */
        @Override
        public SessionCloseReason closeReason() {
            return terminal ? SessionCloseReason.LOCAL_REQUEST : null;
        }

        /**
         * Returns the liveness state.
         */
        @Override
        public LivenessState livenessState() {
            return terminal ? LivenessState.CLOSED_GRACEFULLY : LivenessState.LIVE;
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
         * Returns the application stream binding.
         */
        @Override
        public PeerSession.ApplicationStreamBinding applicationStreamBinding() {
            return payload -> {
                if (terminal) {
                    return CompletableFuture.failedFuture(new IllegalStateException("terminal"));
                }
                byte[] reversed = payload.clone();
                for (int index = 0; index < reversed.length / 2; index++) {
                    byte value = reversed[index];
                    reversed[index] = reversed[reversed.length - index - 1];
                    reversed[reversed.length - index - 1] = value;
                }
                return CompletableFuture.completedFuture(reversed);
            };
        }

        // endregion
    }

    // endregion
}
