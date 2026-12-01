package org.synesis.workspace.lifecycle.codex;

import org.synesis.workspace.lifecycle.codex.state.CodexLifecycleStateStore;

import org.synesis.workspace.lifecycle.codex.protocol.LifecycleControlRequestEnvelope;

import org.synesis.workspace.lifecycle.codex.protocol.LifecycleControlResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;

import org.synesis.coordination.domain.collaboration.ResourceSelector;

import org.synesis.link.identity.IdentityBootstrap;
import org.synesis.link.identity.NodeIdentity;

import org.synesis.workspace.application.agent.session.AgentSessionContext;
import org.synesis.workspace.application.agent.session.AgentSessionService;
import org.synesis.workspace.application.agent.session.SessionResolutionRequest;
import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.test.ProviderTestSupport;
import org.synesis.workspace.test.TestGit;

/**
 * Verifies that the existing lifecycle owner performs exact-thread RESUME continuation after
 * durable authority has selected a dormant binding.
 */
class ProjectRuntimeHostWakeTest {

    // region Constants

    /**
     * Provider name of the bindings and checkpoints under test.
     */
    private static final String PROVIDER = "codex";

    /**
     * Thread id of the dormant binding that must be resumed exactly.
     */
    private static final String DORMANT_THREAD_ID = "thread-dormant";

    /**
     * Turn id the dormant checkpoint ended on.
     */
    private static final String OLD_TURN_ID = "turn-old";

    // endregion

    // region Fields

    /**
     * Temporary directory holding the project.
     */
    @TempDir
    Path temp;

    // endregion

    // region Tests

    /**
     * Proves a wake qualified by the provider fingerprint matches the retained session authority while another connection, or a changed intent, does not.
     */
    @Test
    void fingerprintQualifiedWakePreservesSessionBoundRuntimeAuthority() {
        LifecycleControlRequestEnvelope.AuthorityContext retained = authority("session-connection");
        LifecycleControlRequestEnvelope.AuthorityContext qualified = authority(CodexWakeAdmissionService.FINGERPRINT_CONNECTION_PREFIX + "provider-fingerprint");

        assertTrue(ProjectRuntimeHost.sameRuntimeAuthority(retained, qualified));
        assertTrue(!ProjectRuntimeHost.sameRuntimeAuthority(retained, authority("other-connection")));
        assertTrue(!ProjectRuntimeHost.sameRuntimeAuthority(retained,
                new LifecycleControlRequestEnvelope.AuthorityContext(retained.projectId(),
                        retained.controlProjectRoot(),
                        retained.provider(),
                        qualified.connectionInstanceId(),
                        retained.bindingSessionId(),
                        retained.bindingFingerprint(),
                        retained.bindingVersion(),
                        retained.participant(),
                        "other-intent",
                        retained.laneEpoch(),
                        retained.canonicalWorktree(),
                        retained.realWorktree(),
                        retained.gitCommonDirectory(),
                        retained.branch(),
                        retained.baseCommit(),
                        retained.supervisorId(),
                        retained.workerId())));
    }

    /**
     * Proves the runtime host owner resumes the exact dormant thread, reads it, starts a continuation turn with the next-action input, then accepts a notify on that turn.
     */
    @Test
    void ownerRoutesExactResumeReadAndContinuationTurn() throws Exception {
        var project = Files.createDirectories(temp.resolve("project"));
        TestGit.run(project, "init");
        TestGit.run(project, "config", "user.name", "Wake Owner Test");
        TestGit.run(project, "config", "user.email", "wake-owner@example.test");
        Files.writeString(project.resolve("README.md"), "owner wake fixture\n");
        TestGit.run(project, "add", ".");
        TestGit.run(project, "commit", "-m", "fixture");
        ProjectLocation location = new ProjectApplicationService().init(project).location();
        ProviderTestSupport.install(location, PROVIDER);

        AgentSessionContext session = new AgentSessionService().resolveSessionContext(new SessionResolutionRequest(project, PROVIDER, "owner-wake", null, false));
        var bindingService = new ProviderSessionBindingService();
        bindingService.verifyWorkspaceTrust(location, PROVIDER, session.sessionId(), session.worktreePath());
        ProviderSessionBindingService.Binding binding = bindingService.list(location, PROVIDER).stream().filter(candidate -> candidate.sessionId().equals(session.sessionId())).findFirst().orElseThrow();

        var collaboration = new WorkspaceCollaborationService();
        var claim = collaboration.announce(project, PROVIDER, "owner-wake", "owner wake lane", "owner wake acceptance", List.of(ResourceSelector.pathExact("README.md")));

        var stateStore = new CodexLifecycleStateStore(CodexWakeAdmissionService.runtimeRoot(location).resolve("bindings"));
        stateStore.write(new CodexLifecycleStateStore.Checkpoint(binding.sessionId(),
                location.projectId().toString(),
                PROVIDER,
                12L,
                CodexLifecycleStateStore.State.COMPLETED,
                "previous-host",
                4L,
                5L,
                -1L,
                6L,
                "codex.exe",
                "codex.exe --app-server",
                DORMANT_THREAD_ID,
                OLD_TURN_ID,
                null,
                true,
                System.currentTimeMillis()));

        NodeIdentity owner = new IdentityBootstrap(location.profile().resolve("link")).loadOrCreate().identity();
        try (FakeAppServer server = new FakeAppServer();
                var host = new ProjectRuntimeHost(location, owner, (ignored, generation) -> server.process(), new ProcessTreeTerminator())) {
            CodexLifecycleStateStore.Checkpoint reconciled = stateStore.read(binding.sessionId(), location.projectId().toString());
            Path assigned = Path.of(binding.worktreePath()).toAbsolutePath().normalize();
            var authority = new LifecycleControlRequestEnvelope.AuthorityContext(location.projectId().toString(),
                    location.root().toAbsolutePath().normalize().toString(),
                    PROVIDER,
                    CodexWakeAdmissionService.FINGERPRINT_CONNECTION_PREFIX + binding.providerInstanceFingerprint(),
                    binding.sessionId(),
                    binding.providerInstanceFingerprint(),
                    binding.bindingVersion(),
                    WorkspaceCollaborationService.participantHandle(binding.sessionId()),
                    claim.intent().intentId().toString(),
                    claim.intent().version(),
                    assigned.toString(),
                    assigned.toRealPath().toString(),
                    binding.gitCommonDir(),
                    binding.branch(),
                    binding.baseCommit(),
                    binding.supervisorId(),
                    binding.workerId());
            var request = new LifecycleControlRequestEnvelope(UUID.randomUUID(),
                    host.hostInstanceId(),
                    authority,
                    LifecycleControlRequestEnvelope.Operation.RESUME,
                    reconciled.revision(),
                    DORMANT_THREAD_ID,
                    OLD_TURN_ID,
                    true,
                    CodexWakeAdmissionService.GET_NEXT_ACTION_INPUT,
                    Instant.now().plusSeconds(20).toEpochMilli(),
                    Map.of());

            LifecycleControlResponse response = host.dispatch(request);

            assertTrue(response.success());
            assertEquals(DORMANT_THREAD_ID, response.threadId());
            assertEquals("turn-new", response.turnId());
            assertEquals(List.of("initialize", "thread/resume", "thread/read", "turn/start"), server.methods);
            assertEquals(DORMANT_THREAD_ID, server.readThreadId);
            assertEquals(DORMANT_THREAD_ID, server.turnThreadId);
            assertTrue(server.turnInput.contains("get_next_action"));

            CodexLifecycleStateStore.Checkpoint afterResume = stateStore.read(binding.sessionId(), location.projectId().toString());
            var notify = new LifecycleControlRequestEnvelope(UUID.randomUUID(),
                    host.hostInstanceId(),
                    authority,
                    LifecycleControlRequestEnvelope.Operation.NOTIFY,
                    afterResume.revision(),
                    response.threadId(),
                    response.turnId(),
                    true,
                    CodexWakeAdmissionService.GET_NEXT_ACTION_INPUT,
                    Instant.now().plusSeconds(20).toEpochMilli(),
                    Map.of());

            LifecycleControlResponse notified = host.dispatch(notify);

            assertTrue(notified.success());
            assertEquals(DORMANT_THREAD_ID, notified.threadId());
            assertEquals("turn-live", notified.turnId());
            assertEquals(List.of("initialize", "thread/resume", "thread/read", "turn/start", "turn/start"), server.methods);
        }
    }

    // endregion

    // region Helpers

    /**
     * Builds a lifecycle authority context for the connection with otherwise fixed fields.
     */
    private static LifecycleControlRequestEnvelope.AuthorityContext authority(String connection) {
        return new LifecycleControlRequestEnvelope.AuthorityContext("project",
                "C:\\project",
                PROVIDER,
                connection,
                "binding",
                "fingerprint",
                1,
                "participant",
                "intent",
                1L,
                "C:\\worktree",
                "C:\\worktree",
                "C:\\git",
                "main",
                "base",
                "supervisor",
                "worker");
    }

    // endregion

    // region Types

    /**
     * Serves a scripted Codex app-server conversation over in-memory pipes and records what it was asked.
     */
    private static final class FakeAppServer implements AutoCloseable {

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
         * Daemon thread that runs the server loop.
         */
        private final Thread thread;

        /**
         * Request methods received, in order, excluding initialized notifications.
         */
        private final List<String> methods = Collections.synchronizedList(new ArrayList<>());

        /**
         * Thread id of the last thread/read request.
         */
        private volatile String readThreadId;

        /**
         * Thread id of the last turn/start request.
         */
        private volatile String turnThreadId;

        /**
         * Parameters of the last turn/start request as JSON.
         */
        private volatile String turnInput = "";

        /**
         * Number of turn/start requests served so far.
         */
        private int turnNumber;

        /**
         * Connects the pipes and starts the server thread.
         */
        private FakeAppServer() throws IOException {
            serverInput = new PipedInputStream();
            var clientInput = new PipedOutputStream(serverInput);
            clientOutput = new PipedOutputStream();
            var clientStdout = new PipedInputStream(clientOutput);
            process = new FakeProcess(clientStdout, clientInput);
            thread = new Thread(() -> serve(serverInput, clientOutput), "fake-codex-owner-wake");
            thread.setDaemon(true);
            thread.start();
        }

        /**
         * Reads a request parameter as text, empty when it is missing.
         */
        private static String textParam(Map<String, Object> request, String name) {
            Object params = request.get("params");
            if (!(params instanceof Map<?, ?> raw)) {
                return "";
            }
            Object value = raw.get(name);
            return value == null ? "" : String.valueOf(value);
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
         * Describes the fixture as an app-server process for the lifecycle service.
         */
        private CodexAppServerLifecycleService.AppServerProcess process() {
            return new CodexAppServerLifecycleService.AppServerProcess(process, "fake-codex", "fake-codex app-server", System.currentTimeMillis());
        }

        /**
         * Answers each request by method, then emits the turn events a real server would, until the pipe closes.
         */
        private void serve(InputStream input, OutputStream output) {
            try (BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(input, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    Map<String, Object> request = map(ProviderJson.parse(line));
                    String method = String.valueOf(request.get("method"));
                    if ("initialized".equals(method)) {
                        continue;
                    }
                    methods.add(method);
                    String id = String.valueOf(request.get("id"));
                    Map<String, Object> result = new LinkedHashMap<>();
                    if ("thread/resume".equals(method)) {
                        result.put("thread", Map.of("id", DORMANT_THREAD_ID));
                    } else if ("thread/read".equals(method)) {
                        readThreadId = textParam(request, "threadId");
                        result.put("threadId", readThreadId);
                        result.put("status", "completed");
                    } else if ("turn/start".equals(method)) {
                        turnThreadId = textParam(request, "threadId");
                        turnInput = ProviderJson.write(request.get("params"));
                        turnNumber++;
                        result.put("turn", Map.of("id", turnNumber == 1 ? "turn-new" : "turn-live", "status", "inProgress"));
                    } else if ("turn/interrupt".equals(method)) {
                        result.put("turn", Map.of("id", "turn-new", "status", "interrupted"));
                    }
                    write(output, Map.of("id", id, "result", result));
                    if ("turn/started".equals(method)) {
                        continue;
                    }
                    if ("turn/start".equals(method)) {
                        String turnId = turnNumber == 1 ? "turn-new" : "turn-live";
                        write(output, Map.of("method", "turn/started", "params", Map.of("threadId", DORMANT_THREAD_ID, "turn", Map.of("id", turnId, "status", "inProgress"))));
                        write(output, Map.of("method", "turn/completed", "params", Map.of("threadId", DORMANT_THREAD_ID, "turn", Map.of("id", turnId, "status", "completed"))));
                    } else if ("turn/interrupt".equals(method)) {
                        write(output, Map.of("method", "turn/completed", "params", Map.of("threadId", DORMANT_THREAD_ID, "turn", Map.of("id", "turn-live", "status", "interrupted"))));
                    }
                }
            } catch (IOException ignored) {
                // Fixture shutdown
            }
        }

@Override
        public void close() throws IOException {
            process.destroy();
            serverInput.close();
            clientOutput.close();
            try {
                thread.join(1_000L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * A process whose streams are supplied and whose lifetime is a flag.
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

    // endregion
}
