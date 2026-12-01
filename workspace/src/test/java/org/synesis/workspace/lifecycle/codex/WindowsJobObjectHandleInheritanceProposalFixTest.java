package org.synesis.workspace.lifecycle.codex;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Verifies that a process another thread starts during a contained launch does not inherit that launch's pipe ends.
 */
class WindowsJobObjectHandleInheritanceProposalFixTest {

    // region Constants

    /**
     * Contained launches made while the other thread keeps starting processes.
     */
    private static final int LAUNCHES = 25;

    /**
     * Longest wait for a contained child's output to end. A leaked write end keeps it open for the whole life of the
     * other thread's process, which is several times longer.
     */
    private static final long OUTPUT_END_SECONDS = 3;

    /**
     * Arguments of the long-lived process the other thread starts: about eight seconds of pings.
     */
    private static final List<String> LONG_LIVED = List.of("cmd.exe", "/c", "ping", "127.0.0.1", "-n", "9");

    /**
     * Cap on the processes the other thread starts, so the test cannot flood the machine.
     */
    private static final int MAX_STARTED = 150;

    // endregion

    // region Tests

    /**
     * Each contained child's output ends when the child exits, though other threads start processes all the while.
     *
     * @throws Exception when a launch fails
     */
    @Test
    void outputEndsWhenTheChildExitsWhileOtherThreadsStartProcesses() throws Exception {
        Assumptions.assumeTrue(WindowsJobObjectProcessTreeSupervisor.isWindows());
        var stop = new AtomicBoolean();
        var started = new ConcurrentLinkedQueue<Process>();
        var launcher = CompletableFuture.runAsync(() -> {
            while (!stop.get() && started.size() < MAX_STARTED) {
                try {
                    started.add(new ProcessBuilder(LONG_LIVED).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start());
                } catch (Exception failure) {
                    throw new IllegalStateException(failure);
                }
            }
        });

        try (var supervisor = new WindowsJobObjectProcessTreeSupervisor()) {
            for (var launch = 0; launch < LAUNCHES; launch++) {
                var process = supervisor.launch(List.of("cmd.exe", "/c", "echo", "done"), Path.of("."), new HashMap<>(System.getenv()));
                var output = CompletableFuture.supplyAsync(() -> {
                    try {
                        return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
                    } catch (Exception failure) {
                        throw new IllegalStateException(failure);
                    }
                });

                assertEquals("done", output.get(OUTPUT_END_SECONDS, TimeUnit.SECONDS), "launch " + launch);
                assertTrue(supervisor.teardownAndProveEmpty(process));
            }
        } finally {
            stop.set(true);
            launcher.join();
            started.forEach(Process::destroyForcibly);
        }
    }

    // endregion
}
