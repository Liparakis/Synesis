package org.synesis.workspace.lifecycle.lease;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.workspace.lifecycle.cleanup.inventory.LifecyclePathVerifier;

/**
 * Pins the JSON file a session lease record is persisted as.
 */
class SessionLeaseStoreFormatTest {

    // region Constants

    /**
     * Fixed creation and process start time, so the pinned bytes are deterministic.
     */
    private static final long CREATED_AT_EPOCH_MILLIS = 1_700_000_000_000L;

    /**
     * Project id of the lease under test.
     */
    private static final String PROJECT_ID = "project-a";

    /**
     * Connection instance id of the lease under test.
     */
    private static final String CONNECTION_ID = "connection-1";

    // endregion

    // region Fields

    /**
     * Temporary directory holding the control checkout.
     */
    @TempDir Path temp;

    /**
     * Control checkout whose project file names the workspace.
     */
    private Path controlRoot;

    /**
     * Administrative workspace of the control checkout, outside the temporary directory and removed after each test.
     */
    private Path workspaceRoot;

    // endregion

    // region Setup

    /**
     * Writes a project file with a unique project id and resolves the workspace root it selects.
     */
    @BeforeEach
    void createProject() throws IOException {
        controlRoot = temp.resolve("control");
        Files.createDirectories(controlRoot.resolve(".synesis"));
        Files.writeString(
                controlRoot.resolve(".synesis/project.json"),
                "{\"projectId\":\"p6-" + UUID.randomUUID() + "\"}",
                StandardCharsets.UTF_8);
        workspaceRoot = LifecyclePathVerifier.resolveWorkspaceRoot(controlRoot);
    }

    /**
     * Deletes the workspace, which lives outside the temporary directory and would otherwise leak.
     */
    @AfterEach
    void removeWorkspace() throws IOException {
        if (Files.exists(workspaceRoot)) {
            try (Stream<Path> files = Files.walk(workspaceRoot)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(file);
                }
            }
        }
    }

    // endregion

    // region Tests

    /**
     * Proves a saved lease has the pinned JSON bytes and loads back equal to the record.
     */
    @Test
    void leaseFileFormatAndRoundTrip() throws IOException {
        SessionLeaseRecord record =
                new SessionLeaseRecord(
                        1,
                        PROJECT_ID,
                        "codex",
                        CONNECTION_ID,
                        "sl1-worker",
                        "session-1",
                        new SessionProcessIdentity(4242L, "codex.exe", "codex app-server", CREATED_AT_EPOCH_MILLIS, "nonce-1"),
                        "1.2.3",
                        CREATED_AT_EPOCH_MILLIS,
                        1_700_000_001_000L,
                        SessionLeaseState.ACTIVE);
        var store = new SessionLeaseStore();

        store.save(controlRoot, record);

        assertEquals(
                """
        {"schemaVersion":1,"projectId":"project-a","provider":"codex","connectionInstanceId":"connection-1","workerNodeId":"sl1-worker","sessionId":"session-1","synesisVersion":"1.2.3","createdAtEpochMillis":1700000000000,"lastHeartbeatEpochMillis":1700000001000,"leaseState":"ACTIVE","processIdentity":{"pid":4242,"executableIdentity":"codex.exe","commandLine":"codex app-server","processStartTime":1700000000000,"connectionNonce":"nonce-1"}}""",
                Files.readString(
                        workspaceRoot.resolve("admin/session-leases/connection-1.json"), StandardCharsets.UTF_8));
        assertEquals(Optional.of(record), store.load(controlRoot, CONNECTION_ID));
    }

    /**
     * Proves two threads saving the same lease repeatedly never fail and leave a file that still loads as the record.
     */
    @Test
    void concurrentSavesOfOneLeaseNeverFailAndLeaveAParsableFile() throws Exception {
        SessionLeaseRecord record =
                new SessionLeaseRecord(
                        1, PROJECT_ID, "codex", CONNECTION_ID, "sl1-worker", "session-1",
                        new SessionProcessIdentity(4242L, "codex.exe", "codex app-server", CREATED_AT_EPOCH_MILLIS, "nonce-1"),
                        "1.2.3", CREATED_AT_EPOCH_MILLIS, 1_700_000_001_000L, SessionLeaseState.ACTIVE);
        var store = new SessionLeaseStore();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.List<java.util.concurrent.Future<?>> writers = new java.util.ArrayList<>();
            for (int thread = 0; thread < 2; thread++) {
                writers.add(pool.submit(() -> {
                    for (int save = 0; save < 200; save++) {
                        store.save(controlRoot, record);
                    }
                    return null;
                }));
            }
            for (java.util.concurrent.Future<?> writer : writers) {
                writer.get();
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(Optional.of(record), store.load(controlRoot, CONNECTION_ID));
    }

    // endregion
}
