package org.synesis.link;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * Verifies the first stable protocol value.
 */
final class SynesisLinkTest {

    /**
     * Proves that the link protocol's ALPN identifier is synesis-link/1.
     */
    @Test
    void exposesTheV1Alpn() {
        assertEquals("synesis-link/1", SynesisLink.ALPN);
    }
}
