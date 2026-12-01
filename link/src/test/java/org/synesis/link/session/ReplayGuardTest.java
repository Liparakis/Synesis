package org.synesis.link.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.link.protocol.HandshakeProof;
import org.synesis.link.protocol.HandshakeRole;
import org.synesis.link.protocol.HandshakeTranscript;
import org.synesis.link.protocol.ProtocolVersion;

/**
 * A guard with a store keeps what it accepted before the handshake is handed on, and a guard rebuilt from it refuses
 * the same handshake again.
 */
final class ReplayGuardTest {

    // region Fields

    /**
     * The kept.
     */
    private final Set<String> kept = new LinkedHashSet<>();

    // endregion

    // region Helpers

    /**
     * Stores.
     */
    private ReplayGuard.Store store() {
        return fingerprints -> {
            kept.clear();
            kept.addAll(fingerprints);
        };
    }

    // endregion

    // region Tests

    /**
     * Proves that a handshake accepted before a restart is refused by a guard reloaded from the kept fingerprints.
     */
    @Test
    void aHandshakeAcceptedBeforeARestartIsRefusedAfterIt() throws Exception {
        NodeIdentity initiator = NodeIdentity.generate();
        NodeIdentity responder = NodeIdentity.generate();
        HandshakeTranscript transcript = HandshakeTranscript.forIdentities(ProtocolVersion.V1, UUID.randomUUID(), 4, 9, new byte[]{1, 2, 3}, new byte[]{4, 5, 6}, initiator, responder);
        HandshakeProof initiatorProof = SessionAuthenticator.createProof(initiator, transcript, HandshakeRole.INITIATOR);
        HandshakeProof responderProof = SessionAuthenticator.createProof(responder, transcript, HandshakeRole.RESPONDER);

        SessionAuthenticator.establish(responder, initiator.nodeId(), transcript, responderProof, initiatorProof, new ReplayGuard(8, Set.of(), store()), Instant.EPOCH);

        assertEquals(1, kept.size());
        var restarted = new ReplayGuard(8, kept, store());
        assertThrows(IllegalStateException.class, () -> SessionAuthenticator.establish(responder, initiator.nodeId(), transcript, responderProof, initiatorProof, restarted, Instant.EPOCH));
    }

    /**
     * Proves that the fingerprint is handed to the store when it is accepted, and that accepting it again is
     * refused.
     */
    @Test
    void theFingerprintIsKeptBeforeAcceptReturns() {
        var guard = new ReplayGuard(8, Set.of(), store());

        assertTrue(guard.accept("a"));
        assertEquals(Set.of("a"), kept);
        assertFalse(guard.accept("a"));
    }

    /**
     * Proves that a fingerprint the store fails to keep is not accepted, and is accepted once the store works again.
     */
    @Test
    void aFingerprintThatCannotBeKeptIsNotAccepted() {
        boolean[] failing = {true};
        var guard = new ReplayGuard(8, Set.of(), fingerprints -> {
            if (failing[0]) {
                throw new IOException("disk full");
            }
        });

        assertThrows(IllegalStateException.class, () -> guard.accept("a"));
        failing[0] = false;
        assertTrue(guard.accept("a"));
    }

    /**
     * Proves that a reloaded guard keeps its capacity: a known fingerprint is refused, a new one over capacity is
     * refused, and a reload larger than the capacity is invalid.
     */
    @Test
    void capacityHoldsAcrossAReload() {
        var first = new ReplayGuard(2, Set.of(), store());
        first.accept("a");
        first.accept("b");

        var reloaded = new ReplayGuard(2, kept, store());

        assertFalse(reloaded.accept("a"));
        assertThrows(IllegalStateException.class, () -> reloaded.accept("c"));
        assertEquals(Set.of("a", "b"), kept);
        assertThrows(IllegalArgumentException.class, () -> new ReplayGuard(1, Set.of("a", "b"), store()));
    }

    // endregion
}
