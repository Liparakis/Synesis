package org.synesis.link.candidate;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.SecureRandom;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Optional server-reflexive candidate provider backed by a caller-owned STUN transport.
 *
 * <p>The provider owns no socket and therefore cannot accidentally move the mapping to a second UDP socket. Configure
 * it only when the supplied transport is tied to the Link QUIC socket.
 */
public final class StunCandidateProvider implements CandidateProvider {

    // region Constants

    /**
     * The provider identifier.
     */
    private static final String ID = "stun";

    /**
     * Source of transaction IDs, which must be unpredictable so an off-path host cannot forge a response.
     */
    private static final SecureRandom RANDOM = new SecureRandom();

    // endregion

    // region Fields

    /**
     * The configured STUN server.
     */
    private final InetSocketAddress server;

    /**
     * The priority of the discovered candidate.
     */
    private final int priority;

    /**
     * The caller-owned same-socket transport.
     */
    private final StunBindingTransport transport;

    // endregion

    // region Constructors

    /**
     * Creates a bounded STUN candidate provider.
     *
     * @param server    configured STUN server endpoint
     * @param priority  positive candidate priority
     * @param transport caller-owned same-socket transport
     * @throws IllegalArgumentException when the server is unresolved or has no port, or the priority is not positive
     */
    public StunCandidateProvider(InetSocketAddress server, int priority, StunBindingTransport transport) {
        this.server = Objects.requireNonNull(server, "STUN server");
        this.transport = Objects.requireNonNull(transport, "STUN transport");
        if (server.isUnresolved() || server.getPort() < 1 || priority < 1) {
            throw new IllegalArgumentException("STUN server or candidate priority is invalid");
        }

        this.priority = priority;
    }

    // endregion

    // region Public methods

    /**
     * Returns the provider identifier.
     *
     * @return stable non-sensitive provider identifier
     */
    @Override
    public String id() {
        return ID;
    }

    /**
     * Starts one Binding transaction.
     *
     * @param cancellation cooperative cancellation signal
     * @return one server-reflexive candidate
     */
    @Override
    public CompletionStage<List<Candidate>> gather(CandidateCancellation cancellation) {
        Objects.requireNonNull(cancellation, "cancellation");
        if (cancellation.isCancelled()) {
            return CompletableFuture.failedFuture(new CancellationException("STUN gathering cancelled"));
        }

        var transactionId = new byte[StunBindingMessage.TRANSACTION_ID_BYTES];
        RANDOM.nextBytes(transactionId);
        return transport.request(server, StunBindingMessage.bindingRequest(transactionId), cancellation).thenApply(response -> candidate(response, transactionId, cancellation));
    }

    // endregion

    // region Private helpers

    /**
     * Turns a Binding response into the server-reflexive candidate.
     *
     * @param response      the response bytes
     * @param transactionId the request's transaction ID
     * @param cancellation  cooperative cancellation signal
     * @return the one candidate
     * @throws CancellationException    when the operation was cancelled meanwhile
     * @throws IllegalArgumentException when the response is invalid
     */
    private List<Candidate> candidate(byte[] response, byte[] transactionId, CandidateCancellation cancellation) {
        if (cancellation.isCancelled()) {
            throw new CancellationException("STUN gathering cancelled");
        }

        try {
            var mapped = StunBindingMessage.xorMappedAddress(response, transactionId);
            return List.of(new Candidate(CandidateType.SERVER_REFLEXIVE, mapped.getAddress(), mapped.getPort(), priority));
        } catch (IOException exception) {
            throw new IllegalArgumentException("invalid STUN response", exception);
        }
    }

    // endregion
}
