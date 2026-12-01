package org.synesis.cli.daemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Defines the bounded authenticated installation-daemon IPC contract.
 */
final class DaemonProtocolTest {

    /**
     * Proves that a request with a token, a supported operation and a project is parsed field by field.
     */
    @Test
    void parsesOnlySupportedAuthenticatedOperations() throws Exception {
        var request = DaemonProtocol.parse(DaemonProtocol.writeRequest(Map.of("token", "secret", "operation", "OPEN_PROJECT", "project", Path.of("C:\\projects\\one").toString())));

        assertEquals("secret", request.token());
        assertEquals(DaemonProtocol.Operation.OPEN_PROJECT, request.operation());
        assertEquals(Path.of("C:\\projects\\one").toString(), request.project());
    }

    /**
     * Proves that opening the UI needs no project while opening a project without one is rejected.
     */
    @Test
    void onlyOpeningANamedProjectRequiresAProject() throws Exception {
        assertEquals(null, DaemonProtocol.parse(DaemonProtocol.writeRequest(Map.of("token", "secret", "operation", "OPEN_UI"))).project());
        assertThrows(IOException.class, () -> DaemonProtocol.parse(DaemonProtocol.writeRequest(Map.of("token", "secret", "operation", "OPEN_PROJECT"))));
    }

    /**
     * Proves that text that is not JSON, an unknown operation and a request over the size limit are all rejected.
     */
    @Test
    void rejectsMalformedUnknownAndOversizedRequests() {
        assertThrows(IOException.class, () -> DaemonProtocol.parse("not-json"));
        assertThrows(IOException.class, () -> DaemonProtocol.parse(DaemonProtocol.writeRequest(Map.of("token", "secret", "operation", "SHELL"))));
        assertThrows(IOException.class, () -> DaemonProtocol.parse("x".repeat(DaemonProtocol.MAX_REQUEST_BYTES + 1)));
    }

    /**
     * Proves that a request without a token, or with a token over the length limit, is rejected.
     */
    @Test
    void rejectsMissingOrOverlongSensitiveFields() {
        assertThrows(IOException.class, () -> DaemonProtocol.parse(DaemonProtocol.writeRequest(Map.of("operation", "STATUS"))));
        assertThrows(IOException.class, () -> DaemonProtocol.parse(DaemonProtocol.writeRequest(Map.of("token", "x".repeat(DaemonProtocol.MAX_TOKEN_CHARS + 1), "operation", "STATUS"))));
    }

    /**
     * Proves that a held daemon lock refuses a second owner and can be acquired again once released.
     */
    @Test
    void singletonLockRejectsSecondOwnerAndReleasesOnClose() throws Exception {
        var lock = Files.createTempFile("synesis-daemon", ".lock");
        try (var first = DaemonLock.acquire(lock)) {
            assertTrue(first.isHeld());
            assertThrows(IOException.class, () -> DaemonLock.acquire(lock));
        }
        try (var second = DaemonLock.acquire(lock)) {
            assertTrue(second.isHeld());
        }
    }
}
