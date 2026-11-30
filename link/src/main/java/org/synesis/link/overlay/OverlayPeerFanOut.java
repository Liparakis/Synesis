package org.synesis.link.overlay;

import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

/**
 * Sends one propagation frame to every allowed direct peer at once, shared by membership and topology propagation.
 *
 * <p>Every allowed peer is attempted at once: a peer whose send fails or never completes must not keep the update
 * from the others. A failure is reported only after every send has settled.
 */
final class OverlayPeerFanOut {

    // region Constructors

    /**
     * Not instantiable: the class holds one static operation.
     */
    private OverlayPeerFanOut() {
    }

    // endregion

    // region Fan-out

    /**
     * Sends to every peer but the excluded one that the current membership allows.
     *
     * @param peers               the bound peers
     * @param excludedPeer        the peer the frame came from, or {@code null}
     * @param membership          the current membership view
     * @param send                sends the frame on one transport
     * @param noCompletionMessage the failure message of a transport that returns no completion
     * @param <T>                 the transport type
     * @return completes when every send settled, failing with the first synchronous failure or else a send's failure
     */
    static <T> CompletionStage<Void> sendToAll(Map<String, T> peers, String excludedPeer, OverlayMembershipView membership, Function<T, CompletionStage<Void>> send,
            String noCompletionMessage) {
        var sends = new ArrayList<CompletableFuture<Void>>();
        Throwable firstFailure = null;
        for (var entry : peers.entrySet()) {
            if (entry.getKey().equals(excludedPeer) || !membership.current().allows(entry.getKey())) {
                continue;
            }

            Throwable failure = null;
            try {
                var completion = send.apply(entry.getValue());
                if (completion == null) {
                    failure = new IllegalStateException(noCompletionMessage);
                } else {
                    sends.add(completion.toCompletableFuture());
                }
            } catch (RuntimeException thrown) {
                failure = thrown;
            }
            if (firstFailure == null) {
                firstFailure = failure;
            }
        }
        var settled = CompletableFuture.allOf(sends.toArray(CompletableFuture[]::new));
        if (firstFailure == null) {
            return settled;
        }

        var reported = firstFailure;
        return settled.handle((ignored, alsoFailed) -> null).thenCompose(ignored -> CompletableFuture.<Void>failedFuture(reported));
    }

    // endregion
}
