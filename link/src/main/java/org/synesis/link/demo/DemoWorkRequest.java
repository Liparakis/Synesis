package org.synesis.link.demo;

import java.util.Objects;
import java.util.UUID;

/**
 * One bounded request in the demo-only {@code synesis-demo-work/1} protocol.
 *
 * <p>The only accepted operation is {@link #DESCRIBE_SESSION}, which also bounds the encoded size.
 *
 * @param requestId stable correlation ID
 * @param operation fixed operation name
 */
public record DemoWorkRequest(UUID requestId, String operation) {

    /**
     * The only operation implemented by the demonstration.
     */
    public static final String DESCRIBE_SESSION = "describe-session";

    /**
     * Validates the fixed operation.
     */
    public DemoWorkRequest {
        Objects.requireNonNull(requestId, "request ID");
        Objects.requireNonNull(operation, "operation");
        if (!DESCRIBE_SESSION.equals(operation)) {
            throw new IllegalArgumentException("unsupported demo operation");
        }
    }
}
