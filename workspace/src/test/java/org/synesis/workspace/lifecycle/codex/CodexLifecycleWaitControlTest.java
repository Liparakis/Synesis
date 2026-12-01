package org.synesis.workspace.lifecycle.codex;


import org.synesis.workspace.lifecycle.codex.state.CodexLifecycleStateStore;

import org.synesis.workspace.lifecycle.codex.protocol.LifecycleControlRequestEnvelope;

import org.synesis.workspace.lifecycle.codex.protocol.LifecycleControlResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.workspace.infrastructure.json.ProviderJson;

/**
 * Proves a long WAIT does not prevent STEER or INTERRUPT control.
 */
class CodexLifecycleWaitControlTest {

    // region Constants

    /**
     * Provider name of the authority under test.
     */
    private static final String PROVIDER = "codex";

    /**
     * Input of the turn each test starts.
     */
    private static final String INITIAL_INPUT = "initial";

    /**
     * Thread id the fixture server hands out.
     */
    private static final String THREAD_ID = "thread-1";

    /**
     * Turn id the fixture server hands out.
     */
    private static final String TURN_ID = "turn-1";

    // endregion

    // region Fields

    /**
     * Temporary directory holding the worktree, state and evidence.
     */
    @TempDir
    Path temp;

    // endregion

    // region Tests

    /**
     * Proves a pending wait does not block a steer, and the steer completes the turn so the wait returns completed.
     */
    @Test
    void waitDoesNotStarveSteer() throws Exception {
        try (FakeServer server = new FakeServer();
                CodexAppServerLifecycleService service = service(server)) {
            LifecycleControlRequestEnvelope start = request(
                    LifecycleControlRequestEnvelope.Operation.START, null, null,
                    true, INITIAL_INPUT);
            LifecycleControlResponse started = service.start(start);
            LifecycleControlRequestEnvelope wait = request(LifecycleControlRequestEnvelope.Operation.WAIT,
                    started.threadId(), started.turnId(), false, null);
            CompletableFuture<LifecycleControlResponse> waiting = CompletableFuture.supplyAsync(
                    () -> callWait(
                            service,
                            wait));
            Thread.sleep(50L);
            LifecycleControlRequestEnvelope steer = request(
                    LifecycleControlRequestEnvelope.Operation.STEER,
                    started.threadId(), started.turnId(), false, "steer");
            assertTrue(service.steer(steer)
                    .success());
            assertEquals(CodexLifecycleStateStore.State.COMPLETED.name(),
                    waiting.get(2, TimeUnit.SECONDS)
                            .state());
        }
    }

    /**
     * Proves a pending wait does not block an interrupt, and the interrupt ends the turn so the wait returns interrupted.
     */
    @Test
    void waitDoesNotStarveInterrupt() throws Exception {
        try (FakeServer server = new FakeServer();
                CodexAppServerLifecycleService service = service(server)) {
            LifecycleControlResponse started = service.start(
                    request(LifecycleControlRequestEnvelope.Operation.START, null, null, true, INITIAL_INPUT));
            LifecycleControlRequestEnvelope wait = request(LifecycleControlRequestEnvelope.Operation.WAIT,
                    started.threadId(), started.turnId(), false, null);
            CompletableFuture<LifecycleControlResponse> waiting = CompletableFuture.supplyAsync(
                    () -> callWait(
                            service,
                            wait));
            Thread.sleep(50L);
            LifecycleControlRequestEnvelope interrupt = request(
                    LifecycleControlRequestEnvelope.Operation.INTERRUPT,
                    started.threadId(), started.turnId(), false, null);
            assertTrue(service.interrupt(interrupt)
                    .success());
            assertEquals(CodexLifecycleStateStore.State.INTERRUPTED.name(),
                    waiting.get(2, TimeUnit.SECONDS)
                            .state());
        }
    }

    /**
     * Proves the managed launcher verifies and finalizes the returned thread before activation, and reports provider turn completion only after a trusted completion arrives.
     */
    @Test
    void managedBoundaryHooksRunBeforeActivationAndOnTrustedCompletion() throws Exception {
        try (FakeServer server = new FakeServer()) {
            var launcher = new RecordingLauncher(server);
            try (CodexAppServerLifecycleService service = service(server, launcher)) {
                LifecycleControlResponse started = service.start(
                        request(LifecycleControlRequestEnvelope.Operation.START, null, null, true, INITIAL_INPUT));

                assertEquals(List.of("verify:thread-1", "finalize:thread-1", "activate"), launcher.calls);
                assertTrue(!launcher.persistenceCompleted.await(20L, TimeUnit.MILLISECONDS));

                assertTrue(service.steer(request(LifecycleControlRequestEnvelope.Operation.STEER,
                                started.threadId(), started.turnId(), false, "steer"))
                        .success());
                assertTrue(launcher.persistenceCompleted.await(2L, TimeUnit.SECONDS));
                assertEquals(THREAD_ID, launcher.completedThreadId);
            }
        }
    }

    /**
     * Proves two overlapping hard stops tear the managed process tree down exactly once and never at the same time.
     */
    @Test
    void concurrentHardStopAndProcessExitCleanupCannotTeardownManagedTreeTwice() throws Exception {
        try (FakeServer server = new FakeServer()) {
            var supervisor = new ConcurrentTeardownSupervisor();
            CodexAppServerLifecycleService.ProcessLauncher launcher = (_, _) -> server.process(
                    supervisor);
            try (CodexAppServerLifecycleService service = service(server, launcher)) {
                LifecycleControlResponse started = service.start(
                        request(LifecycleControlRequestEnvelope.Operation.START, null, null, true, INITIAL_INPUT));

                CompletableFuture<LifecycleControlResponse> first = CompletableFuture.supplyAsync(
                        () -> {
                            try {
                                return service.hardStop(request(LifecycleControlRequestEnvelope.Operation.HARD_STOP,
                                        started.threadId(), started.turnId(), false, null));
                            } catch (Exception failure) {
                                throw new RuntimeException(failure);
                            }
                        });
                assertTrue(supervisor.teardownEntered.await(2L, TimeUnit.SECONDS));
                CompletableFuture<LifecycleControlResponse> second = CompletableFuture.supplyAsync(
                        () -> {
                            try {
                                return service.hardStop(request(LifecycleControlRequestEnvelope.Operation.HARD_STOP,
                                        started.threadId(), started.turnId(), false, null));
                            } catch (Exception failure) {
                                throw new RuntimeException(failure);
                            }
                        });
                Thread.sleep(50L);
                assertTrue(supervisor.maxConcurrent.get() <= 1);
                supervisor.releaseTeardown.countDown();
                assertTrue(first.get(2L, TimeUnit.SECONDS)
                        .success());
                assertTrue(second.get(2L, TimeUnit.SECONDS)
                        .success());
                assertEquals(1, supervisor.teardownCalls.get());
                assertTrue(!supervisor.overlap.get());
            }
        }
    }

    // endregion

    // region Helpers

    /**
     * Waits for the turn, rethrowing any failure unchecked so it can run inside a supplier.
     */
    private static LifecycleControlResponse callWait(CodexAppServerLifecycleService service,
            LifecycleControlRequestEnvelope request) {
        try {
            return service.waitForTurn(request);
        } catch (Exception failure) {
            throw new RuntimeException(failure);
        }
    }

    /**
     * Builds a lifecycle service over the fixture server with its default launcher.
     */
    private CodexAppServerLifecycleService service(FakeServer server) throws Exception {
        return service(server, (_, _) -> server.process());
    }

    /**
     * Builds a lifecycle service over a fresh worktree with the given launcher, using this test's state and evidence directories.
     */
    private CodexAppServerLifecycleService service(FakeServer server,
            CodexAppServerLifecycleService.ProcessLauncher launcher) throws Exception {
        var worktree = Files.createDirectories(temp.resolve(UUID.randomUUID()
                .toString()));
        var authority = new LifecycleControlRequestEnvelope.AuthorityContext(
                "project",
                PROVIDER,
                "connection",
                "session",
                "fingerprint",
                1,
                "participant",
                UUID.randomUUID()
                        .toString(),
                1L,
                worktree.toString(),
                worktree.toRealPath()
                        .toString(),
                "git",
                "branch",
                "a".repeat(40),
                "supervisor",
                "worker");
        var store = new CodexLifecycleStateStore(temp.resolve("state"));
        return new CodexAppServerLifecycleService(authority, store, launcher,
                new ProcessTreeTerminator(),
                temp.resolve("evidence"));
    }

    /**
     * Builds a lifecycle request of the operation, expiring in ten seconds, under a fixed authority.
     */
    private LifecycleControlRequestEnvelope request(
            LifecycleControlRequestEnvelope.Operation operation,
            String threadId, String turnId, boolean continuation, String input) throws IOException {
        var authority = new LifecycleControlRequestEnvelope.AuthorityContext(
                "project",
                PROVIDER,
                "connection",
                "session",
                "fingerprint",
                1,
                "participant",
                "00000000-0000-0000-0000-000000000001",
                1L,
                temp.toString(),
                temp.toRealPath()
                        .toString(),
                "git",
                "branch",
                "a".repeat(40),
                "supervisor",
                "worker");
        return new LifecycleControlRequestEnvelope(UUID.randomUUID(),
                "host",
                authority,
                operation,
                0L,
                threadId,
                turnId,
                continuation,
                input,
                Instant.now()
                        .plusSeconds(10)
                        .toEpochMilli(),
                Map.of());
    }

    // endregion

    // region Types

    /**
     * Records the managed lifecycle boundary callbacks around the fixture server.
     */
    private static final class RecordingLauncher implements
            CodexAppServerLifecycleService.ProcessLauncher {

        /**
         * Fixture server whose process every launch returns.
         */
        private final FakeServer server;

        /**
         * Boundary callbacks received, in order.
         */
        private final List<String> calls = new ArrayList<>();

        /**
         * Released when the provider reports a completed turn.
         */
        private final CountDownLatch persistenceCompleted = new CountDownLatch(1);

        /**
         * Thread id of the completed turn the provider reported.
         */
        private String completedThreadId;

        /**
         * Creates a launcher over the fixture server.
         */
        private RecordingLauncher(FakeServer server) {
            this.server = server;
        }

@Override
        public CodexAppServerLifecycleService.AppServerProcess launch(
                LifecycleControlRequestEnvelope.AuthorityContext authority, long attachmentGeneration) {
            return server.process();
        }

@Override
        public void verifyReturnedThread(LifecycleControlRequestEnvelope.AuthorityContext authority,
                long attachmentGeneration, String returnedThreadId) {
            calls.add("verify:" + returnedThreadId);
        }

@Override
        public void finalizeManagedThread(LifecycleControlRequestEnvelope.AuthorityContext authority,
                long attachmentGeneration, String returnedThreadId) {
            calls.add("finalize:" + returnedThreadId);
        }

@Override
        public void activateManagedAttachment(
                LifecycleControlRequestEnvelope.AuthorityContext authority,
                long attachmentGeneration) {
            calls.add("activate");
        }

@Override
        public void providerTurnCompleted(LifecycleControlRequestEnvelope.AuthorityContext authority,
                long attachmentGeneration, String threadId, String turnId) {
            completedThreadId = threadId; // before the countdown, which publishes it to the awaiting test thread
            persistenceCompleted.countDown();
        }
    }

    /**
     * Provides a controllable server for lifecycle wait tests.
     */
    private static final class FakeServer implements AutoCloseable {

        /**
         * Pipe the server reads the client's requests from.
         */
        private final PipedInputStream serverInput;

        /**
         * Pipe the server writes its replies to.
         */
        private final PipedOutputStream clientOutput;

        /**
         * Process whose streams are the other ends of the pipes.
         */
        private final FakeProcess process;

        /**
         * Connects the pipes and starts the server thread.
         */
        private FakeServer() throws IOException {
            serverInput = new PipedInputStream();
            var clientInput = new PipedOutputStream(serverInput);
            clientOutput = new PipedOutputStream();
            var clientStdout = new PipedInputStream(clientOutput);
            process = new FakeProcess(clientStdout, clientInput);
            var thread = new Thread(() -> serve(serverInput, clientOutput), "fake-codex-app-server");
            thread.setDaemon(true);
            thread.start();
        }

        /**
         * Answers each request and emits the started, completed and interrupted events a real server would, until the pipe closes.
         */
        private static void serve(InputStream input, OutputStream output) {
            try (BufferedReader reader = new BufferedReader(new java.io.InputStreamReader(input,
                    StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    Map<String, Object> request = map(ProviderJson.parse(line));
                    if ("initialized".equals(String.valueOf(request.get("method")))) {
                        continue;
                    }
                    String id = String.valueOf(request.get("id"));
                    String method = String.valueOf(request.get("method"));
                    Map<String, Object> result = new LinkedHashMap<>();
                    switch (method) {
                        case "thread/start" -> result.put("thread", Map.of("id", THREAD_ID));
                        case "turn/start" -> result.put("turn", Map.of("id", TURN_ID, "status", "inProgress"));
                    }
                    write(output, Map.of("id", id, "result", result));
                    switch (method) {
                        case "thread/start" -> write(output, Map.of("method", "thread/started", "params",
                                Map.of("thread", Map.of("id", THREAD_ID))));
                        case "turn/start" -> write(output, Map.of("method", "turn/started", "params",
                                Map.of("threadId", THREAD_ID, "turn", Map.of("id", TURN_ID,
                                        "status", "inProgress"))));
                        case "turn/steer" -> write(output, Map.of("method", "turn/completed", "params",
                                Map.of("threadId", THREAD_ID, "turn", Map.of("id", TURN_ID,
                                        "status", "completed"))));
                        case "turn/interrupt" -> write(output, Map.of("method", "turn/completed", "params",
                                Map.of("threadId", THREAD_ID, "turn", Map.of("id", TURN_ID,
                                        "status", "interrupted"))));
                    }
                }
            } catch (IOException ignored) {
                // Fixture shutdown
            }
        }

        /**
         * Writes the value as one JSON line and flushes.
         */
        private static void write(OutputStream output, Map<String, ?> value) throws IOException {
            output.write((ProviderJson.write(value) + "\n").getBytes(StandardCharsets.UTF_8));
            output.flush();
        }

        /**
         * Copies a parsed JSON object into a string-keyed map.
         */
        private static Map<String, Object> map(Object value) {
            Map<String, Object> result = new LinkedHashMap<>();
            ((Map<?, ?>) value).forEach((key, item) -> result.put(String.valueOf(key), item));
            return result;
        }

        /**
         * Describes the fixture as an app-server process without a managed supervisor.
         */
        private CodexAppServerLifecycleService.AppServerProcess process() {
            return new CodexAppServerLifecycleService.AppServerProcess(process, "fake-codex",
                    "fake-codex app-server",
                    System.currentTimeMillis());
        }

        /**
         * Describes the fixture as an app-server process under the given managed supervisor.
         */
        private CodexAppServerLifecycleService.AppServerProcess process(
                ManagedProcessTreeSupervisor supervisor) {
            return new CodexAppServerLifecycleService.AppServerProcess(process, "fake-codex",
                    "fake-codex app-server", System.currentTimeMillis(), supervisor);
        }

@Override
        public void close() throws IOException {
            process.destroy();
            serverInput.close();
            clientOutput.close();
        }
    }

    /**
     * Provides a controllable process abstraction for wait tests.
     */
    private static final class FakeProcess extends Process {

        /**
         * Stream returned as the process output.
         */
        private final InputStream stdout;

        /**
         * Stream returned as the process input.
         */
        private final OutputStream stdin;

        /**
         * Whether the process is still considered running.
         */
        private volatile boolean alive = true;

        /**
         * Creates a process over the given streams.
         */
        private FakeProcess(InputStream stdout, OutputStream stdin) {
            this.stdout = stdout;
            this.stdin = stdin;
        }

@Override
        public OutputStream getOutputStream() {
            return stdin;
        }

@Override
        public InputStream getInputStream() {
            return stdout;
        }

@Override
        public InputStream getErrorStream() {
            return new ByteArrayInputStream(new byte[0]);
        }

@Override
        public int waitFor() {
            alive = false;
            return 0;
        }

@Override
        public boolean waitFor(long timeout, TimeUnit unit) {
            alive = false;
            return true;
        }

@Override
        public int exitValue() {
            return 0;
        }

@Override
        public void destroy() {
            alive = false;
        }

@Override
        public Process destroyForcibly() {
            alive = false;
            return this;
        }

@Override
        public boolean isAlive() {
            return alive;
        }

@Override
        public long pid() {
            return 12345L;
        }
    }

    /**
     * Detects concurrent managed-tree teardown calls in the lifecycle race regression.
     */
    private static final class ConcurrentTeardownSupervisor implements ManagedProcessTreeSupervisor {

        /**
         * Released when the first teardown has started.
         */
        private final CountDownLatch teardownEntered = new CountDownLatch(1);

        /**
         * Released by the test to let a waiting teardown finish.
         */
        private final CountDownLatch releaseTeardown = new CountDownLatch(1);

        /**
         * Teardowns in progress at this moment.
         */
        private final AtomicInteger activeTeardowns = new AtomicInteger();

        /**
         * Highest number of teardowns observed at once.
         */
        private final AtomicInteger maxConcurrent = new AtomicInteger();

        /**
         * Total teardowns started.
         */
        private final AtomicInteger teardownCalls = new AtomicInteger();

        /**
         * Whether two teardowns ever overlapped.
         */
        private final AtomicBoolean overlap = new AtomicBoolean();

@Override
        public Process launch(List<String> command, Path workingDirectory,
                Map<String, String> environment) {
            throw new UnsupportedOperationException();
        }

@Override
        public boolean owns(Process process) {
            return true;
        }

@Override
        public boolean teardownAndProveEmpty(Process process) throws IOException {
            teardownCalls.incrementAndGet();
            int concurrent = activeTeardowns.incrementAndGet();
            maxConcurrent.accumulateAndGet(concurrent, Math::max);
            if (concurrent > 1) {
                overlap.set(true);
            }
            teardownEntered.countDown();
            try {
                releaseTeardown.await(2L, TimeUnit.SECONDS);
                return true;
            } catch (InterruptedException interrupted) {
                Thread.currentThread()
                        .interrupt();
                throw new IOException("teardown_interrupted", interrupted);
            } finally {
                activeTeardowns.decrementAndGet();
            }
        }
    }

    // endregion
}
