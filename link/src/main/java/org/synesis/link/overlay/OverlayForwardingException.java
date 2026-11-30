package org.synesis.link.overlay;

import java.io.Serial;
import java.security.GeneralSecurityException;
import java.util.Objects;

/**
 * Diagnosable fail-closed error from the bounded project forwarder.
 */
final class OverlayForwardingException extends GeneralSecurityException {

    // region Constants

    /**
     * Serialization version.
     */
    @Serial
    private static final long serialVersionUID = 1L;

    // endregion

    // region Fields

    /**
     * Categorized reason for the forwarding failure.
     */
    private final Failure failure;

    // endregion

    // region Constructors

    /**
     * Creates one categorized forwarding failure.
     *
     * @param failure bounded failure category
     * @param message diagnostic without payload or key material
     */
    public OverlayForwardingException(Failure failure, String message) {
        super(message);
        this.failure = Objects.requireNonNull(failure, "failure");
    }

    // endregion

    // region Public methods

    /**
     * Returns the bounded failure category.
     *
     * @return category
     */
    public Failure failure() {
        return failure;
    }

    // endregion

    /**
     * Bounded forwarding failure categories.
     */
    public enum Failure {
        /**
         * The frame names a different project.
         */
        PROJECT_MISMATCH,
        /**
         * The local or final node is not an active member.
         */
        UNAUTHORIZED_PROJECT,
        /**
         * The frame was already accepted by this forwarding node.
         */
        DUPLICATE,
        /**
         * The frame cannot consume another hop.
         */
        HOP_LIMIT_EXCEEDED,
        /**
         * No authorized peer-transit route is currently available.
         */
        NO_ROUTE,
        /**
         * A selected next hop has no usable transport binding.
         */
        NEXT_HOP_UNAVAILABLE,
        /**
         * The destination delivery callback is not available.
         */
        DESTINATION_UNAVAILABLE
    }
}
