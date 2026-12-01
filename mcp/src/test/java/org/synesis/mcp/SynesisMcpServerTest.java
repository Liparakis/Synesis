package org.synesis.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * Verifies fail-closed MCP launcher argument admission.
 */
class SynesisMcpServerTest {

    /**
     * Proves that a retired {@code --project} launch argument is refused with exit code 2 instead of being honoured.
     */
    @Test
    void projectLaunchArgumentIsRemoved() {
        assertEquals(2, SynesisMcpServer.execute(new String[]{"--project", "C:/fixture"}));
    }

    /**
     * Proves that the wait hold defaults to twenty seconds and only a value from zero to thirty seconds overrides
     * it.
     */
    @Test
    void waitHoldIsTwentySecondsUnlessZeroToThirtyIsConfigured() {
        java.time.Duration twenty = java.time.Duration.ofSeconds(20);
        assertEquals(twenty, SynesisMcpServer.waitHold(null));
        assertEquals(twenty, SynesisMcpServer.waitHold(""));
        assertEquals(twenty, SynesisMcpServer.waitHold("  "));
        assertEquals(java.time.Duration.ZERO, SynesisMcpServer.waitHold("0"));
        assertEquals(java.time.Duration.ofSeconds(30), SynesisMcpServer.waitHold("30"));
        assertEquals(twenty, SynesisMcpServer.waitHold("31"));
        assertEquals(twenty, SynesisMcpServer.waitHold("-1"));
        assertEquals(twenty, SynesisMcpServer.waitHold("abc"));
    }
}
