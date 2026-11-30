package org.synesis.link.overlay;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import org.synesis.link.session.PeerSession;

/**
 * Adapts the logical overlay to the existing bounded authenticated application stream while
 * preserving one {@link PeerSession} per physical peer.
 */
public final class OverlayPeerSessionBridge {

    // region Constants

    /**
     * The empty response every inbound overlay payload gets; the outcome travels in the completion, not the bytes.
     */
    private static final byte[] NO_RESPONSE = new byte[0];

    // endregion

    // region Constructors

    /**
     * Not instantiable: the class holds static adapters.
     */
    private OverlayPeerSessionBridge() {
    }

    // endregion

    // region Adapters

    /**
     * Creates an outbound transport binding for one direct peer session.
     *
     * @param session authenticated direct peer session
     * @return overlay transport binding
     */
    public static OverlayForwarder.PeerTransport outbound(PeerSession session) {
        Objects.requireNonNull(session, "session");
        return frame -> session.requestApplication(frame.encoded()).thenApply(response -> null);
    }

    /**
     * Creates an inbound callback that accepts bounded membership updates, topology propagation, and
     * opaque routed frames.
     *
     * @param forwarder             local logical-message forwarder
     * @param topologyPropagation   local topology propagation component
     * @param membershipPropagation local membership propagation component
     * @param clock                 time source for expiry and replay checks
     * @return callback suitable for {@link PeerSession.ApplicationStreamHandler}
     */
    public static PeerSession.ApplicationStreamHandler inbound(OverlayForwarder forwarder, OverlayTopologyPropagation topologyPropagation, OverlayMembershipPropagation membershipPropagation,
            Clock clock) {
        Objects.requireNonNull(forwarder, "forwarder");
        Objects.requireNonNull(topologyPropagation, "topology propagation");
        Objects.requireNonNull(membershipPropagation, "membership propagation");
        Objects.requireNonNull(clock, "clock");
        return (remoteNodeId, payload) -> {
            try {
                if (OverlayMembershipPropagationFrame.hasMagic(payload)) {
                    return membershipPropagation.receive(remoteNodeId, OverlayMembershipPropagationFrame.decode(payload), Instant.now(clock)).thenApply(ignored -> NO_RESPONSE);
                }
                if (OverlayTopologyPropagationFrame.hasMagic(payload)) {
                    return topologyPropagation.receive(remoteNodeId, OverlayTopologyPropagationFrame.decode(payload), Instant.now(clock)).thenApply(ignored -> NO_RESPONSE);
                }
                return forwarder.forwardFrom(remoteNodeId, OverlayForwardingFrame.decode(payload), Instant.now(clock)).thenApply(ignored -> NO_RESPONSE);
            } catch (IOException | GeneralSecurityException | RuntimeException failure) {
                return CompletableFuture.failedFuture(failure);
            }
        };
    }

    // endregion
}
