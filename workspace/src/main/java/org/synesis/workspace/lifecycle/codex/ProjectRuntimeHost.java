package org.synesis.workspace.lifecycle.codex;

import org.synesis.workspace.infrastructure.digest.Sha256;
import org.synesis.workspace.lifecycle.codex.CodexAppServerLifecycleService.ProcessLauncher;
import org.synesis.workspace.lifecycle.codex.CodexWakeAdmissionService.LifecycleDispatcher;
import org.synesis.workspace.lifecycle.codex.protocol.LifecycleControlRequestEnvelope.AuthorityContext;
import org.synesis.workspace.lifecycle.codex.protocol.LifecycleControlRequestEnvelope.Classification;
import org.synesis.workspace.lifecycle.codex.protocol.LifecycleControlRequestEnvelope.Operation;
import org.synesis.workspace.lifecycle.codex.protocol.LifecycleControlRequestEnvelope.SignedEnvelope;
import org.synesis.workspace.lifecycle.codex.state.CodexLifecycleStateStore.Checkpoint;
import org.synesis.workspace.lifecycle.codex.state.LifecycleIdempotencyLedger;

import org.synesis.workspace.lifecycle.codex.state.CodexLifecycleStateStore;

import org.synesis.workspace.lifecycle.codex.protocol.CodexEvidenceRetention;

import org.synesis.workspace.lifecycle.codex.protocol.LifecycleControlRequestEnvelope;

import org.synesis.workspace.lifecycle.codex.protocol.LifecycleControlResponse;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.synesis.link.identity.NodeIdentity;

import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.infrastructure.filesystem.AtomicFiles;
import org.synesis.workspace.infrastructure.json.ProviderJson;

import com.sun.net.httpserver.HttpHandler;
import org.synesis.workspace.lifecycle.codex.state.LifecycleIdempotencyLedger.Disposition;
import org.synesis.workspace.lifecycle.codex.state.LifecycleIdempotencyLedger.Entry;
import org.synesis.workspace.lifecycle.codex.state.LifecycleIdempotencyLedger.PrepareResult;
import org.synesis.workspace.lifecycle.codex.state.LifecycleIdempotencyLedger.State;

/**
 * Long-lived Codex lifecycle owner retained by {@code coordination serve}.
 *
 * <p>One host instance owns the project lock, signed Codex loopback route,
 * lifecycle idempotency ledger, attachment locks, state stores, and in-memory services for all
 * exact Codex bindings. It is thread-safe. START authority is read-only verified here; this class
 * never calls binding/session/collaboration creation. Owner shutdown wakes waiters and closes
 * attachments. A host must be closed to release its project lock.
 *
 * @since 1.0
 */
@SuppressWarnings({"resource", "DuplicatedCode"})
public final class ProjectRuntimeHost implements AutoCloseable, LifecycleDispatcher {

    // region Constants

    /**
     * Codex-only loopback route mounted by the existing coordination listener.
     */
    static final String CODEX_ROUTE = "/codex-lifecycle/v1";

    // region Fields

    /**
     * Project this host owns the Codex runtime of.
     */
    private final ProjectLocation location;

    /**
     * Checks each request against current binding, participant and lane state.
     */
    private final LifecycleAuthorityVerifier verifier;

    /**
     * This node's identity, the only accepted request signer.
     */
    private final NodeIdentity ownerIdentity;

    /**
     * Identity of this host instance, which requests must name.
     */
    private final String hostInstanceId;

    /**
     * Project-local Codex lifecycle runtime directory.
     */
    private final Path runtimeRoot;

    /**
     * File naming the running host for diagnostics.
     */
    private final Path ownerRecord;

    /**
     * Channel the host lock is held through.
     */
    private final FileChannel hostLockChannel;

    /**
     * OS lock making this the project's only host.
     */
    private final FileLock hostLock;

    /**
     * Durable idempotency ledger of lifecycle requests.
     */
    private final LifecycleIdempotencyLedger ledger;

    /**
     * Ends App Server trees that have no managed supervisor.
     */
    private final ProcessTreeTerminator terminator;

    /**
     * Starts App Server processes.
     */
    private final CodexAppServerLifecycleService.ProcessLauncher launcher;

    /**
     * Runtime of each binding, by binding session.
     */
    private final Map<String, BindingRuntime> bindings = new ConcurrentHashMap<>();

    /**
     * Results of requests still executing, so a repeat joins the first.
     */
    private final Map<UUID, CompletableFuture<LifecycleControlResponse>> inFlight = new ConcurrentHashMap<>();

    /**
     * Executor tasks of requests still executing.
     */
    private final Map<UUID, Future<?>> executionTasks = new ConcurrentHashMap<>();

    /**
     * Per-request monitors that serialize admission of one request identity.
     */
    private final Map<UUID, Object> requestLocks = new ConcurrentHashMap<>();

    /**
     * Runs state-changing requests.
     */
    private final ExecutorService controlExecutor;

    /**
     * Runs wait requests, so they never hold a control thread.
     */
    private final ExecutorService waitExecutor;

    /**
     * Loopback HTTP adapter of this host.
     */
    private final CodexLifecycleHttpAdapter adapter;

    /**
     * Relay that wakes dormant threads with pending work.
     */
    private final CodexWakeCoordinator wakeCoordinator;

    /**
     * Whether the host is shutting down.
     */
    private volatile boolean closed;

    // region Constructors

    /**
     * Creates and claims the production host for one project.
     *
     * @param location      initialized project location
     * @param ownerIdentity local node identity used to authenticate loopback calls
     * @throws IOException when ownership or durable state cannot be established
     */
    public ProjectRuntimeHost(ProjectLocation location, NodeIdentity ownerIdentity) throws IOException {
        this(location, ownerIdentity, CodexAppServerLifecycleService.defaultLauncher(), new ProcessTreeTerminator());
    }

    /**
     * Creates an injectable host for deterministic tests.
     *
     * @param location      initialized project location
     * @param ownerIdentity owner identity
     * @param launcher      App Server process launcher
     * @param terminator    process-tree terminator
     * @throws IOException when ownership or durable state cannot be established
     */
    ProjectRuntimeHost(ProjectLocation location, NodeIdentity ownerIdentity, ProcessLauncher launcher, ProcessTreeTerminator terminator) throws IOException {
        this.location = Objects.requireNonNull(location, "location");
        this.verifier = new LifecycleAuthorityVerifier(location);
        this.ownerIdentity = Objects.requireNonNull(ownerIdentity, "ownerIdentity");
        this.launcher = Objects.requireNonNull(launcher, "launcher");
        this.terminator = Objects.requireNonNull(terminator, "terminator");
        this.runtimeRoot = location.synesisDirectory().resolve("local").resolve("runtime").resolve("codex-lifecycle").toAbsolutePath().normalize();
        Files.createDirectories(runtimeRoot);
        this.ownerRecord = runtimeRoot.resolve("owner.json");
        Path lockPath = runtimeRoot.resolve("project-host.lock");
        this.hostLockChannel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            this.hostLock = hostLockChannel.tryLock();
        } catch (OverlappingFileLockException failure) {
            hostLockChannel.close();
            throw new IOException("lifecycle_owner_already_running", failure);
        }
        if (hostLock == null) {
            hostLockChannel.close();
            throw new IOException("lifecycle_owner_already_running");
        }
        this.hostInstanceId = "host-" + UUID.randomUUID();
        writeOwner("LIVE");
        this.ledger = new LifecycleIdempotencyLedger(runtimeRoot.resolve("idempotency-ledger.json"));
        this.controlExecutor = Executors.newFixedThreadPool(8, runnable -> {
            Thread thread = new Thread(runnable, "synesis-codex-lifecycle-control");
            thread.setDaemon(true);
            return thread;
        });
        this.waitExecutor = Executors.newFixedThreadPool(32, runnable -> {
            Thread thread = new Thread(runnable, "synesis-codex-lifecycle-wait-http");
            thread.setDaemon(true);
            return thread;
        });
        this.adapter = new CodexLifecycleHttpAdapter(this);
        reconcileOnStartup();
        this.wakeCoordinator = new CodexWakeCoordinator(location, this);
        this.wakeCoordinator.start();
    }

    // region Methods

    /**
     * Returns the result stored in the ledger: the response itself, or a digest reference when it is too large.
     *
     * @param response response
     * @return stored result
     */
    private static String durableResult(LifecycleControlResponse response) {
        byte[] encoded = response.encoded();
        if (encoded.length <= 15_000) {
            return new String(encoded, StandardCharsets.UTF_8);
        }
        return "response-ref:sha256:" + Sha256.hex(encoded);
    }

    /**
     * Reads a binding's state, {@code FAILED} when unreadable.
     *
     * @param runtime binding runtime
     * @return state name
     */
    private static String safeState(BindingRuntime runtime) {
        try {
            return runtime.stateStore().read(runtime.bindingSessionId(), runtime.authority().projectId()).state().name();
        } catch (IOException failure) {
            return CodexLifecycleStateStore.State.FAILED.name();
        }
    }

    /**
     * Reads a binding's revision, 0 when unreadable.
     *
     * @param runtime binding runtime
     * @return revision
     */
    private static long safeRevision(BindingRuntime runtime) {
        try {
            return runtime.stateStore().read(runtime.bindingSessionId(), runtime.authority().projectId()).revision();
        } catch (IOException failure) {
            return 0L;
        }
    }

    /**
     * Compares a retained runtime authority with an incoming lifecycle authority. Wake admission may
     * identify the same verified binding through its fingerprint-qualified connection identity, while
     * the retained live runtime was created from the original provider connection identity. Every
     * other authority field remains exact.
     *
     * @param retained authority captured when the runtime was established
     * @param incoming authority being dispatched
     * @return whether both authorities describe the same exact runtime
     */
    static boolean sameRuntimeAuthority(AuthorityContext retained, AuthorityContext incoming) {
        if (retained.equals(incoming)) {
            return true;
        }
        if (!incoming.connectionInstanceId().startsWith(CodexWakeAdmissionService.FINGERPRINT_CONNECTION_PREFIX)) {
            return false;
        }
        return Objects.equals(retained.projectId(), incoming.projectId()) && Objects.equals(retained.controlProjectRoot(), incoming.controlProjectRoot()) && Objects.equals(retained.provider(), incoming.provider())
                && Objects.equals(retained.bindingSessionId(), incoming.bindingSessionId()) && Objects.equals(retained.bindingFingerprint(), incoming.bindingFingerprint())
                && retained.bindingVersion() == incoming.bindingVersion() && Objects.equals(retained.participant(), incoming.participant()) && Objects.equals(retained.workIntentId(), incoming.workIntentId())
                && retained.laneEpoch() == incoming.laneEpoch() && Objects.equals(retained.canonicalWorktree(), incoming.canonicalWorktree()) && Objects.equals(retained.realWorktree(), incoming.realWorktree())
                && Objects.equals(retained.gitCommonDirectory(), incoming.gitCommonDirectory()) && Objects.equals(retained.branch(), incoming.branch()) && Objects.equals(retained.baseCommit(), incoming.baseCommit())
                && Objects.equals(retained.supervisorId(), incoming.supervisorId()) && Objects.equals(retained.workerId(), incoming.workerId());
    }

    /**
     * Returns the exact owner instance ID.
     *
     * @return owner instance ID
     */
    @Override
    public String hostInstanceId() {
        return hostInstanceId;
    }

    /**
     * Reports whether this owner retains a live App Server attachment for one binding.
     *
     * @param bindingSessionId exact binding session
     * @return true only when the matching owned attachment is live
     */
    @Override
    public boolean attachmentAlive(String bindingSessionId) {
        if (bindingSessionId == null || bindingSessionId.isBlank()) {
            return false;
        }
        BindingRuntime runtime = bindings.get(bindingSessionId);
        return runtime != null && runtime.service().attachmentAlive();
    }

    /**
     * Signs and dispatches one wake request through this exact owner.
     *
     * @param request immutable lifecycle request
     * @return bounded owner response
     * @throws Exception when signing, authority validation, or lifecycle execution fails
     */
    @Override
    public LifecycleControlResponse dispatch(LifecycleControlRequestEnvelope request) throws Exception {
        Objects.requireNonNull(request, "request");
        if (!hostInstanceId.equals(request.hostInstanceId())) {
            throw new IOException("lifecycle_owner_mismatch");
        }
        return handle(request.sign(ownerIdentity));
    }

    /**
     * Returns the Codex-only HTTP handler retained by this host.
     *
     * @return lifecycle HTTP handler
     */
    public HttpHandler handler() {
        return adapter;
    }

    /**
     * Returns the stable route path used to register this host.
     *
     * @return lifecycle HTTP route
     */
    @SuppressWarnings("SameReturnValue") // A host's route cannot change during its lifetime.
    public String route() {
        return CODEX_ROUTE;
    }

    /**
     * Passively reconciles persisted attachment checkpoints after owner start.
     *
     * <p>No model work is started here. An exactly proven orphan attachment is
     * terminated through the ownership-verified process tree; a live process whose ownership cannot
     * be proven is left untouched and recorded as an untrusted orphan. Exact-thread continuation
     * remains an explicit RESUME request.
     */
    private void reconcileOnStartup() {
        Path bindingsRoot = runtimeRoot.resolve("bindings");
        if (!Files.isDirectory(bindingsRoot)) {
            return;
        }
        try (var files = Files.list(bindingsRoot)) {
            files.filter(path -> path.getFileName().toString().endsWith(".json")).forEach(this::reconcileCheckpoint);
        } catch (IOException ignored) {
            // Status remains authoritative through the owner record and ledger.
        }
    }

    /**
     * Reconciles one binding checkpoint left by an earlier host, marking an attachment that cannot still be running.
     *
     * @param file checkpoint file
     */
    private void reconcileCheckpoint(Path file) {
        try {
            String bindingSessionId = file.getFileName().toString().replaceFirst("\\.json$", "");
            CodexLifecycleStateStore store = new CodexLifecycleStateStore(runtimeRoot.resolve("bindings"));
            Checkpoint prior = store.read(bindingSessionId, location.projectId().toString());
            if (prior.state() == CodexLifecycleStateStore.State.NEW || prior.state() == CodexLifecycleStateStore.State.STOPPED || prior.state() == CodexLifecycleStateStore.State.FAILED) {
                return;
            }
            if (prior.rootPid() <= 0) {
                store.write(prior.advance(CodexLifecycleStateStore.State.AMBIGUOUS, "owner_missing_after_restart").withRootPid(-1L).withOwner(hostInstanceId));
                return;
            }
            ProcessTreeTerminator.AttachmentIdentity identity = new ProcessTreeTerminator.AttachmentIdentity(prior.rootPid(),
                    prior.rootExecutable(),
                    prior.rootCommandIdentity(),
                    prior.rootStartEpochMillis(),
                    prior.attachmentGeneration());
            ProcessTreeTerminator.Result result = terminator.terminate(identity, prior.attachmentGeneration(), Duration.ofMillis(500), Instant.now().plusSeconds(2));
            CodexLifecycleStateStore.State state =
                    result.outcome() == ProcessTreeTerminator.Outcome.CLEAN_GRACEFUL || result.outcome() == ProcessTreeTerminator.Outcome.FORCED || result.outcome() == ProcessTreeTerminator.Outcome.ROOT_ALREADY_EXITED
                            ? CodexLifecycleStateStore.State.STOPPED : CodexLifecycleStateStore.State.AMBIGUOUS;
            store.write(prior.advance(state, result.diagnostic())
                    .withRootPid(state == CodexLifecycleStateStore.State.STOPPED ? -1L : prior.rootPid())
                    .withOwner(hostInstanceId));
        } catch (Exception ignored) {
            // A malformed or untrusted record is surfaced by STATUS/doctor; never adopt by PID alone.
        }
    }

    /**
     * Handles one verified signed lifecycle envelope.
     *
     * @param signed signed request envelope
     * @return bounded lifecycle response
     * @throws Exception when validation, persistence, or lifecycle execution fails
     */
    public LifecycleControlResponse handle(SignedEnvelope signed) throws Exception {
        Objects.requireNonNull(signed, "signed");
        verifyEnvelope(signed);
        if (closed) {
            throw new IOException("owner_shutdown");
        }
        LifecycleControlRequestEnvelope request = signed.request();
        Object requestLock = requestLocks.computeIfAbsent(request.requestId(), ignored -> new Object());
        CompletableFuture<LifecycleControlResponse> execution;
        BindingRuntime runtime;
        ExecutorService executor;
        synchronized (requestLock) {
            Entry existing = ledger.find(request.requestId()).orElse(null);
            if (existing != null && !existing.digest().equals(request.digest())) {
                throw new IOException("lifecycle_idempotency_conflict");
            }
            if (existing != null && (existing.state() == State.COMPLETED || existing.state() == State.FAILED)) {
                return replay(existing);
            }
            CompletableFuture<LifecycleControlResponse> prior = inFlight.get(request.requestId());
            if (prior != null) {
                return prior.get();
            }
            if (existing == null || existing.state() == State.AMBIGUOUS) {
                verifier.verify(request);
            }
            runtime = runtime(request.authority().bindingSessionId(), request.authority());
            if (!sameRuntimeAuthority(runtime.authority(), request.authority())) {
                throw new IOException("lifecycle_binding_mismatch");
            }
            Checkpoint before = runtime.stateStore().read(request.authority().bindingSessionId(), request.authority().projectId());
            if (request.expectedLifecycleRevision() != before.revision()) {
                throw new IOException("lifecycle_revision_stale");
            }
            PrepareResult prepared = ledger.prepare(request, before.revision());
            if (prepared.disposition() == Disposition.IN_PROGRESS) {
                CompletableFuture<LifecycleControlResponse> concurrent = inFlight.get(request.requestId());
                if (concurrent != null) {
                    return concurrent.get();
                }
                throw new IOException("lifecycle_request_ambiguous");
            }
            if (prepared.disposition() == Disposition.AMBIGUOUS) {
                throw new IOException("lifecycle_request_ambiguous");
            }
            if (prepared.disposition() == Disposition.NEW && !ledger.verifyCommitted(request.requestId(), request.digest(), before.revision())) {
                try {
                    ledger.complete(request.requestId(), State.FAILED, before.revision(), "lifecycle_idempotency_persistence_failed");
                } catch (IOException ignored) {
                    // The original durability failure is the bounded caller diagnostic.
                }
                throw new IOException("lifecycle_idempotency_persistence_failed");
            }
            execution = new CompletableFuture<>();
            inFlight.put(request.requestId(), execution);
            executor = request.operation() == Operation.WAIT ? waitExecutor : controlExecutor;
        }
        try {
            Future<?> task = executor.submit(() -> execute(request, runtime, execution));
            executionTasks.put(request.requestId(), task);
        } catch (RuntimeException rejected) {
            inFlight.remove(request.requestId(), execution);
            throw rejected;
        }
        try {
            return execution.get();
        } catch (InterruptedException interrupted) {
            // A disconnected/cancelled HTTP WAIT interrupts the bridge
            // thread.  Interrupt the actual bounded wait task as well so its
            // finally block removes the registered waiter immediately rather
            // than retaining capacity until the caller deadline.
            if (request.operation() == Operation.WAIT) {
                Future<?> task = executionTasks.get(request.requestId());
                if (task != null) {
                    task.cancel(true);
                }
            }
            Thread.currentThread().interrupt();
            throw interrupted;
        }
    }

    /**
     * Closes this owner, waking waits and closing all owned App Server attachments.
     */
    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        wakeCoordinator.close();
        // Stop queued/in-flight dispatcher tasks from issuing a new mutation
        // while the binding services perform their own exact-turn graceful
        // interruption and bounded attachment shutdown.
        executionTasks.values().forEach(task -> task.cancel(true));
        executionTasks.clear();
        bindings.values().forEach(runtime -> {
            runtime.service().close();
            runtime.cleanupEvidence();
            runtime.releaseLock();
        });
        bindings.clear();
        inFlight.values().forEach(future -> future.completeExceptionally(new IOException("owner_shutdown")));
        inFlight.clear();
        controlExecutor.shutdownNow();
        waitExecutor.shutdownNow();
        try {
            writeOwner("STOPPED");
            hostLock.release();
            hostLockChannel.close();
        } catch (IOException ignored) {
            // Shutdown is bounded and diagnostic state is already durable where possible.
        }
    }

    /**
     * Executes one admitted request and stores its result in the ledger; a failure after mutation started is recorded as
     * ambiguous rather than failed.
     *
     * @param request request
     * @param runtime binding runtime
     * @param result  completed with the response
     */
    private void execute(LifecycleControlRequestEnvelope request, BindingRuntime runtime, CompletableFuture<LifecycleControlResponse> result) {
        boolean mutationStarted = false;
        try {
            if (closed) {
                throw new IOException("owner_shutdown");
            }
            if (request.classification() == Classification.STATE_CHANGING) {
                runtime.acquireAttachmentLock();
                verifier.verify(request);
                runtime.claimHostCheckpoint();
                runtime.recordOwner();
            }
            mutationStarted = request.classification() == Classification.STATE_CHANGING;
            LifecycleControlResponse response = switch (request.operation()) {
                case START -> runtime.service().start(request);
                case NOTIFY -> runtime.service().notify(request);
                case STEER -> runtime.service().steer(request);
                case WAIT -> runtime.service().waitForTurn(request);
                case INTERRUPT -> runtime.service().interrupt(request);
                case HARD_STOP -> runtime.service().hardStop(request);
                case RESUME -> runtime.service().resume(request);
                case STATUS -> runtime.service().status(request);
            };
            if (request.operation() == Operation.STATUS) {
                response = withStatusDiagnostics(runtime, response);
            }
            long revision = runtime.service().statusUnchecked().lifecycleRevision();
            runtime.recordOwner();
            ledger.complete(request.requestId(), LifecycleIdempotencyLedger.State.COMPLETED, revision, durableResult(response));
            result.complete(response);
        } catch (Exception failure) {
            String diagnostic = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
            LifecycleControlResponse failureResponse;
            try {
                Checkpoint current = runtime.stateStore().read(request.authority().bindingSessionId(), request.authority().projectId());
                State state =
                        mutationStarted && current.state() != CodexLifecycleStateStore.State.FAILED && current.state() != CodexLifecycleStateStore.State.STOPPED ? LifecycleIdempotencyLedger.State.AMBIGUOUS
                                : LifecycleIdempotencyLedger.State.FAILED;
                failureResponse = new LifecycleControlResponse(false, diagnostic, current.state().name(), current.revision(), current.threadId(), current.turnId(), Map.of());
                ledger.complete(request.requestId(), state, current.revision(), durableResult(failureResponse));
            } catch (IOException ignored) {
                diagnostic = diagnostic + ":lifecycle_idempotency_result_persistence_failed";
                failureResponse = new LifecycleControlResponse(false, diagnostic, safeState(runtime), safeRevision(runtime), null, null, Map.of());
            }
            result.complete(failureResponse);
        } finally {
            inFlight.remove(request.requestId());
            executionTasks.remove(request.requestId());
            pruneRequestLocks();
            if (request.operation() == Operation.HARD_STOP || !runtime.isAlive()) {
                runtime.cleanupEvidence();
                runtime.releaseLock();
            }
        }
    }

    /**
     * Adds host, ledger and relay diagnostics to a status response.
     *
     * @param runtime  binding runtime
     * @param response status response
     * @return the response with diagnostics
     */
    private LifecycleControlResponse withStatusDiagnostics(BindingRuntime runtime, LifecycleControlResponse response) {
        Map<String, Object> diagnostics = new LinkedHashMap<>(response.result());
        diagnostics.put("hostInstanceId", hostInstanceId);
        diagnostics.put("bindingSessionId", runtime.bindingSessionId());
        diagnostics.put("ledgerEntries", ledger.entries().size());
        diagnostics.put("ledgerAmbiguousEntries", ledger.entries().stream().filter(entry -> entry.state() == LifecycleIdempotencyLedger.State.AMBIGUOUS).count());
        ledger.entries().stream().filter(LifecycleIdempotencyLedger.Entry::activeOrAmbiguous).min(Comparator.comparingLong(LifecycleIdempotencyLedger.Entry::startedAtEpochMillis)).ifPresent(oldest -> {
            diagnostics.put("ledgerOldestActiveRequestId", oldest.requestId().toString());
            diagnostics.put("ledgerOldestActiveStartedAt", oldest.startedAtEpochMillis());
        });
        diagnostics.put("ledgerEvictions", ledger.evictionCount());
        diagnostics.put("ledgerConflicts", ledger.conflictCount());
        long bindingEntries = ledger.entries().stream().filter(entry -> entry.bindingSessionId().equals(runtime.bindingSessionId())).count();
        diagnostics.put("bindingLedgerEntries", bindingEntries);
        diagnostics.put("ledgerUtilization", ledger.entries().size() + "/" + LifecycleIdempotencyLedger.MAX_HOST_ENTRIES);
        diagnostics.put("bindingLedgerUtilization", bindingEntries + "/" + LifecycleIdempotencyLedger.MAX_BINDING_ENTRIES);
        diagnostics.put("idempotencyInitialPersistenceFailures", ledger.initialPersistenceFailureCount());
        diagnostics.put("idempotencyResultStorageFailures", ledger.resultStorageFailureCount());
        diagnostics.put("oversizedLifecycleControlRequestFailures", adapter.oversizedRequestCount());
        diagnostics.putAll(runtime.service().diagnostics());
        diagnostics.put("wakeRelayScanCount", wakeCoordinator.scanCount());
        diagnostics.put("wakeRelayDiagnostic", wakeCoordinator.lastDiagnostic());
        return new LifecycleControlResponse(response.success(), response.diagnostic(), response.state(), response.lifecycleRevision(), response.threadId(), response.turnId(), diagnostics);
    }

    /**
     * Drops request monitors no request still uses once there are twice as many as ledger entries.
     */
    private void pruneRequestLocks() {
        if (requestLocks.size() <= LifecycleIdempotencyLedger.MAX_HOST_ENTRIES * 2) {
            return;
        }
        requestLocks.keySet().stream().sorted().filter(id -> !inFlight.containsKey(id) && ledger.find(id).isEmpty()).limit(requestLocks.size() - LifecycleIdempotencyLedger.MAX_HOST_ENTRIES).forEach(requestLocks::remove);
    }

    /**
     * Returns a binding's runtime, creating it on first use.
     *
     * @param bindingSessionId binding session
     * @param authority        authority context
     * @return runtime
     */
    private BindingRuntime runtime(String bindingSessionId, AuthorityContext authority) {
        return bindings.computeIfAbsent(bindingSessionId, id -> createBindingRuntime(id, authority));
    }

    /**
     * Creates the lifecycle service and lock paths owned by one binding runtime.
     */
    private BindingRuntime createBindingRuntime(String bindingSessionId, AuthorityContext authority) {
        CodexLifecycleStateStore stateStore = new CodexLifecycleStateStore(runtimeRoot.resolve("bindings"));
        Path evidence = runtimeRoot.resolve("evidence").resolve(bindingSessionId);
        CodexAppServerLifecycleService service = new CodexAppServerLifecycleService(authority, stateStore, launcher, terminator, evidence);
        return new BindingRuntime(bindingSessionId,
                authority,
                stateStore,
                service,
                runtimeRoot.resolve("bindings").resolve(bindingSessionId + ".attachment.lock"),
                runtimeRoot.resolve("bindings").resolve(bindingSessionId + ".attachment.owner.json"));
    }

    /**
     * Requires a valid signature by this node, this host's identity, this project and the Codex provider.
     *
     * @param signed signed request
     * @throws IOException               when a check fails
     * @throws GeneralSecurityException when the signature cannot be checked
     */
    private void verifyEnvelope(SignedEnvelope signed) throws IOException, GeneralSecurityException {
        if (!signed.verify() || !ownerIdentity.nodeId().equals(signed.signerNodeId())) {
            throw new IOException("lifecycle_signature_invalid");
        }
        LifecycleControlRequestEnvelope request = signed.request();
        if (!hostInstanceId.equals(request.hostInstanceId())) {
            throw new IOException("lifecycle_owner_mismatch");
        }
        if (!location.projectId().toString().equals(request.authority().projectId()) || !"codex".equals(request.authority().provider())) {
            throw new IOException("lifecycle_project_or_provider_mismatch");
        }
    }

    /**
     * Answers a repeated request from its ledger entry, never inventing a success.
     *
     * @param entry ledger entry
     * @return the stored response, or a reference to it
     */
    private LifecycleControlResponse replay(LifecycleIdempotencyLedger.Entry entry) {
        if (entry.result() != null && entry.result().startsWith("{")) {
            try {
                return LifecycleControlResponse.decode(entry.result().getBytes(StandardCharsets.UTF_8));
            } catch (IOException ignored) {
                // An older or truncated entry falls through to the reference below: never replayed as a mutation, and
                // never reported as an invented success
            }
        }
        Map<String, Object> result = entry.result() == null ? Map.of() : Map.of("resultReference", entry.result());
        return new LifecycleControlResponse(entry.state() == LifecycleIdempotencyLedger.State.COMPLETED,
                "idempotency_replay",
                entry.state().name(),
                entry.revisionAfter(),
                entry.threadId(),
                entry.turnId(),
                result);
    }

    /**
     * Replaces the owner record.
     *
     * @param status host status
     * @throws IOException if it cannot be written
     */
    private void writeOwner(String status) throws IOException {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("hostInstanceId", hostInstanceId == null ? "initializing" : hostInstanceId);
        value.put("projectId", location.projectId().toString());
        value.put("ownerNodeId", ownerIdentity.nodeId());
        value.put("pid", ProcessHandle.current().pid());
        value.put("commandIdentity", ProcessHandle.current().info().commandLine().orElse("synesis coordination serve"));
        value.put("startEpochMillis", ProcessHandle.current().info().startInstant().map(Instant::toEpochMilli).orElse(System.currentTimeMillis()));
        value.put("status", status);
        value.put("updatedAtEpochMillis", System.currentTimeMillis());
        Path temporary = ownerRecord.resolveSibling(ownerRecord.getFileName() + ".tmp");
        Files.writeString(temporary, ProviderJson.write(value) + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        AtomicFiles.replaceFromTemporary(temporary, ownerRecord);
    }

    /**
     * Owns runtime resources for one exact provider binding.
     */
    private final class BindingRuntime {

        /**
         * Binding session.
         */
        private final String bindingSessionId;

        /**
         * Authority the runtime was created for.
         */
        private final LifecycleControlRequestEnvelope.AuthorityContext authority;

        /**
         * Checkpoint store.
         */
        private final CodexLifecycleStateStore stateStore;

        /**
         * Lifecycle service of the binding.
         */
        private final CodexAppServerLifecycleService service;

        /**
         * Evidence journals of the binding.
         */
        private final Path evidenceDirectory;

        /**
         * Attachment lock file.
         */
        private final Path lockPath;

        /**
         * Attachment owner record.
         */
        private final Path ownerPath;

        /**
         * Channel the attachment lock is held through, or {@code null}.
         */
        private FileChannel channel;

        /**
         * Attachment lock, or {@code null}.
         */
        private FileLock lock;

        private BindingRuntime(String bindingSessionId,
                LifecycleControlRequestEnvelope.AuthorityContext authority,
                CodexLifecycleStateStore stateStore,
                CodexAppServerLifecycleService service,
                Path lockPath,
                Path ownerPath) {
            this.bindingSessionId = bindingSessionId;
            this.authority = authority;
            this.stateStore = stateStore;
            this.service = service;
            this.evidenceDirectory = runtimeRoot.resolve("evidence").resolve(bindingSessionId);
            this.lockPath = lockPath;
            this.ownerPath = ownerPath;
        }

        /**
         * Writes the attachment owner record.
         *
         * @throws IOException if it cannot be written
         */
        private synchronized void recordOwner() throws IOException {
            CodexLifecycleStateStore.Checkpoint checkpoint = stateStore.readUnchecked(bindingSessionId, authority.projectId());
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("hostInstanceId", hostInstanceId);
            value.put("projectId", authority.projectId());
            value.put("bindingSessionId", bindingSessionId);
            value.put("pid", ProcessHandle.current().pid());
            value.put("startEpochMillis", ProcessHandle.current().info().startInstant().map(Instant::toEpochMilli).orElse(System.currentTimeMillis()));
            value.put("attachmentGeneration", checkpoint.attachmentGeneration());
            value.put("connectionGeneration", checkpoint.connectionGeneration());
            value.put("updatedAtEpochMillis", System.currentTimeMillis());
            Files.createDirectories(ownerPath.getParent());
            Path temporary = ownerPath.resolveSibling(ownerPath.getFileName() + ".tmp");
            Files.writeString(temporary, ProviderJson.write(value) + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            AtomicFiles.replaceFromTemporary(temporary, ownerPath);
        }

        /**
         * Records this host as the checkpoint's owner.
         *
         * @throws IOException if the checkpoint cannot be written
         */
        private synchronized void claimHostCheckpoint() throws IOException {
            CodexLifecycleStateStore.Checkpoint checkpoint = stateStore.read(bindingSessionId, authority.projectId());
            if (hostInstanceId.equals(checkpoint.ownerHostInstanceId())) {
                return;
            }
            stateStore.write(checkpoint.withOwner(hostInstanceId));
        }

        /**
         * Cleans old unreferenced evidence generations of the binding.
         */
        private void cleanupEvidence() {
            CodexLifecycleStateStore.Checkpoint checkpoint = stateStore.readUnchecked(bindingSessionId, authority.projectId());
            CodexEvidenceRetention.cleanup(evidenceDirectory, checkpoint.connectionGeneration(), location.root());
        }

        /**
         * Takes the attachment lock, failing with the owner diagnostic when another process holds it.
         *
         * @throws IOException when the lock is held elsewhere
         */
        private synchronized void acquireAttachmentLock() throws IOException {
            if (lock != null && lock.isValid()) {
                return;
            }
            Files.createDirectories(lockPath.getParent());
            channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException failure) {
                channel.close();
                throw new IOException(existingOwnerDiagnostic(), failure);
            }
            if (lock == null) {
                channel.close();
                throw new IOException(existingOwnerDiagnostic());
            }
        }

        /**
         * Releases the attachment lock and removes the owner record.
         */
        private synchronized void releaseLock() {
            try {
                if (lock != null) {
                    lock.release();
                }
            } catch (IOException ignored) {
                // Closing the channel below releases the lock anyway
            }

            try {
                // A failed release used to skip this close, which kept the channel, and with it the lock, held
                if (channel != null) {
                    channel.close();
                }
            } catch (IOException ignored) {
                // Diagnostic cleanup only; lifecycle record remains authoritative
            } finally {
                lock = null;
                channel = null;
                try {
                    Files.deleteIfExists(ownerPath);
                } catch (IOException ignored) {
                    // Diagnostic cleanup only; stale metadata is checked by the next owner.
                }
            }
        }

        /**
         * Explains why the lock is held: a live owner, an untrusted record, or a stale lock.
         *
         * @return diagnostic code
         */
        private String existingOwnerDiagnostic() {
            try {
                if (!Files.isRegularFile(ownerPath)) {
                    return "lifecycle_attachment_owner_already_running";
                }
                Object parsed = ProviderJson.parse(Files.readString(ownerPath, StandardCharsets.UTF_8));
                if (parsed instanceof Map<?, ?> raw && raw.get("pid") instanceof Number pid && raw.get("startEpochMillis") instanceof Number start) {
                    ProcessHandle.Info info = ProcessHandle.of(pid.longValue()).map(ProcessHandle::info).orElse(null);
                    if (info != null && info.startInstant().map(Instant::toEpochMilli).map(value -> value == start.longValue()).orElse(false)) {
                        return "lifecycle_attachment_owner_already_running";
                    }
                }
            } catch (RuntimeException | IOException ignored) {
                return "lifecycle_attachment_owner_untrusted";
            }
            return "lifecycle_attachment_lock_stale";
        }

        /**
         * Tells whether the attachment's App Server is alive.
         *
         * @return whether it is alive
         */
        private boolean isAlive() {
            return service.attachmentAlive();
        }

        /**
         * Returns the binding session.
         *
         * @return binding session
         */
        private String bindingSessionId() {
            return bindingSessionId;
        }

        /**
         * Returns the authority context.
         *
         * @return authority context
         */
        private LifecycleControlRequestEnvelope.AuthorityContext authority() {
            return authority;
        }

        /**
         * Returns the checkpoint store.
         *
         * @return checkpoint store
         */
        private CodexLifecycleStateStore stateStore() {
            return stateStore;
        }

        /**
         * Returns the lifecycle service.
         *
         * @return lifecycle service
         */
        private CodexAppServerLifecycleService service() {
            return service;
        }
    }
}
