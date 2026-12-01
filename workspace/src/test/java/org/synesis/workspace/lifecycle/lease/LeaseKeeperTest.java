package org.synesis.workspace.lifecycle.lease;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.workspace.application.ProjectApplicationService;

/**
 * The run controller keeps the session of an agent whose process has stopped and that it will start
 * again on the same connection (ADR-0099, amendment). In the overnight run every wait closed the lease
 * and the lane went to recovery within seconds.
 */
class LeaseKeeperTest {

    // region Constants

    /**
     * Directory name of the initialised control checkout under the temporary directory.
     */
    private static final String CONTROL_REPO = "control-repo";

    /**
     * Project id of every lease under test.
     */
    private static final String PROJECT_ID = "proj-1";

    /**
     * Provider name of every lease under test.
     */
    private static final String PROVIDER = "codex";

    /**
     * Worker node id of every lease under test.
     */
    private static final String WORKER_NODE = "node";

    /**
     * Session id of every lease under test.
     */
    private static final String SESSION_ID = "sess-1";

    // endregion

    // region Fields

    /**
     * Lease service under test, using the real process inspector.
     */
    private final SessionLeaseService leases = new SessionLeaseService();

    /**
     * Default lease policy, which uses the system clock.
     */
    private final SessionLeasePolicy policy = new SessionLeasePolicy();

    /**
     * Store the leases are persisted in.
     */
    private final SessionLeaseStore store = new SessionLeaseStore();

    // endregion

    // region Tests

    /**
     * Proves once the keeper takes over a lease its stopped child's close no longer ends it, the lease stays live, and a resumed server on the same connection renews it.
     */
    @Test
    void theKeeperOfAStoppedChildKeepsItsSessionActiveAndTheChildsCloseNoLongerEndsIt(@TempDir Path temp) throws Exception {
        Path root = project(temp);
        Process child = longLivedChild();
        try {
            lease(root, "conn-kept", identityOf(child.toHandle()));
            assertTrue(leases.keep(root, "conn-kept", policy));
            child.destroy();
            child.waitFor(10, TimeUnit.SECONDS);

            // The child's MCP server closing at end of input names a process the lease no longer does
            assertFalse(leases.markClosedCleanly(root, "conn-kept", child.pid()));
            SessionLeaseRecord kept = store.load(root, "conn-kept").orElseThrow();
            assertEquals(ProcessHandle.current().pid(), kept.processIdentity().pid());
            assertLive(leases.evaluateLiveness(kept, policy));

            // A resumed MCP server on the same connection renews the kept lease
            SessionLeaseRecord renewed = leases.createOrRenewLease(root, PROJECT_ID, PROVIDER, "conn-kept", WORKER_NODE, SESSION_ID, policy);
            assertEquals(ProcessHandle.current().pid(), renewed.processIdentity().pid());
            assertLive(leases.evaluateLiveness(renewed, policy));
        } finally {
            child.destroyForcibly();
        }
    }

    /**
     * Proves a lease naming a process that does not descend from this one is not kept and keeps naming that process.
     */
    @Test
    void aProcessCannotKeepTheSessionOfAProcessItDidNotStart(@TempDir Path temp) throws Exception {
        Path root = project(temp);
        ProcessHandle foreign = foreignProcess();
        try {
            assertTrue(ProcessHandle.current().descendants().noneMatch(process -> process.pid() == foreign.pid()), "the foreign process must not descend from this one");
            lease(root, "conn-foreign", identityOf(foreign));

            assertFalse(leases.keep(root, "conn-foreign", policy));
            assertEquals(foreign.pid(), store.load(root, "conn-foreign").orElseThrow().processIdentity().pid());
        } finally {
            foreign.destroyForcibly();
        }
    }

    /**
     * Proves a reserved keeper that is foreign to the opener, or already dead, is ignored and the opener names itself in the lease.
     */
    @Test
    void aReservationNamingAProcessTheOpenerDoesNotDescendFromOrADeadOneNamesNobody(@TempDir Path temp) throws Exception {
        Path root = project(temp);
        long self = ProcessHandle.current().pid();
        ProcessHandle foreign = foreignProcess();
        Process child = longLivedChild();
        try {
            long foreignStart = foreign.info().startInstant().orElseThrow().toEpochMilli();
            store.saveKeeper(root, "conn-foreign-keeper", foreign.pid(), foreignStart);
            assertEquals(self, leases.createOrRenewLease(root, PROJECT_ID, PROVIDER, "conn-foreign-keeper", WORKER_NODE, SESSION_ID, policy).processIdentity().pid());

            long childStart = child.toHandle().info().startInstant().orElseThrow().toEpochMilli();
            child.destroyForcibly();
            child.waitFor(10, TimeUnit.SECONDS);
            store.saveKeeper(root, "conn-dead-keeper", child.pid(), childStart);
            assertEquals(self, leases.createOrRenewLease(root, PROJECT_ID, PROVIDER, "conn-dead-keeper", WORKER_NODE, SESSION_ID, policy).processIdentity().pid());
        } finally {
            foreign.destroyForcibly();
            child.destroyForcibly();
        }
    }

    /**
     * Proves a cleanly closed lease stays closed when a keeper asks for it and a connection that never opened a lease is not created.
     */
    @Test
    void aClosedLeaseIsNotReopenedAndAMissingOneIsNotCreated(@TempDir Path temp) throws Exception {
        Path root = project(temp);
        Process child = longLivedChild();
        try {
            lease(root, "conn-closed", identityOf(child.toHandle()));
            assertTrue(leases.markClosedCleanly(root, "conn-closed", child.pid()));

            assertFalse(leases.keep(root, "conn-closed", policy));
            assertEquals(SessionLeaseState.CLOSED_CLEANLY, store.load(root, "conn-closed").orElseThrow().leaseState());
            assertFalse(leases.keep(root, "conn-never-opened", policy));
            assertTrue(store.load(root, "conn-never-opened").isEmpty());
        } finally {
            child.destroyForcibly();
        }
    }

    // endregion

    // region Helpers

    /**
     * Asserts the lease state reads as a live keeper.
     */
    private static void assertLive(SessionLeaseState state) {
        assertTrue(state == SessionLeaseState.ACTIVE || state == SessionLeaseState.AMBIGUOUS, state.toString());
    }

    /**
     * Creates and initialises a control checkout under the temporary directory.
     */
    private static Path project(Path temp) throws Exception {
        var root = temp.resolve(CONTROL_REPO);
        Files.createDirectories(root);
        new ProjectApplicationService().init(root);
        return root;
    }

    /**
     * Saves an active lease for the connection that names the given process identity.
     */
    private void lease(Path root, String connection, SessionProcessIdentity identity) throws Exception {
        long now = System.currentTimeMillis();
        store.save(root, new SessionLeaseRecord(1, PROJECT_ID, PROVIDER, connection, WORKER_NODE, SESSION_ID, identity, "0.1.0-SNAPSHOT", now, now, SessionLeaseState.ACTIVE));
    }

    /**
     * Builds the process identity a lease would record for the process handle.
     */
    private static SessionProcessIdentity identityOf(ProcessHandle process) {
        String executable = process.info().command().orElse("java");
        long start = process.info().startInstant().map(Instant::toEpochMilli).orElse(-1L);
        return new SessionProcessIdentity(process.pid(), executable, process.info().commandLine().orElse(executable), start, "nonce");
    }

    /**
     * Starts a child process that stays alive for a minute, with its output discarded.
     */
    private static Process longLivedChild() throws Exception {
        List<String> command = windows() ? List.of("ping", "-n", "60", "127.0.0.1") : List.of("sleep", "60");
        return new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
    }

    /**
     * Returns a live process this JVM did not start.
     */
    private static ProcessHandle foreignProcess() throws Exception {
        List<String> launcher = windows()
                ? List.of("powershell", "-NoProfile", "-NonInteractive", "-Command", "(Start-Process ping -ArgumentList '-n','60','127.0.0.1' -WindowStyle Hidden -PassThru).Id")
                : List.of("sh", "-c", "sleep 60 >/dev/null 2>&1 & echo $!");
        Process started = new ProcessBuilder(launcher).redirectErrorStream(true).start();
        List<String> output = new String(started.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).strip().lines().toList();
        assertTrue(started.waitFor(60, TimeUnit.SECONDS), "launcher did not exit");
        return ProcessHandle.of(Long.parseLong(output.getLast().strip())).orElseThrow();
    }

    /**
     * Tells whether the tests run on Windows.
     */
    private static boolean windows() {
        return System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win");
    }

    // endregion
}
