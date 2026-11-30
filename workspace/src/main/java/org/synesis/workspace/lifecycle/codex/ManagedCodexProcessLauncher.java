package org.synesis.workspace.lifecycle.codex;

import org.synesis.workspace.lifecycle.codex.runtime.ManagedCodexThreadBroker;

import org.synesis.workspace.lifecycle.codex.runtime.ManagedCodexRuntimeMode;

import org.synesis.workspace.lifecycle.codex.runtime.CodexManagedRuntimeHome;

import org.synesis.workspace.lifecycle.codex.runtime.CodexManagedAuthentication;

import org.synesis.workspace.lifecycle.codex.protocol.LifecycleControlRequestEnvelope;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.provider.continuity.ManagedAttachmentRecord;
import org.synesis.workspace.application.provider.continuity.ManagedAttachmentService;
import org.synesis.workspace.application.provider.continuity.ManagedAttachmentStore;
import org.synesis.workspace.application.provider.continuity.ManagedRuntimeDeathReceipt;
import org.synesis.workspace.application.provider.continuity.ManagedRuntimeDeathReceiptStore;
import org.synesis.workspace.application.provider.continuity.ProviderThreadOwnershipRecord;
import org.synesis.workspace.application.provider.continuity.ProviderThreadOwnershipStore;
import org.synesis.workspace.infrastructure.process.ProcessInspector;

/**
 * Stock-Codex App Server launcher for the explicit managed-continuity mode.
 *
 * <p>The launcher is opt-in. First generation preparation creates only a
 * pending proof scope; the managed App Server creates and returns its own provider thread.
 * Successor preparation uses the exact durable owner. Raw proof remains in trusted process memory
 * until the child owns it, while the durable attachment record stores only the proof hash.</p>
 */
final class ManagedCodexProcessLauncher implements CodexAppServerLifecycleService.ProcessLauncher {

    // region Fields

    /**
     * Project the managed App Servers run for.
     */
    private final ProjectLocation location;

    /**
     * Synesis launcher the App Server starts as its MCP server.
     */
    private final Path synesisLauncher;

    /**
     * Issues and verifies attachment proofs.
     */
    private final ManagedAttachmentService attachmentService;

    /**
     * Records which binding owns each provider thread.
     */
    private final ProviderThreadOwnershipStore ownershipStore;

    /**
     * Whether App Servers get an isolated home or the provider's own.
     */
    private final ManagedCodexRuntimeMode runtimeMode;

    /**
     * Contains each launched tree so it can be ended whole.
     */
    private final ManagedProcessTreeSupervisor processTreeSupervisor;

    /**
     * Records proven deaths of managed trees.
     */
    private final ManagedRuntimeDeathReceiptStore deathReceiptStore;

    /**
     * Launches prepared but not started, by binding session.
     */
    private final Map<String, PreparedLaunch> prepared = new ConcurrentHashMap<>();

    /**
     * Running App Servers, by binding session.
     */
    private final Map<String, ActiveProcess> activeProcesses = new ConcurrentHashMap<>();

    // region Constructors

    /**
     * Creates a managed launcher using the normal Codex executable.
     *
     * @param location        initialized project location
     * @param synesisLauncher Synesis MCP executable
     */
    ManagedCodexProcessLauncher(ProjectLocation location, Path synesisLauncher) {
        this(location, synesisLauncher, new ManagedAttachmentService());
    }

    /**
     * Creates an injectable managed launcher.
     *
     * @param location          initialized project location
     * @param synesisLauncher   Synesis MCP executable
     * @param attachmentService managed attachment service
     */
    ManagedCodexProcessLauncher(ProjectLocation location, Path synesisLauncher, ManagedAttachmentService attachmentService) {
        this(location, synesisLauncher, attachmentService, ManagedCodexRuntimeMode.NORMAL_PROVIDER_HOME_MANAGED);
    }

    /**
     * Creates an injectable managed launcher with an explicit runtime mode.
     *
     * @param location          initialized project location
     * @param synesisLauncher   Synesis MCP executable
     * @param attachmentService managed attachment service
     * @param runtimeMode       managed runtime mode
     */
    ManagedCodexProcessLauncher(ProjectLocation location, Path synesisLauncher, ManagedAttachmentService attachmentService, ManagedCodexRuntimeMode runtimeMode) {
        this(location, synesisLauncher, attachmentService, runtimeMode, ManagedProcessTreeSupervisor.platformDefault());
    }

    /**
     * Creates a launcher with an explicit owned-process supervisor.
     *
     * @param location              initialized project location
     * @param synesisLauncher       Synesis MCP executable
     * @param attachmentService     managed attachment service
     * @param runtimeMode           managed runtime mode
     * @param processTreeSupervisor verified process-tree supervisor
     */
    ManagedCodexProcessLauncher(ProjectLocation location,
            Path synesisLauncher,
            ManagedAttachmentService attachmentService,
            ManagedCodexRuntimeMode runtimeMode,
            ManagedProcessTreeSupervisor processTreeSupervisor) {
        this.location = Objects.requireNonNull(location, "location");
        this.synesisLauncher = Objects.requireNonNull(synesisLauncher, "synesisLauncher").toAbsolutePath().normalize();
        this.attachmentService = Objects.requireNonNull(attachmentService, "attachmentService");
        this.ownershipStore = ProviderThreadOwnershipStore.storeFor(location);
        this.runtimeMode = Objects.requireNonNull(runtimeMode, "runtimeMode");
        this.processTreeSupervisor = Objects.requireNonNull(processTreeSupervisor, "processTreeSupervisor");
        this.deathReceiptStore = ManagedRuntimeDeathReceiptStore.storeFor(location);
    }

    // region Methods

    /**
     * Builds the managed App Server command: the configured or default command, then per-server overrides that name the
     * Synesis MCP server, pass the proof by variable name only, and select the connection.
     *
     * @param home                 runtime home
     * @param launcher             Synesis launcher
     * @param projectRoot          control project root
     * @param connectionInstanceId connection selector
     * @return command
     */
    static List<String> configuredCommand(CodexManagedRuntimeHome home, Path launcher, Path projectRoot, String connectionInstanceId) {
        String configured = System.getenv("SYNESIS_CODEX_APP_SERVER_COMMAND");
        List<String> command = configured == null || configured.isBlank() ? new ArrayList<>(List.of("codex", "app-server", "--stdio")) : new ArrayList<>(List.of(configured.trim().split("\\s+")));
        command.add("-c");
        command.add("mcp_servers.synesis.command=" + tomlString(launcher));
        command.add("-c");
        command.add("mcp_servers.synesis.args=[\"mcp\",\"--provider\",\"codex\"]");
        command.add("-c");
        command.add("mcp_servers.synesis.env_vars=[\"" + CodexManagedRuntimeHome.ATTACHMENT_PROOF_ENV + "\"]");
        command.add("-c");
        command.add("mcp_servers.synesis.env.SYNESIS_MCP_PROJECT=" + tomlString(projectRoot));
        // The secret proof travels through env_vars, but the non-secret connection selector must be an explicit per-server
        // override, because stock App Server versions do not consistently forward parent variables to MCP children
        command.add("-c");
        command.add("mcp_servers.synesis.env.SYNESIS_MCP_CONNECTION_INSTANCE_ID=" + tomlString(connectionInstanceId));
        // The home is carried only in the process environment, never in this configuration
        if (home.path() == null) {
            throw new IllegalStateException("managed_runtime_home_missing");
        }
        return List.copyOf(command);
    }

    /**
     * Quotes a path as a TOML string with forward slashes.
     *
     * @param path path
     * @return quoted path
     */
    private static String tomlString(Path path) {
        String value = path.toAbsolutePath().normalize().toString().replace('\\', '/');
        return tomlString(value);
    }

    /**
     * Quotes text as a TOML basic string.
     *
     * @param value text
     * @return quoted text
     */
    private static String tomlString(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /**
     * Requires a Codex authority context.
     *
     * @param authority authority context
     * @throws IllegalArgumentException for another provider
     */
    private static void requireAuthority(LifecycleControlRequestEnvelope.AuthorityContext authority) {
        Objects.requireNonNull(authority, "authority");
        if (!"codex".equals(authority.provider())) {
            throw new IllegalArgumentException("managed Codex attachment requires Codex provider");
        }
    }

    /**
     * Prepares a first managed attachment before the managed App Server creates its provider thread.
     *
     * @param authority existing exact binding authority
     * @return durable attachment metadata
     * @throws Exception when authentication or durable setup is unavailable
     */
    ManagedAttachmentRecord prepareFirst(LifecycleControlRequestEnvelope.AuthorityContext authority) throws Exception {
        requireAuthority(authority);
        ManagedAttachmentStore store = ManagedAttachmentService.storeFor(location, authority.bindingSessionId());
        CodexManagedRuntimeHome home = runtimeHome(authority.projectId());
        try {
            configureHome(home);
            ManagedAttachmentService.IssuedAttachment issued = attachmentService.issuePending(location, authority.projectId(), authority.provider(), authority.bindingSessionId(), home.homeId(), store);
            prepared.put(authority.bindingSessionId(), new PreparedLaunch(home, issued.proof(), issued.record()));
            return issued.record();
        } catch (Exception failure) {
            home.deleteAfterTerminal();
            throw failure;
        }
    }

    /**
     * Prepares a replacement after trusted supervisor death evidence exists.
     *
     * @param authority          exact existing binding authority
     * @param expectedGeneration current attachment generation
     * @return replacement metadata
     * @throws Exception when trusted death evidence is missing or the old attachment is live,
     *                   ambiguous, terminal, or stale
     */
    ManagedAttachmentRecord prepareReplacement(LifecycleControlRequestEnvelope.AuthorityContext authority, long expectedGeneration) throws Exception {
        requireAuthority(authority);
        ManagedAttachmentStore store = ManagedAttachmentService.storeFor(location, authority.bindingSessionId());
        ManagedCodexThreadBroker broker = brokerFor(authority);
        CodexManagedRuntimeHome home = runtimeHome(authority.projectId());
        try {
            configureHome(home);
            ManagedAttachmentService.IssuedAttachment issued = attachmentService.replaceAfterTrustedDeath(location,
                    authority.projectId(),
                    authority.provider(),
                    authority.bindingSessionId(),
                    home.homeId(),
                    broker.ownership(),
                    store,
                    deathReceiptStore,
                    expectedGeneration);
            prepared.put(authority.bindingSessionId(), new PreparedLaunch(home, issued.proof(), issued.record()));
            return issued.record();
        } catch (Exception failure) {
            home.deleteAfterTerminal();
            throw failure;
        }
    }

    /**
     * Launches the already prepared exact managed runtime.
     *
     * @param authority            exact binding authority
     * @param attachmentGeneration lifecycle process generation
     * @return owned App Server process
     * @throws IOException when no authenticated preparation exists
     */
    @Override
    public CodexAppServerLifecycleService.AppServerProcess launch(LifecycleControlRequestEnvelope.AuthorityContext authority, long attachmentGeneration) throws IOException {
        PreparedLaunch launch = prepared.get(authority.bindingSessionId());
        if (launch == null || (launch.record().status() != ManagedAttachmentRecord.Status.ACTIVE && launch.record().status() != ManagedAttachmentRecord.Status.PENDING_ACTIVATION)
                || launch.record().generation() != attachmentGeneration) {
            throw new IOException("managed_attachment_not_prepared");
        }
        List<String> command = configuredCommand(launch.home(), synesisLauncher, location.root(), authority.connectionInstanceId());
        Path worktree = Path.of(authority.realWorktree());
        ProcessBuilder builder = new ProcessBuilder(command).directory(worktree.toFile()).redirectError(ProcessBuilder.Redirect.PIPE);
        Map<String, String> environment = builder.environment();
        environment.put("CODEX_HOME", launch.home().path().toString());
        environment.put("SYNESIS_MCP_PROJECT", authority.controlProjectRoot());
        environment.put("SYNESIS_MCP_CONNECTION_INSTANCE_ID", authority.connectionInstanceId());
        environment.put("SYNESIS_MCP_PROVIDER", authority.provider());
        environment.put(CodexManagedRuntimeHome.ATTACHMENT_PROOF_ENV, launch.proof());
        Process process = processTreeSupervisor.launch(command, worktree, environment);
        if (!processTreeSupervisor.owns(process)) {
            try {
                processTreeSupervisor.teardownAndProveEmpty(process);
            } catch (IOException ignored) {
                process.destroyForcibly();
            }
            throw new IOException("managed_process_tree_ownership_unproven");
        }
        ProcessInspector.ProcessDetails processDetails = ProcessInspector.startedProcessDetails(process.pid(), command.getFirst());
        String executable = processDetails.executableName();
        String identity = processDetails.commandLine();
        long started = processDetails.processStartTime();
        CodexAppServerLifecycleService.AppServerProcess attachment = new CodexAppServerLifecycleService.AppServerProcess(process, executable, identity, started, processTreeSupervisor);
        activeProcesses.put(authority.bindingSessionId(), new ActiveProcess(attachmentGeneration, attachment));
        return attachment;
    }

    /**
     * Supplies the exact broker pin for the initial lifecycle operation.
     *
     * @param authority            exact binding authority
     * @param attachmentGeneration managed generation
     * @return immutable provider thread selector
     * @throws IOException when the durable owner is unavailable
     */
    @Override
    public String expectedInitialThreadId(LifecycleControlRequestEnvelope.AuthorityContext authority, long attachmentGeneration) throws IOException {
        requireAuthority(authority);
        PreparedLaunch launch = prepared.get(authority.bindingSessionId());
        if (launch == null || launch.record().generation() != attachmentGeneration) {
            throw new IOException("managed_attachment_not_prepared");
        }
        String threadId = launch.record().threadId();
        if (threadId == null) {
            return null;
        }
        ProviderThreadOwnershipRecord ownership = ownershipStore.find(authority.provider(), threadId).orElseThrow(() -> new IOException("provider_thread_ownership_missing"));
        if (ownership.status() != ProviderThreadOwnershipRecord.Status.ACTIVE || !authority.projectId().equals(ownership.projectId()) || !authority.bindingSessionId().equals(ownership.bindingSessionId())
                || !ownership.persistenceReady()) {
            throw new IOException("managed_provider_thread_not_persistence_ready");
        }
        return threadId;
    }

    /**
     * Verifies the provider result before managed authority can be considered joined to this
     * lifecycle generation.
     *
     * @param authority            exact binding authority
     * @param attachmentGeneration managed generation
     * @param returnedThreadId     provider-returned thread selector
     * @throws IOException when the result is not the immutable pin
     */
    @Override
    public void verifyReturnedThread(LifecycleControlRequestEnvelope.AuthorityContext authority, long attachmentGeneration, String returnedThreadId) throws IOException {
        requireAuthority(authority);
        try {
            PreparedLaunch launch = prepared.get(authority.bindingSessionId());
            if (launch == null || launch.record().generation() != attachmentGeneration) {
                throw new IOException("managed_attachment_not_prepared");
            }
            if (launch.record().threadId() == null) {
                ownershipStore.acquire(authority.projectId(), authority.provider(), returnedThreadId, authority.bindingSessionId());
            }
            brokerFor(authority).verifyReturnedThread(returnedThreadId);
        } catch (RuntimeException mismatch) {
            throw new IOException(mismatch.getMessage(), mismatch);
        }
    }

    /**
     * Persists the exact thread returned by a first-generation provider start.
     *
     * @param authority            exact binding authority
     * @param attachmentGeneration managed generation
     * @param returnedThreadId     exact provider-returned thread
     * @throws IOException when the pending attachment cannot be bound
     */
    @Override
    public void finalizeManagedThread(LifecycleControlRequestEnvelope.AuthorityContext authority, long attachmentGeneration, String returnedThreadId) throws IOException {
        requireAuthority(authority);
        try {
            ManagedAttachmentStore store = ManagedAttachmentService.storeFor(location, authority.bindingSessionId());
            ManagedAttachmentRecord bound = attachmentService.bindProviderThread(store, authority.provider(), authority.bindingSessionId(), returnedThreadId, attachmentGeneration);
            PreparedLaunch launch = prepared.get(authority.bindingSessionId());
            if (launch == null || launch.record().generation() != attachmentGeneration) {
                throw new IOException("managed_attachment_not_prepared");
            }
            prepared.put(authority.bindingSessionId(), new PreparedLaunch(launch.home(), launch.proof(), bound));
        } catch (IOException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IOException("managed_attachment_thread_binding_failed", failure);
        }
    }

    /**
     * Commits the pending proof activation after the exact thread join.
     *
     * @param authority            exact binding authority
     * @param attachmentGeneration managed generation
     * @throws IOException when activation is stale or unavailable
     */
    @Override
    public void activateManagedAttachment(LifecycleControlRequestEnvelope.AuthorityContext authority, long attachmentGeneration) throws IOException {
        requireAuthority(authority);
        try {
            ManagedAttachmentStore store = ManagedAttachmentService.storeFor(location, authority.bindingSessionId());
            attachmentService.activate(store, attachmentGeneration);
            PreparedLaunch launch = prepared.get(authority.bindingSessionId());
            if (launch != null && launch.record().generation() == attachmentGeneration) {
                prepared.put(authority.bindingSessionId(), new PreparedLaunch(launch.home(), launch.proof(), store.read().orElseThrow(() -> new IOException("managed_attachment_missing_after_activation"))));
            }
        } catch (Exception failure) {
            throw new IOException("managed_attachment_activation_failed", failure);
        }
    }

    /**
     * Marks provider persistence only after the trusted App Server completion notification for the
     * active exact thread.
     *
     * @param authority            exact binding authority
     * @param attachmentGeneration managed generation
     * @param threadId             completed-turn thread
     * @param turnId               completed turn identifier
     * @throws IOException when the event is outside the active exact scope
     */
    @Override
    public void providerTurnCompleted(LifecycleControlRequestEnvelope.AuthorityContext authority, long attachmentGeneration, String threadId, String turnId) throws IOException {
        requireAuthority(authority);
        if (threadId == null || threadId.isBlank()) {
            throw new IOException("managed_provider_persistence_thread_missing");
        }
        try {
            ManagedAttachmentStore attachment = ManagedAttachmentService.storeFor(location, authority.bindingSessionId());
            ManagedAttachmentRecord record = attachment.read().orElseThrow(() -> new IOException("managed_attachment_missing"));
            if (record.generation() != attachmentGeneration || record.status() != ManagedAttachmentRecord.Status.ACTIVE || !threadId.equals(record.threadId())) {
                throw new IOException("managed_provider_persistence_scope_rejected");
            }
            ownershipStore.markPersistenceReady(authority.projectId(), authority.provider(), threadId, authority.bindingSessionId());
        } catch (IOException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IOException("managed_provider_persistence_update_failed", failure);
        }
    }

    /**
     * Tears down one exact managed process tree and only then marks its attachment disconnected.
     *
     * @param authority          exact binding authority
     * @param expectedGeneration generation being torn down
     * @return true when the owned tree was proven empty
     * @throws Exception when ownership, generation, or liveness is ambiguous
     */
    @SuppressWarnings("SameReturnValue") // Any failure is exceptional; normal return means the tree was proven empty.
    public boolean teardownAndProveEmpty(LifecycleControlRequestEnvelope.AuthorityContext authority, long expectedGeneration) throws Exception {
        requireAuthority(authority);
        PreparedLaunch preparedLaunch = prepared.get(authority.bindingSessionId());
        ActiveProcess activeProcess = activeProcesses.get(authority.bindingSessionId());
        if (preparedLaunch == null || activeProcess == null || preparedLaunch.record().generation() != expectedGeneration || activeProcess.generation() != expectedGeneration) {
            throw new IOException("managed_process_tree_missing_or_stale");
        }
        ManagedProcessTreeSupervisor.DeathEvidence evidence = proveProcessTreeEmpty(activeProcess.process(), expectedGeneration);
        managedTreeStopped(authority, expectedGeneration, evidence);
        return true;
    }

    /** Proves and returns the death evidence for one exact managed process generation. */
    private ManagedProcessTreeSupervisor.DeathEvidence proveProcessTreeEmpty(CodexAppServerLifecycleService.AppServerProcess process, long generation) throws IOException {
        return processTreeSupervisor.teardownAndProveEmptyWithEvidence(process.process(), generation, process.executable(), process.commandIdentity(), process.startEpochMillis());
    }

    /**
     * Records a definitively empty process tree and removes the in-memory process handle from the
     * active generation.
     *
     * @param authority            exact binding authority
     * @param attachmentGeneration stopped generation
     * @param evidence             trusted supervisor-produced death evidence
     * @throws IOException when managed state cannot be updated
     */
    @Override
    public void managedTreeStopped(LifecycleControlRequestEnvelope.AuthorityContext authority, long attachmentGeneration, ManagedProcessTreeSupervisor.DeathEvidence evidence) throws IOException {
        requireAuthority(authority);
        CodexAppServerLifecycleService.requireManagedTreeDeathEvidence(attachmentGeneration, evidence);
        String bindingSessionId = authority.bindingSessionId();
        PreparedLaunch launch = prepared.get(bindingSessionId);
        if (launch != null && launch.record().generation() == attachmentGeneration) {
            try {
                ManagedAttachmentStore store = ManagedAttachmentService.storeFor(location, authority.bindingSessionId());
                deathReceiptStore.write(new ManagedRuntimeDeathReceipt(ManagedRuntimeDeathReceipt.CURRENT_SCHEMA_VERSION,
                        authority.projectId(),
                        authority.provider(),
                        authority.bindingSessionId(),
                        evidence.generation(),
                        evidence.rootPid(),
                        evidence.rootStartEpochMillis(),
                        evidence.rootExecutable(),
                        evidence.rootCommandIdentity(),
                        evidence.supervisorProvenance(),
                        evidence.supervisorRevision(),
                        evidence.observedAtEpochMillis()));
                ManagedAttachmentRecord record = store.read().orElseThrow(() -> new IOException("attachment_missing"));
                if (record.status() != ManagedAttachmentRecord.Status.DISCONNECTED && record.status() != ManagedAttachmentRecord.Status.TERMINAL) {
                    attachmentService.markDisconnected(store);
                }
            } catch (Exception failure) {
                throw new IOException("managed_attachment_disconnect_failed", failure);
            }
            releaseStoppedProcess(bindingSessionId, attachmentGeneration);
        }
    }

    /** Releases only the process handle whose generation has trusted death evidence. */
    private void releaseStoppedProcess(String bindingSessionId, long attachmentGeneration) {
        ActiveProcess stopped = activeProcesses.get(bindingSessionId);
        if (stopped != null && stopped.generation() == attachmentGeneration && activeProcesses.remove(bindingSessionId, stopped)) {
            // The process-tree supervisor proved this exact generation empty before this release.
            stopped.process().close();
        }
    }

    /**
     * Terminalizes an attachment and releases its provider-thread tombstone only after terminal state
     * is durably recorded.
     *
     * @param authority exact binding authority
     * @throws Exception when terminalization or exact ownership release fails
     */
    void terminalizeAndRelease(LifecycleControlRequestEnvelope.AuthorityContext authority) throws Exception {
        requireAuthority(authority);
        attachmentService.terminalize(ManagedAttachmentService.storeFor(location, authority.bindingSessionId()));
        ProviderThreadOwnershipRecord ownership = brokerFor(authority).ownership();
        ownershipStore.release(ownership.provider(), ownership.providerThreadId(), authority.bindingSessionId());
    }

    /**
     * Returns current prepared metadata without exposing raw proof.
     *
     * @param bindingSessionId exact existing binding session
     * @return prepared metadata, or {@code null} when absent
     */
    ManagedAttachmentRecord preparedRecord(String bindingSessionId) {
        PreparedLaunch launch = prepared.get(bindingSessionId);
        return launch == null ? null : launch.record();
    }

    /**
     * Records a provider-returned thread in the durable owner before attachment.
     *
     * @param authority                exact binding authority
     * @param providerReturnedThreadId exact provider result
     * @return active ownership record
     * @throws IOException when another binding already owns the thread
     */
    ProviderThreadOwnershipRecord observeAndClaimProviderThread(LifecycleControlRequestEnvelope.AuthorityContext authority, String providerReturnedThreadId) throws IOException {
        requireAuthority(authority);
        return ownershipStore.acquire(authority.projectId(), authority.provider(), providerReturnedThreadId, authority.bindingSessionId());
    }

    /**
     * Builds the thread broker of a binding from its recorded thread ownership.
     *
     * @param authority authority context
     * @return broker
     * @throws IOException {@code provider_thread_ownership_missing}
     */
    private ManagedCodexThreadBroker brokerFor(LifecycleControlRequestEnvelope.AuthorityContext authority) throws IOException {
        return new ManagedCodexThreadBroker(ownershipStore.findByBinding("codex", authority.bindingSessionId()).orElseThrow(() -> new IOException("provider_thread_ownership_missing")));
    }

    /**
     * Prepares a runtime home for the mode's authentication strategy.
     *
     * @param home runtime home
     * @throws IOException when the strategy is unavailable or the configuration cannot be written
     */
    private void configureHome(CodexManagedRuntimeHome home) throws IOException {
        CodexManagedAuthentication.Strategy authentication = CodexManagedAuthentication.forMode(runtimeMode, CodexManagedAuthentication.userHome());
        if (runtimeMode == ManagedCodexRuntimeMode.ISOLATED_DEDICATED_HOME) {
            home.writeConfiguration(synesisLauncher, location.root(), authentication);
        } else if (authentication != CodexManagedAuthentication.Strategy.NORMAL_PROVIDER_HOME) {
            throw new IOException("normal_provider_home_strategy_unavailable");
        }
    }

    /**
     * Selects the provider's home or creates an isolated one, by mode.
     *
     * @param projectId project identity
     * @return runtime home
     * @throws IOException if an isolated home cannot be created
     */
    private CodexManagedRuntimeHome runtimeHome(String projectId) throws IOException {
        return runtimeMode == ManagedCodexRuntimeMode.NORMAL_PROVIDER_HOME_MANAGED ? CodexManagedRuntimeHome.normalProviderHome() : CodexManagedRuntimeHome.create(projectId);
    }

    // region Nested types

    /**
     * A launch prepared before its App Server starts.
     *
     * @param home   runtime home
     * @param proof  attachment proof handed to the process
     * @param record attachment record
     */
    private record PreparedLaunch(CodexManagedRuntimeHome home, String proof, ManagedAttachmentRecord record) {

    }

    /**
     * A running managed App Server.
     *
     * @param generation attachment generation
     * @param process    the process
     */
    private record ActiveProcess(long generation, CodexAppServerLifecycleService.AppServerProcess process) {

    }
}
