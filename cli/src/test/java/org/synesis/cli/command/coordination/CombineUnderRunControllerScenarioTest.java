package org.synesis.cli.command.coordination;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.cli.command.coordination.TestComputers.Computer;

import org.synesis.workspace.application.agent.run.AgentRunController;
import org.synesis.workspace.application.agent.run.ControllerConnections;
import org.synesis.workspace.application.agent.run.EventLogObserver;
import org.synesis.workspace.provider.ProviderIntegration.HeadlessOptions;
import org.synesis.workspace.provider.ProviderIntegration.HeadlessSession;

/**
 * Scenario S2 as the real run s5-run16 ran it (PC and VM, build remaster86, 2026-10-20): the higher computer's two agents are
 * started by a run controller, not stepped by the test. Apart, both computers change the same line of one file and the higher
 * computer's second agent writes a file of its own. Once an agent's lane is integrated and it has nothing to come back to, the
 * controller ends its connection, so its session is closed; a resumed agent gets a new connection and a new session. After
 * the heal the higher computer re-merges, Git cannot merge the file, one of its two agents takes the combine and the
 * re-merge's reviews are owed to the two original reviewers, both of which were closed long ago. s5-run16: the grants were
 * issued and released within 200 ms, the only live agent held the combine lane, the other was never woken, and the re-merge was
 * never reviewed. {@link OverlapAndCombineScenarioTest} drives six agents by hand, with a live reviewer for everything, and never ends a
 * connection.
 */
@Timeout(600)
final class CombineUnderRunControllerScenarioTest {

    // region Constants

    /**
     * The content that the combine must give shared.txt, with both computers' changes.
     */
    private static final String COMBINED = "one\ntwo, by the higher computer\ntwo, by the lower computer\nthree\n";

    // endregion

    // region Fields

    /**
     * The temporary directory under which the lab builds the computers of the scenario.
     */
    @TempDir
    Path temp;

    /**
     * The lab of linked computers that the scenario drives.
     */
    private ScenarioLab lab;

    /**
     * The threads on which the higher computer's run controller and its agents run.
     */
    private ExecutorService threads;

    /**
     * The scripted agent of each connection the controller opened.
     */
    private final Map<String, ScenarioAgent> byConnection = new ConcurrentHashMap<>();

    /**
     * What each controller-started agent does when its first process begins, by label.
     */
    private final Map<String, AgentScript> scripts = new ConcurrentHashMap<>();

    /**
     * The events of the run, kept to read a failure by.
     */
    private final List<String> events = new CopyOnWriteArrayList<>();

    /**
     * Held by the run's third process, which stands for an agent that is still working at the heal, so that the run is
     * not over before the combine.
     */
    private final java.util.concurrent.CountDownLatch released = new java.util.concurrent.CountDownLatch(1);

    /**
     * The scripted agent of each label the controller gave.
     */
    private final Map<String, ScenarioAgent> byLabel = new ConcurrentHashMap<>();

    /**
     * The computer with the higher node identifier, whose agents the run controller starts.
     */
    private Computer high;

    // endregion

    // region Setup

    /**
     * Opens a lab of linked computers and a thread pool for the run controller before each test.
     */
    @BeforeEach
    void linkedComputers() throws Exception {
        lab = ScenarioLab.open(temp);
        threads = Executors.newCachedThreadPool();
        high = lab.higher();
    }

    /**
     * Stops the threads and closes the lab, so nothing outlives its test.
     */
    @AfterEach
    void stop() {
        threads.shutdownNow();
        lab.close();
    }

    // endregion

    // region Tests

    /**
     * Proves that when a run controller runs the higher computer's agents and ends their connections, the combine of
     * the file both computers changed still lands and the mains end equal.
     */
    @Test
    void theCombineLandsAndMainEndsEqualWhenTheHigherComputersTwoAgentsAreRunByARunControllerThatEndsTheirConnections() throws Exception {
        theCombineLands(false);
    }

    /**
     * What a loaded machine did to the test above (ADR-0102 item 1, ADR-0098 step 5 item 40): both of the higher computer's
     * changes are published before the integration pass runs, so it integrates them as ONE advance and both higher agents
     * are authors of the combined snapshots. The pass is held off here until both have published, so this happens every time.
     * An author takes the combine, and a lower agent, which did not write the result, reviews it.
     */
    @Test
    void theCombineLandsWhenBothOfTheHigherComputersChangesAreIntegratedAsOneAdvance() throws Exception {
        theCombineLands(true);
    }

    // endregion

    // region Helpers

    /**
     * Runs the scenario: both computers change one line of one file apart, the higher computer's agents run under a run
     * controller, and after the heal the combine and its reviews must land.
     */
    private void theCombineLands(boolean oneAdvance) throws Exception {
        var low = lab.lower();
        var low1 = lab.agent(low, "low-1");
        var low2 = lab.agent(low, "low-2");
        // As in s5-run16 the two changes are integrated one after the other, so the file both computers changed is an advance of its own
        scripts.put("codex#1", agent -> {
            if (!oneAdvance) {
                lab.await("the second agent has published its change", () -> byLabel.containsKey("codex#2") && byLabel.get("codex#2").trace.stream().anyMatch(call -> call.startsWith("finish_lane")));
            }
            agent.claim("Change shared.txt on the higher computer", "shared.txt");
            agent.edit("shared.txt", "two", "two, by the higher computer");
            agent.publish();
        });
        scripts.put("codex#2", agent -> {
            agent.claim("Write high.txt", "high.txt");
            agent.create("high.txt", "written by the higher computer\n");
            agent.publish();
        });

        // Apart: the lower computer's agents are driven here, the higher computer's agents are started by its run controller
        lab.split();
        low1.claim("Change shared.txt on the lower computer", "shared.txt");
        low2.claim("Write low.txt", "low.txt");
        low1.edit("shared.txt", "two", "two, by the lower computer");
        low2.create("low.txt", "written by the lower computer\n");
        low1.publish();
        low2.publish();
        // One advance: no pass of the higher computer integrates anything until both of its changes are published
        var heldPass = oneAdvance ? OverlapAndCombineScenarioTest.takenWhenFree(high.location.coordinationDirectory()) : null;
        var controller = new AgentRunController(this::process, new EventLogObserver(high.location), new ControllerConnections(high.location.root()), System::currentTimeMillis, Thread::sleep);
        var request = new AgentRunController.Request(high.location.root(),
                List.of(spec(), spec(), spec()), "go", Duration.ofMinutes(8), Duration.ofMillis(300), 8);
        threads.submit(() -> {
            try {
                var result = controller.run(request, line -> events.add(java.time.LocalTime.now().toString().substring(0, 8) + " " + line));
                events.add(java.time.LocalTime.now().toString().substring(0, 8) + " RUN_RESULT " + result);
                return result;
            } catch (InterruptedException | IOException | RuntimeException failed) {
                events.add("RUN_FAILED " + failed);
                return null;
            }
        });
        lab.drive("the lower computer's two changes are on its main", () -> lab.hasOnBranch(low, "low.txt") && lab.onBranch(low, "shared.txt").contains("by the lower computer"), low1, low2);
        forgetTheLowerComputersSessions();
        if (heldPass != null) {
            lab.await("both of the higher computer's agents have published; events " + events,
                    () -> byLabel.size() >= 2 && byLabel.values().stream().filter(agent -> agent.trace.stream().anyMatch(call -> call.startsWith("finish_lane"))).count() >= 2);
            heldPass.close();
        }
        lab.await("the higher computer's two changes are on its main; events " + events, () -> lab.hasOnBranch(high, "high.txt") && lab.onBranch(high, "shared.txt").contains("by the higher computer"));
        lab.await("the controller has ended both agents' first processes; events " + events,
                () -> events.stream().anyMatch(event -> event.endsWith("AGENT_EXITED=codex#1 exitCode=0")) && events.stream().anyMatch(event -> event.endsWith("AGENT_EXITED=codex#2 exitCode=0")));

        assertTrue(new org.synesis.workspace.lifecycle.lease.SessionLeaseStore().listAllComplete(high.location.root()).isPresent(), "leases readable: " + leaseFiles());
        // The Link comes back. The higher computer re-merges onto the lower one's main and the combine, and its reviews, must land.
        events.add(java.time.LocalTime.now().toString().substring(0, 8) + " HEAL");
        lab.heal();
        // Patience, not a fixed deadline: the wait goes on while the logs grow, so a slow machine is not a failure and a stall still is
        try {
            lab.await("the copies of main meet with the combined file", () -> lab.mainsEqual() && COMBINED.strip().equals(lab.onBranch(low, "shared.txt")) && lab.hasOnBranch(low, "high.txt") && lab.hasOnBranch(high, "low.txt"));
        } catch (AssertionError stalled) {
            throw new AssertionError(stalled.getMessage() + System.lineSeparator() + "events " + events + System.lineSeparator() + grants() + System.lineSeparator() + "heads high " + lab.head(high) + " low " + lab.head(low) + " shared.txt high [" + lab.onBranch(high, "shared.txt") + "] low [" + lab.onBranch(low, "shared.txt") + "] "
                    + System.lineSeparator() + "leases " + leaseFiles() + System.lineSeparator() + offers() + System.lineSeparator() + logTail(), stalled);
        }
        assertEquals(COMBINED.strip(), lab.onBranch(high, "shared.txt"));
        assertTrue(events.stream().anyMatch(event -> event.contains("AGENT_RESUMED=")), "the controller woke a stopped agent: " + events);
    }

    /**
     * The lab's two computers share one JVM's local state, and a project's session leases live under its ID there, so the lower
     * computer's agents show as live sessions of the higher computer: its re-merge pass offered a review to one of them (the
     * lowest handle wins), which no run controller of the higher computer could wake. A real computer's leases are its own.
     * The lower agents are done once their changes are on its main, so their leases are removed.
     */
    private void forgetTheLowerComputersSessions() throws IOException {
        var leases = org.synesis.workspace.lifecycle.lease.SessionLeaseStore.resolveLeasesDirectory(high.location.root());
        for (String name : List.of("low-1", "low-2")) {
            java.nio.file.Files.deleteIfExists(leases.resolve(name + ".json"));
            java.nio.file.Files.deleteIfExists(leases.resolve(name + ".keeper"));
        }
    }

    /**
     * The last entries of the higher computer's log in applied order, to read a failure by.
     */
    private String logTail() throws Exception {
        var entries = org.synesis.coordination.persistence.LogDump.read(high.location.coordinationDirectory(), high.location.projectId()).entries();
        return entries.subList(Math.max(0, entries.size() - 70), entries.size()).stream().map(Object::toString).map(line -> line.length() > 260 ? line.substring(0, 260) : line)
                .collect(java.util.stream.Collectors.joining(System.lineSeparator()));
    }

    /**
     * Describes what reviews and combines each agent was offered, to read a failure by.
     */
    private String offers() throws Exception {
        var out = new StringBuilder();
        var observation = new EventLogObserver(high.location).observe();
        for (var entry : byConnection.entrySet()) {
            {
                out.append(entry.getKey()).append(" as ").append(entry.getValue().participant()).append(" offered ").append(observation.reviewsOffered("codex", List.of(entry.getKey())))
                        .append(" combines ").append(entry.getValue().combinesOffered().size()).append(" connected ").append(observation.otherComputerConnected()).append(" complete ").append(observation.complete()).append(System.lineSeparator());
            }
        }
        return out.toString();
    }

    /**
     * Describes every review grant of the higher computer and whether it was consumed, revoked or still available, to
     * read a failure by.
     */
    private String grants() throws Exception {
        var groups = high.store().workGroupProjection();
        var out = new StringBuilder();
        for (var grant : groups.grants()) {
            out.append("grant to ").append(grant.targetParticipant()).append(" on ").append(grant.snapshotId()).append(groups.grantConsumed(grant.grantId()) ? " consumed" : "")
                    .append(groups.grantRevoked(grant.identity()) ? " revoked" : "").append(groups.grantAvailable(grant.grantId()) ? " available" : "").append(System.lineSeparator());
        }
        return out.toString();
    }

    /**
     * Lists the higher computer's session lease files and their continuation records, to read a failure by.
     */
    private String leaseFiles() {
        var dir = org.synesis.workspace.lifecycle.lease.SessionLeaseStore.resolveLeasesDirectory(high.location.root());
        try (var files = java.nio.file.Files.list(dir)) {
            String names = dir + " " + files.map(f -> f.getFileName().toString()).sorted().toList();
            for (String file : List.of("continuations.txt", "successions.txt")) {
                names += System.lineSeparator() + file + ":" + System.lineSeparator() + (java.nio.file.Files.exists(dir.resolve(file)) ? java.nio.file.Files.readString(dir.resolve(file)) : "none");
            }
            return names;
        } catch (IOException missing) {
            return dir + " " + missing;
        }
    }

    /**
     * Builds the specification of one Codex agent for the run controller.
     */
    private static AgentRunController.AgentSpec spec() {
        return new AgentRunController.AgentSpec("codex", session(), new HeadlessOptions(null, null));
    }

    /**
     * One provider process: the agent of its connection runs its script when first started, and then follows what its
     * next action recommends.
     */
    private AgentRunController.RunningAgent process(List<String> command, Path workingDirectory, Map<String, String> environment, String prompt, String label,
            Function<String, Optional<String>> sessionIdReader) {
        var connection = command.get(command.size() - 1);
        if ("codex#3".equals(label)) {
            return running(new Thread(() -> {
                try {
                    released.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }), connection);
        }
        var first = !byLabel.containsKey(label);
        var agent = byConnection.computeIfAbsent(connection, name -> lab.agent(high, name));
        byLabel.put(label, agent);
        var thread = new Thread(() -> {
            try {
                if (first && scripts.containsKey(label)) {
                    scripts.get(label).begin(agent);
                }
                follow(agent);
                events.add(java.time.LocalTime.now().toString().substring(0, 8) + " PROCESS_ENDED " + label + " on " + connection + " as " + agent.participant() + " calls " + agent.trace.size() + " last " + (agent.trace.isEmpty() ? "-" : agent.trace.getLast()));
            } catch (RuntimeException | AssertionError failed) {
                events.add("AGENT_FAILED " + label + " " + failed + " " + agent.trace);
            }
        });
        return running(thread, connection);
    }

    /**
     * Starts the thread and wraps it as a running agent that reports a fixed provider session identifier.
     */
    private static AgentRunController.RunningAgent running(Thread thread, String connection) {
        thread.start();
        return new AgentRunController.RunningAgent() {

            /**
             * Reports whether the agent thread still runs.
             */
            @Override
            public boolean isAlive() {
                return thread.isAlive();
            }

            /**
             * Reports a successful exit.
             */
            @Override
            public int exitCode() {
                return 0;
            }

            /**
             * Returns a provider session identifier derived from the connection.
             */
            @Override
            public Optional<String> providerSessionId() {
                return Optional.of("provider-" + connection);
            }

            /**
             * Interrupts the agent thread.
             */
            @Override
            public void stop() {
                thread.interrupt();
            }
        };
    }

    /**
     * An agent that follows its next action until it is told to wait: it takes a combine it is offered, resolves the
     * file and finishes the lane.
     */
    @SuppressWarnings("unchecked")
    private static void follow(ScenarioAgent agent) {
        for (int step = 0; step < 40; step++) {
            var combines = agent.combinesOffered();
            if (!combines.isEmpty()) {
                if (!"ready".equals(agent.call("ensure_session", (Map<String, Object>) combines.getFirst().get("ensureSession")).get("status"))) {
                    return;
                }
                agent.rewrite("shared.txt", COMBINED);
                agent.finish();
                continue;
            }
            if (agent.step() != ScenarioAgent.Step.ACTED) {
                return;
            }
        }
    }

    /**
     * Builds a provider session whose commands carry the connection instance identifier.
     */
    private static HeadlessSession session() {
        return new HeadlessSession() {

            /**
             * Returns a placeholder command that carries the connection instance identifier.
             */
            @Override
            public List<String> startCommand(Path projectRoot, HeadlessOptions options) {
                return List.of("agent", "start", options.connectionInstanceId());
            }

            /**
             * Returns a placeholder resume command that carries the connection instance identifier.
             */
            @Override
            public List<String> resumeCommand(Path projectRoot, String providerSessionId, HeadlessOptions options) {
                return List.of("agent", "resume", options.connectionInstanceId());
            }

            /**
             * Reads no session identifier from the output.
             */
            @Override
            public Optional<String> sessionId(String outputLine) {
                return Optional.empty();
            }
        };
    }

    // endregion

    // region Types

    /**
     * What a controller-started agent does when its process begins, by the agent's label.
     */
    @FunctionalInterface
    private interface AgentScript {

        /**
         * Runs the script with the agent of the process.
         */
        void begin(ScenarioAgent agent);
    }

    // endregion
}
