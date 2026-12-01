package org.synesis.workspace.lifecycle.codex;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Deterministic repeated-discovery hard-stop fixtures.
 */
class ProcessTreeTerminatorTest {

    // region Tests

    /**
     * Proves a grandchild that appears during graceful shutdown is discovered on the repeated pass and forced, and the outcome is forced.
     */
    @Test
    void discoversGrandchildSpawnedDuringGracefulShutdown() {
        var fixture = new Fixture(true, false);
        ProcessTreeTerminator.Result result = terminator(fixture).terminate(identity(),
                7L,
                Duration.ofMillis(5),
                Instant.now()
                        .plusMillis(250));
        assertEquals(ProcessTreeTerminator.Outcome.FORCED, result.outcome());
        assertTrue(fixture.gracefulCalls.contains(2L));
        assertTrue(fixture.forceCalls.contains(3L));
    }

    /**
     * Proves a grandchild that survives forcing until the deadline is reported as a surviving descendant.
     */
    @Test
    void reportsAProcessThatSurvivesTheDeadline() {
        var fixture = new Fixture(true, true);
        ProcessTreeTerminator.Result result = terminator(fixture).terminate(identity(),
                7L,
                Duration.ofMillis(5),
                Instant.now()
                        .plusMillis(80));
        assertEquals(ProcessTreeTerminator.Outcome.DESCENDANTS_SURVIVED, result.outcome());
        assertEquals(List.of(3L), result.survivors());
    }

    /**
     * Proves a stale attachment generation is refused, and a root whose pid now belongs to a different process is refused as unproven ownership.
     */
    @Test
    void rejectsGenerationAndPidReuse() {
        var fixture = new Fixture(false, false);
        ProcessTreeTerminator terminator = terminator(fixture);
        assertEquals(ProcessTreeTerminator.Outcome.ATTACHMENT_GENERATION_MISMATCH,
                terminator.terminate(identity(), 8L, Duration.ZERO, Instant.now())
                        .outcome());
        fixture.processes.put(1L,
                new ProcessTreeTerminator.ObservedProcess(1L, "codex", "replacement", 99L, 0));
        assertEquals(ProcessTreeTerminator.Outcome.PROCESS_OWNERSHIP_UNPROVEN,
                terminator.terminate(identity(), 7L, Duration.ZERO, Instant.now())
                        .outcome());
    }

    /**
     * Proves no descendant is signalled when the root process cannot be observed, the root being reported as already exited.
     */
    @Test
    void doesNotTargetDescendantsWhenRootOwnershipWasNeverObservable() {
        var fixture = new Fixture(true, false);
        fixture.processes.remove(1L);

        ProcessTreeTerminator.Result result = terminator(fixture).terminate(identity(),
                7L,
                Duration.ofMillis(5),
                Instant.now()
                        .plusMillis(50));

        assertEquals(ProcessTreeTerminator.Outcome.ROOT_ALREADY_EXITED, result.outcome());
        assertTrue(fixture.gracefulCalls.isEmpty());
        assertTrue(fixture.forceCalls.isEmpty());
    }

    // endregion

    // region Helpers

    /**
     * Builds a terminator that inspects and stops processes through the fixture.
     */
    private static ProcessTreeTerminator terminator(Fixture fixture) {
        return new ProcessTreeTerminator(fixture);
    }

    /**
     * Builds the attachment identity of the fixture's root process at generation 7.
     */
    private static ProcessTreeTerminator.AttachmentIdentity identity() {
        return new ProcessTreeTerminator.AttachmentIdentity(1L, "codex", "codex app-server", 11L, 7L);
    }

    // endregion

    // region Types

    /**
     * Supplies deterministic process-tree evidence to terminator tests.
     */
    private static final class Fixture implements ProcessTreeTerminator.Inspector {

        /**
         * Live processes by pid, removed as they are forced.
         */
        private final Map<Long, ProcessTreeTerminator.ObservedProcess> processes = new LinkedHashMap<>();

        /**
         * Pids that received a graceful stop request, in order.
         */
        private final List<Long> gracefulCalls = new ArrayList<>();

        /**
         * Pids that were forced, in order.
         */
        private final List<Long> forceCalls = new ArrayList<>();

        /**
         * Whether a grandchild appears on the first descendant listing.
         */
        private final boolean spawnGrandchild;

        /**
         * Whether the grandchild survives being forced.
         */
        private final boolean preserveGrandchild;

        /**
         * Whether the grandchild has already been spawned.
         */
        private boolean spawned;

        /**
         * Builds the root and helper processes, with the grandchild only when it is to be spawned later.
         */
        private Fixture(boolean spawnGrandchild, boolean preserveGrandchild) {
            this.spawnGrandchild = spawnGrandchild;
            this.preserveGrandchild = preserveGrandchild;
            processes.put(1L,
                    new ProcessTreeTerminator.ObservedProcess(1L, "codex", "codex app-server", 11L, 0));
            processes.put(2L, new ProcessTreeTerminator.ObservedProcess(2L, "helper", "helper", 12L, 1));
            processes.put(3L,
                    new ProcessTreeTerminator.ObservedProcess(3L, "grandchild", "grandchild", 13L, 2));
            if (!spawnGrandchild) {
                processes.remove(3L);
            }
        }

@Override
        public Optional<ProcessTreeTerminator.ObservedProcess> process(long pid) {
            return Optional.ofNullable(processes.get(pid));
        }

@Override
        public List<ProcessTreeTerminator.ObservedProcess> descendants(long pid) {
            if (spawnGrandchild && !spawned) {
                spawned = true;
                processes.put(3L,
                        new ProcessTreeTerminator.ObservedProcess(3L, "grandchild", "grandchild", 13L, 2));
            }
            return processes.values()
                    .stream()
                    .filter(item -> item.pid() != pid)
                    .toList();
        }

@Override
        public void graceful(ProcessTreeTerminator.ObservedProcess process) {
            gracefulCalls.add(process.pid());
        }

@Override
        public void force(ProcessTreeTerminator.ObservedProcess process) {
            forceCalls.add(process.pid());
            if (!(preserveGrandchild && process.pid() == 3L)) {
                processes.remove(process.pid());
            }
        }

@Override
        public boolean alive(ProcessTreeTerminator.ObservedProcess process) {
            return processes.containsKey(process.pid());
        }
    }

    // endregion
}
