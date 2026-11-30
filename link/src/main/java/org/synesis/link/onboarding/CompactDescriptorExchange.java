package org.synesis.link.onboarding;

import java.time.Instant;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.synesis.link.candidate.CandidateDescriptor;
import org.synesis.link.protocol.AuthenticatedDescriptorExchange;
import org.synesis.link.session.PeerSession;

/**
 * Authenticated descriptor exchange that follows a compact one-way session.
 *
 * <p>This is separate from {@link Onboarding} because it holds the identity and expiry checks that bind the exchanged
 * descriptor to the compact invitation on both the host side (incoming request) and the joiner side (response),
 * independent of how either side set up its transport. A descriptor is accepted only when it is signed by the
 * session's authenticated peer and currently valid.
 */
final class CompactDescriptorExchange {

    // region Constants

    /**
     * The longest the joiner waits for the host's response, in seconds.
     */
    private static final long RESPONSE_SECONDS = 10;

    // endregion

    // region Constructors

    /**
     * Not instantiable: the class holds static operations.
     */
    private CompactDescriptorExchange() {
    }

    // endregion

    // region Exchange

    /**
     * Returns the host's application handler: it answers a descriptor request with the local descriptor and passes
     * every other payload to {@code delegate}.
     *
     * @param localDescriptor  the host's descriptor, once ready
     * @param remoteDescriptor completes with the joiner's verified descriptor, or the failure
     * @param delegate         handles other payloads, or {@code null}
     * @return the handler
     */
    static PeerSession.ApplicationStreamHandler compactApplicationHandler(AtomicReference<CandidateDescriptor> localDescriptor,
            CompletableFuture<CandidateDescriptor> remoteDescriptor, PeerSession.ApplicationStreamHandler delegate) {
        return (remoteNodeId, payload) -> {
            if (!AuthenticatedDescriptorExchange.looksLike(payload)) {
                return delegate == null ? CompletableFuture.failedFuture(new IllegalStateException("no application handler is installed")) : delegate.handle(remoteNodeId, payload);
            }

            try {
                var received = AuthenticatedDescriptorExchange.decodeRequest(payload);
                if (!remoteNodeId.equals(received.nodeId()) || !received.isValidAt(Instant.now(), CandidateDescriptor.DEFAULT_CLOCK_SKEW)) {
                    throw new IllegalArgumentException("remote descriptor does not match session identity");
                }

                var local = localDescriptor.get();
                if (local == null) {
                    throw new IllegalStateException("local descriptor is not ready");
                }

                remoteDescriptor.complete(received);
                return CompletableFuture.completedFuture(AuthenticatedDescriptorExchange.response(local));
            } catch (Exception failure) {
                remoteDescriptor.completeExceptionally(failure);
                return CompletableFuture.failedFuture(failure);
            }
        };
    }

    /**
     * Sends the joiner's descriptor and checks the host's response is bound to the invitation.
     *
     * @param session              the authenticated session
     * @param localDescriptor      the joiner's descriptor
     * @param expectedRemoteNodeId the host's node ID
     * @param expectedRemoteKey    the host's public key
     * @param expiresAt            the invitation's expiry, which the descriptor may not outlive
     * @return the host's verified descriptor
     * @throws Exception when the exchange fails or the descriptor is not bound to the invitation
     */
    static CandidateDescriptor exchangeDescriptor(PeerSession session, CandidateDescriptor localDescriptor, String expectedRemoteNodeId, byte[] expectedRemoteKey,
            Instant expiresAt) throws Exception {
        var response = session.requestApplication(AuthenticatedDescriptorExchange.request(localDescriptor)).toCompletableFuture().get(RESPONSE_SECONDS, TimeUnit.SECONDS);
        var remote = AuthenticatedDescriptorExchange.decodeResponse(response);
        if (!remote.nodeId().equals(expectedRemoteNodeId) || !Arrays.equals(remote.publicKeyEncoded(), expectedRemoteKey)
                || !remote.isValidAt(Instant.now(), CandidateDescriptor.DEFAULT_CLOCK_SKEW) || remote.expiresAt().isAfter(expiresAt)) {
            throw new IllegalArgumentException("remote descriptor is not bound to the invitation");
        }

        return remote;
    }

    // endregion
}
