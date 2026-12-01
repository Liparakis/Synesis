package org.synesis.cli.daemon;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * D8 of the 2026-10-26 real runs: a command never silently uses a daemon of another build.
 */
final class DaemonBuildTest {

    /**
     * Proves that a daemon reporting this build's identity passes the build check.
     */
    @Test
    void aDaemonOfThisBuildIsAccepted() {
        assertDoesNotThrow(() -> DaemonClient.requireSameBuild(Map.of("ok", true, "build", BuildInfo.identity()), 42L));
    }

    /**
     * Proves that a daemon of another build is refused with a message naming both builds and a fix naming the daemon
     * process.
     */
    @Test
    void aDaemonOfAnotherBuildIsRefusedWithAMessageAndAFixNamingItsProcess() {
        var other = assertThrows(DaemonBuildMismatchException.class, () -> DaemonClient.requireSameBuild(Map.of("ok", true, "build", "0.0.68 abc 2026-01-01T00:00:00Z"), 4242L));

        assertTrue(other.userMessage().contains("0.0.68 abc") && other.userMessage().contains(BuildInfo.identity()), other.userMessage());
        assertTrue(other.fix().contains("4242"), other.fix());
        assertEquals("daemon_build_mismatch", other.getMessage());
    }

    /**
     * Proves that a daemon whose answer carries no build identity is treated as a daemon of another build.
     */
    @Test
    void aDaemonThatNamesNoBuildIsAnotherBuild() {
        assertThrows(DaemonBuildMismatchException.class, () -> DaemonClient.requireSameBuild(Map.of("ok", true, "state", "RUNNING"), 7L));
    }
}
