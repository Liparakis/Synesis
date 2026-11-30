package org.synesis.workspace.application.provider.continuity;

import java.io.Closeable;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Objects;

import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.infrastructure.digest.Sha256;

/**
 * Issues, authenticates, and atomically rotates managed attachment proofs.
 *
 * <p>This service is deliberately independent of provider coordination
 * identity. The shared-home production path accepts an active durable provider-thread owner and
 * derives the selector from it; the legacy direct selector overload remains only for the earlier
 * isolated-home adapter.</p>
 */
public final class ManagedAttachmentService implements RuntimeAuthenticator {

    // region Constants

    /**
     * The size of a raw attachment proof.
     */
    private static final int PROOF_BYTES = 32;

    // endregion

    // region Fields

    /**
     * The source of attachment proofs.
     */
    private final SecureRandom random;

    // endregion

    // region Constructors

    /**
     * Creates a service using a cryptographically secure random source.
     */
    public ManagedAttachmentService() {
        this(new SecureRandom());
    }

    /**
     * Creates a service with an injectable random source for tests.
     *
     * @param random cryptographically secure proof source
     */
    public ManagedAttachmentService(SecureRandom random) {
        this.random = Objects.requireNonNull(random, "random");
    }

    // endregion

    // region Public methods

    /**
     * Returns the conventional adapter-private store for one existing binding.
     *
     * @param location         project location
     * @param bindingSessionId exact existing binding session
     * @return managed attachment store
     */
    public static ManagedAttachmentStore storeFor(ProjectLocation location, String bindingSessionId) {
        Objects.requireNonNull(location, "location");
        Objects.requireNonNull(bindingSessionId, "bindingSessionId");
        return defaultStore(location, bindingSessionId);
    }

    /**
     * Issues the first proof and durable attachment record.
     *
     * @param location         project location
     * @param projectId        durable project ID
     * @param provider         provider identifier
     * @param bindingSessionId existing binding session
     * @param threadId         exact provider thread
     * @param runtimeHomeId    opaque managed runtime-home ID
     * @param store            durable adapter-private store
     * @return raw proof for trusted process setup and its durable record
     * @throws Exception when a conflicting record exists
     */
    public synchronized IssuedAttachment issue(ProjectLocation location, String projectId, String provider, String bindingSessionId, String threadId, String runtimeHomeId, ManagedAttachmentStore store) throws Exception {
        requireEmptyStore(location, projectId, provider, store);
        String proof = randomProof();
        var record = new ManagedAttachmentRecord(ManagedAttachmentRecord.CURRENT_SCHEMA_VERSION,
                projectId,
                provider,
                ProviderContinuityMode.MANAGED_CONTINUITY,
                bindingSessionId,
                threadId,
                1L,
                Sha256.hex(proof),
                runtimeHomeId,
                ManagedAttachmentRecord.Status.ACTIVE,
                1L,
                System.currentTimeMillis());
        store.write(record);
        return new IssuedAttachment(proof, record);
    }

    /**
     * Issues an attachment from trusted durable provider-thread ownership.
     *
     * <p>This is the production path for shared normal-home mode. The thread
     * selector is taken from the ownership record rather than a caller or model argument.</p>
     *
     * @param location         project location
     * @param projectId        durable project ID
     * @param provider         provider identifier
     * @param bindingSessionId existing binding session
     * @param runtimeHomeId    provider-owned runtime-home identity
     * @param ownership        active durable provider-thread owner
     * @param store            durable attachment store
     * @return raw proof for trusted process setup and its durable record
     * @throws Exception when ownership or durable setup is invalid
     */
    public synchronized IssuedAttachment issueFromOwnership(ProjectLocation location,
            String projectId,
            String provider,
            String bindingSessionId,
            String runtimeHomeId,
            ProviderThreadOwnershipRecord ownership,
            ManagedAttachmentStore store) throws Exception {
        verifyOwnership(ownership, projectId, provider, bindingSessionId);
        IssuedAttachment issued = issue(location, projectId, provider, bindingSessionId, ownership.providerThreadId(), runtimeHomeId, store);
        var pending = issued.record().withStatus(ManagedAttachmentRecord.Status.PENDING_ACTIVATION);
        store.write(pending);
        return new IssuedAttachment(issued.proof(), pending);
    }

    /**
     * Issues the first pending attachment before the managed App Server has created its provider
     * thread.
     *
     * @param location         project location
     * @param projectId        durable project ID
     * @param provider         provider identifier
     * @param bindingSessionId existing binding session
     * @param runtimeHomeId    provider-owned runtime-home identity
     * @param store            durable attachment store
     * @return raw proof and pending attachment metadata
     * @throws Exception when durable setup is invalid
     */
    public synchronized IssuedAttachment issuePending(ProjectLocation location, String projectId, String provider, String bindingSessionId, String runtimeHomeId, ManagedAttachmentStore store) throws Exception {
        requireEmptyStore(location, projectId, provider, store);
        String proof = randomProof();
        var record = new ManagedAttachmentRecord(ManagedAttachmentRecord.CURRENT_SCHEMA_VERSION,
                projectId,
                provider,
                ProviderContinuityMode.MANAGED_CONTINUITY,
                bindingSessionId,
                null,
                1L,
                Sha256.hex(proof),
                runtimeHomeId,
                ManagedAttachmentRecord.Status.PENDING_ACTIVATION,
                1L,
                System.currentTimeMillis());
        store.write(record);
        return new IssuedAttachment(proof, record);
    }

    /**
     * Binds the exact provider thread returned by the managed App Server to a still-pending first
     * generation.
     *
     * @param store              exact attachment store
     * @param provider           canonical provider identifier
     * @param bindingSessionId   exact binding
     * @param threadId           exact provider-returned thread
     * @param expectedGeneration pending generation
     * @return updated pending attachment
     * @throws Exception when the pending record is stale or already bound
     */
    public synchronized ManagedAttachmentRecord bindProviderThread(ManagedAttachmentStore store, String provider, String bindingSessionId, String threadId, long expectedGeneration) throws Exception {
        Objects.requireNonNull(store, "store");
        requireCodex(provider);
        requireNonBlank(bindingSessionId, "bindingSessionId");
        requireNonBlank(threadId, "threadId");
        var prior = store.read().orElseThrow(() -> failure("attachment_missing"));
        if (!provider.equals(prior.provider()) || !bindingSessionId.equals(prior.bindingSessionId()) || prior.generation() != expectedGeneration || prior.status() != ManagedAttachmentRecord.Status.PENDING_ACTIVATION) {
            throw failure("managed_attachment_thread_binding_rejected");
        }

        if (prior.threadId() != null) {
            if (!prior.threadId().equals(threadId)) {
                throw failure("managed_attachment_thread_binding_rejected");
            }

            return prior;
        }

        var next = prior.withThread(threadId);
        store.write(next);
        return next;
    }

    /**
     * Authenticates an exact managed attachment without changing state.
     *
     * @param location project location
     * @param request  exact provider/binding/thread/proof request
     * @return authenticated existing runtime
     * @throws Exception when any exact predicate fails
     */
    @Override
    public synchronized AuthenticatedRuntime authenticate(ProjectLocation location, AttachmentRequest request) throws Exception {
        return authenticate(location, request, location.projectId().toString(), defaultStore(location, request.bindingSessionId()));
    }

    /**
     * Authenticates against an explicitly selected adapter-private store.
     *
     * @param location          project location
     * @param request           exact provider/binding/thread/proof request
     * @param expectedProjectId project identity
     * @param store             durable attachment store
     * @return authenticated existing runtime
     * @throws Exception when any exact predicate fails
     */
    public synchronized AuthenticatedRuntime authenticate(ProjectLocation location, AttachmentRequest request, String expectedProjectId, ManagedAttachmentStore store) throws Exception {
        Objects.requireNonNull(location, "location");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(store, "store");
        var record = store.read().orElseThrow(() -> failure("attachment_missing"));
        verifyRecord(record, request, expectedProjectId, false, false);
        return new AuthenticatedRuntime(record.provider(), record.bindingSessionId(), record.mode(), "synesis-managed-proof", record.generation());
    }

    /**
     * Authenticates a managed transport before authority activation.
     *
     * <p>This is deliberately separate from {@link #authenticate}:
     * {@code PENDING_ACTIVATION} proves the launch scope but is not an authority-bearing runtime.
     * Callers must keep the returned record quarantined until the trusted lifecycle changes it to
     * {@code ACTIVE}. Terminal, stale, wrong-scope, and proof-less requests remain rejected.</p>
     *
     * @param location          project location
     * @param request           exact provider/binding/thread/proof request
     * @param expectedProjectId project identity
     * @param store             durable attachment store
     * @return the authenticated non-secret attachment record
     * @throws Exception when the launch proof or scope is invalid
     */
    public synchronized ManagedAttachmentRecord authenticateTransport(ProjectLocation location, AttachmentRequest request, String expectedProjectId, ManagedAttachmentStore store) throws Exception {
        Objects.requireNonNull(location, "location");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(store, "store");
        var record = store.read().orElseThrow(() -> failure("attachment_missing"));
        verifyRecord(record, request, expectedProjectId, false, true);
        return record;
    }

    /**
     * Acquires the one process-local transport slot for an attachment generation.
     *
     * <p>The lock is separate from the durable record lock so lifecycle
     * activation can still update the record while the authenticated MCP process remains connected.
     * It contains no proof or authority data and is released by the operating system if the process
     * exits.</p>
     *
     * @param location         project location
     * @param bindingSessionId exact managed binding
     * @param generation       attachment generation
     * @return held transport slot
     * @throws IOException when another process already owns the slot
     */
    public TransportLease acquireTransport(ProjectLocation location, String bindingSessionId, long generation) throws IOException {
        Objects.requireNonNull(location, "location");
        Objects.requireNonNull(bindingSessionId, "bindingSessionId");
        if (generation < 1) {
            throw new IllegalArgumentException("generation must be positive");
        }

        var store = storeFor(location, bindingSessionId);
        var record = store.read().orElseThrow(() -> failure("attachment_missing"));
        if (record.generation() != generation || (record.status() != ManagedAttachmentRecord.Status.ACTIVE && record.status() != ManagedAttachmentRecord.Status.PENDING_ACTIVATION)) {
            throw failure("managed_transport_generation_rejected");
        }

        Path lockPath = store.file().resolveSibling(store.file().getFileName() + ".generation-" + generation + ".transport.lock");
        Files.createDirectories(lockPath.getParent());
        FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            FileLock lock = channel.tryLock();
            if (lock == null) {
                throw failure("managed_transport_already_connected");
            }

            return new TransportLease(channel, lock);
        } catch (OverlappingFileLockException | IOException failure) {
            try {
                channel.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            if (failure instanceof OverlappingFileLockException) {
                throw new IOException("managed_transport_already_connected", failure);
            }

            throw failure;
        }
    }

    /**
     * Replaces an attachment generation after trusted supervisor death evidence has been durably
     * recorded.
     *
     * <p>The old raw proof is intentionally not an input. The current
     * generation and durable proof hash are used only as the compare-and- replace fence; the new
     * proof is freshly minted and returned solely for trusted process setup.</p>
     *
     * @param location           project location
     * @param projectId          project identity
     * @param provider           provider identifier
     * @param bindingSessionId   exact provider binding
     * @param runtimeHomeId      replacement runtime-home identity
     * @param ownership          active provider-thread owner
     * @param store              durable attachment store
     * @param deathReceipts      trusted generation death receipts
     * @param expectedGeneration generation being replaced
     * @return fresh proof and pending replacement record
     * @throws Exception when death evidence, ownership, or generation fencing fails
     */
    public synchronized IssuedAttachment replaceAfterTrustedDeath(ProjectLocation location,
            String projectId,
            String provider,
            String bindingSessionId,
            String runtimeHomeId,
            ProviderThreadOwnershipRecord ownership,
            ManagedAttachmentStore store,
            ManagedRuntimeDeathReceiptStore deathReceipts,
            long expectedGeneration) throws Exception {
        Objects.requireNonNull(location, "location");
        requireCodex(provider);
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(deathReceipts, "deathReceipts");
        verifyOwnership(ownership, projectId, provider, bindingSessionId);
        var prior = store.read().orElseThrow(() -> failure("attachment_missing"));
        if (!projectId.equals(prior.projectId()) || !provider.equals(prior.provider()) || !bindingSessionId.equals(prior.bindingSessionId()) || prior.generation() != expectedGeneration || !ownership.providerThreadId()
                .equals(prior.threadId()) || (prior.status() != ManagedAttachmentRecord.Status.ACTIVE && prior.status() != ManagedAttachmentRecord.Status.DISCONNECTED)) {
            throw failure("managed_attachment_replacement_rejected");
        }
        if (!ownership.persistenceReady()) {
            throw failure("managed_provider_thread_not_persistence_ready");
        }

        ManagedRuntimeDeathReceipt receipt = deathReceipts.read(bindingSessionId, expectedGeneration).orElseThrow(() -> failure("managed_death_evidence_missing"));
        verifyDeathReceipt(receipt, projectId, provider, bindingSessionId, expectedGeneration);
        String proof = randomProof();
        var next = prior.nextGeneration(prior.threadId(), Sha256.hex(proof), runtimeHomeId, ManagedAttachmentRecord.Status.PENDING_ACTIVATION);
        if (!store.compareAndReplace(prior.generation(), prior.proofHash(), next)) {
            throw failure("managed_attachment_replacement_race");
        }

        return new IssuedAttachment(proof, next);
    }

    /**
     * Activates a pending generation after the trusted lifecycle has verified the exact
     * provider-thread response and readback.
     *
     * @param store              exact attachment store
     * @param expectedGeneration generation verified by the broker
     * @throws Exception when the record is missing, stale, or already fenced
     */
    public synchronized void activate(ManagedAttachmentStore store, long expectedGeneration) throws Exception {
        var prior = store.read().orElseThrow(() -> failure("attachment_missing"));
        if (prior.generation() != expectedGeneration || prior.status() != ManagedAttachmentRecord.Status.PENDING_ACTIVATION) {
            throw failure("managed_attachment_activation_rejected");
        }

        store.write(prior.withStatus(ManagedAttachmentRecord.Status.ACTIVE));
    }

    /**
     * Marks an exact attachment disconnected without lowering its generation.
     *
     * @param store durable attachment store
     * @throws Exception when the record is missing, terminal, or unwritable
     */
    public synchronized void markDisconnected(ManagedAttachmentStore store) throws Exception {
        var prior = store.read().orElseThrow(() -> failure("attachment_missing"));
        if (prior.status() == ManagedAttachmentRecord.Status.TERMINAL) {
            throw failure("attachment_terminal");
        }

        store.write(prior.withStatus(ManagedAttachmentRecord.Status.DISCONNECTED));
    }

    /**
     * Permanently fences an attachment.
     *
     * @param store durable attachment store
     * @throws Exception when the record is missing or unwritable
     */
    public synchronized void terminalize(ManagedAttachmentStore store) throws Exception {
        var prior = store.read().orElseThrow(() -> failure("attachment_missing"));
        if (prior.status() == ManagedAttachmentRecord.Status.TERMINAL) {
            return;
        }

        store.write(prior.withStatus(ManagedAttachmentRecord.Status.TERMINAL));
    }

    // endregion

    // region Package methods

    /**
     * Atomically consumes the current proof and replaces the attachment.
     *
     * @param location                     project location
     * @param request                      exact current attachment request
     * @param expectedProjectId            project identity
     * @param newThreadId                  exact replacement thread
     * @param runtimeHomeId                replacement runtime home
     * @param store                        durable attachment store
     * @param priorAttachmentProvenStopped whether the previous process is independently proven
     *                                     stopped
     * @return new raw proof and durable record
     * @throws Exception when the current state is stale, terminal, or invalid
     */
    synchronized IssuedAttachment reattach(ProjectLocation location,
            AttachmentRequest request,
            String expectedProjectId,
            String newThreadId,
            String runtimeHomeId,
            ManagedAttachmentStore store,
            boolean priorAttachmentProvenStopped) throws Exception {
        if (!priorAttachmentProvenStopped) {
            throw failure("attachment_live_or_ambiguous");
        }

        var prior = store.read().orElseThrow(() -> failure("attachment_missing"));
        verifyRecord(prior, request, expectedProjectId, true, false);
        String proof = randomProof();
        var next = prior.nextGeneration(newThreadId, Sha256.hex(proof), runtimeHomeId, ManagedAttachmentRecord.Status.ACTIVE);
        if (!store.compareAndReplace(prior.generation(), prior.proofHash(), next)) {
            throw failure("attachment_replacement_race");
        }

        return new IssuedAttachment(proof, next);
    }

    /**
     * Reattaches to the same provider-thread owner while rotating runtime proof.
     *
     * @param location                     project location
     * @param request                      exact current attachment request
     * @param expectedProjectId            project identity
     * @param ownership                    active durable provider-thread owner
     * @param runtimeHomeId                provider-owned runtime-home identity
     * @param store                        durable attachment store
     * @param priorAttachmentProvenStopped whether the prior tree is proven dead
     * @return fresh proof and generation record
     * @throws Exception when ownership, liveness, or fencing validation fails
     */
    synchronized IssuedAttachment reattachFromOwnership(ProjectLocation location,
            AttachmentRequest request,
            String expectedProjectId,
            ProviderThreadOwnershipRecord ownership,
            String runtimeHomeId,
            ManagedAttachmentStore store,
            boolean priorAttachmentProvenStopped) throws Exception {
        verifyOwnership(ownership, expectedProjectId, request.provider(), request.bindingSessionId());
        if (!ownership.providerThreadId().equals(request.threadId())) {
            throw failure("managed_provider_thread_mismatch");
        }

        IssuedAttachment issued = reattach(location, request, expectedProjectId, ownership.providerThreadId(), runtimeHomeId, store, priorAttachmentProvenStopped);
        var pending = issued.record().withStatus(ManagedAttachmentRecord.Status.PENDING_ACTIVATION);
        store.write(pending);
        return new IssuedAttachment(issued.proof(), pending);
    }

    /**
     * Whether a session ID can name a file in a folder without leaving it.
     *
     * @param id the session ID
     * @return whether it holds no separator and is not a dot name
     */
    static boolean isFileNameSafe(String id) {
        return id != null && !id.isBlank() && id.indexOf('/') < 0 && id.indexOf('\\') < 0 && !id.equals(".") && !id.equals("..");
    }

    // endregion

    // region Verification

    /**
     * Refuses an attachment request that does not match its stored record exactly: project, provider, session,
     * thread, generation, status, and the proof, compared in constant time.
     *
     * @param record            the stored record
     * @param request           the request
     * @param expectedProjectId the project
     * @param replacement       whether a reattachment replaces the record
     * @param allowPending      whether a record pending activation is accepted
     * @throws Exception {@code attachment_rejected} on any mismatch
     */
    private static void verifyRecord(ManagedAttachmentRecord record, AttachmentRequest request, String expectedProjectId, boolean replacement, boolean allowPending) throws Exception {
        var statusValid = replacement ? record.status() != ManagedAttachmentRecord.Status.TERMINAL
                : (record.status() == ManagedAttachmentRecord.Status.ACTIVE || (allowPending && record.status() == ManagedAttachmentRecord.Status.PENDING_ACTIVATION));
        if (!expectedProjectId.equals(record.projectId()) || !request.provider().equals(record.provider()) || !request.bindingSessionId().equals(record.bindingSessionId()) || !threadMatches(record, request, allowPending)
                || request.expectedGeneration() != record.generation() || !statusValid || !constantTimeEquals(record.proofHash(), Sha256.hex(request.proof()))) {
            throw failure("attachment_rejected");
        }
    }

    /**
     * Compares two digests in constant time, so a timing difference never tells how much of a guess matched.
     *
     * @param expected the stored digest
     * @param actual   the computed digest
     * @return whether they are equal
     */
    private static boolean constantTimeEquals(String expected, String actual) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII), actual.getBytes(StandardCharsets.US_ASCII));
    }

    /**
     * Whether the request names the record's thread, or, for a record pending activation, no thread yet.
     *
     * @param record       the stored record
     * @param request      the request
     * @param allowPending whether pending records are accepted
     * @return whether the thread matches
     */
    private static boolean threadMatches(ManagedAttachmentRecord record, AttachmentRequest request, boolean allowPending) {
        if (record.threadId() == null) {
            return allowPending && record.status() == ManagedAttachmentRecord.Status.PENDING_ACTIVATION && request.threadId() == null;
        }

        return record.threadId().equals(request.threadId());
    }

    /**
     * Refuses a thread ownership that is not active for exactly this project, provider and session.
     *
     * @param ownership        the ownership record
     * @param projectId        the project
     * @param provider         the provider
     * @param bindingSessionId the session
     * @throws IllegalStateException {@code provider_thread_ownership_rejected}
     */
    private static void verifyOwnership(ProviderThreadOwnershipRecord ownership, String projectId, String provider, String bindingSessionId) {
        Objects.requireNonNull(ownership, "ownership");
        if (ownership.status() != ProviderThreadOwnershipRecord.Status.ACTIVE || !projectId.equals(ownership.projectId()) || !provider.equals(ownership.provider())
                || !bindingSessionId.equals(ownership.bindingSessionId())) {
            throw new IllegalStateException("provider_thread_ownership_rejected");
        }
    }

    /**
     * Refuses a death receipt for another project, provider, session or generation.
     *
     * @param receipt          the receipt
     * @param projectId        the project
     * @param provider         the provider
     * @param bindingSessionId the session
     * @param generation       the generation
     * @throws IllegalStateException {@code managed_death_evidence_scope_rejected}
     */
    private static void verifyDeathReceipt(ManagedRuntimeDeathReceipt receipt, String projectId, String provider, String bindingSessionId, long generation) {
        if (!projectId.equals(receipt.projectId()) || !provider.equals(receipt.provider()) || !bindingSessionId.equals(receipt.bindingSessionId()) || receipt.generation() != generation) {
            throw failure("managed_death_evidence_scope_rejected");
        }
    }

    // endregion

    // region Argument checks

    /**
     * Refuses a provider without managed continuity.
     *
     * @param provider the provider
     * @throws IllegalArgumentException for any provider but Codex
     */
    private static void requireCodex(String provider) {
        if (!"codex".equals(provider)) {
            throw new IllegalArgumentException("managed continuity currently supports codex only");
        }
    }

    /**
     * Refuses a missing or blank value.
     *
     * @param value the value
     * @param label its name in the refusal
     * @throws IllegalArgumentException when it is blank
     */
    private static void requireNonBlank(String value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank()) {
            throw new IllegalArgumentException(label + " is invalid");
        }
    }

    /**
     * Refuses a first issue for another project, a provider without managed continuity, or a session that already has a
     * record.
     *
     * @param location  the project
     * @param projectId the project the record would name
     * @param provider  the provider
     * @param store     the session's store
     * @throws IOException when the store cannot be read
     * @throws IllegalStateException when a record exists
     */
    private static void requireEmptyStore(ProjectLocation location, String projectId, String provider, ManagedAttachmentStore store) throws IOException {
        Objects.requireNonNull(location, "location");
        requireCodex(provider);
        Objects.requireNonNull(store, "store");
        if (!location.projectId().toString().equals(projectId)) {
            throw new IllegalArgumentException("managed attachment project mismatch");
        }

        if (store.read().isPresent()) {
            throw new IllegalStateException("managed attachment already exists");
        }
    }

    /**
     * The refusal of an attachment operation.
     *
     * @param diagnostic its stable diagnostic
     * @return the failure
     */
    private static IllegalStateException failure(String diagnostic) {
        return new IllegalStateException(diagnostic);
    }

    // endregion

    // region Construction

    /**
     * The record file of one session's attachment.
     *
     * @param location         the project
     * @param bindingSessionId the session
     * @return its store
     * @throws IllegalArgumentException when the session ID could leave the attachment folder
     */
    private static ManagedAttachmentStore defaultStore(ProjectLocation location, String bindingSessionId) {
        if (!isFileNameSafe(bindingSessionId)) {
            throw new IllegalArgumentException("bindingSessionId is not a plain file name");
        }

        return new ManagedAttachmentStore(location.synesisDirectory().resolve("local/runtime/managed-continuity").resolve(bindingSessionId + ".json"));
    }

    /**
     * Draws a fresh raw proof.
     *
     * @return {@link #PROOF_BYTES} random bytes as hex
     */
    private String randomProof() {
        var bytes = new byte[PROOF_BYTES];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    // endregion

    // region Types

    /**
     * Raw proof plus durable public metadata; do not log the proof. {@link #toString()} leaves it out.
     *
     * @param proof  raw proof for trusted process setup
     * @param record durable non-secret attachment metadata
     */
    public record IssuedAttachment(String proof, ManagedAttachmentRecord record) {

        /**
         * Validates the trusted handoff result.
         */
        public IssuedAttachment {
            Objects.requireNonNull(proof, "proof");
            Objects.requireNonNull(record, "record");
            if (proof.length() != PROOF_BYTES * 2) {
                throw new IllegalArgumentException("invalid attachment proof");
            }
        }

        /**
         * Describes the attachment without its raw proof, so logging it cannot leak the proof.
         *
         * @return the record and a redacted proof
         */
        @Override
        public String toString() {
            return "IssuedAttachment[proof=<redacted>, record=" + record + "]";
        }
    }

    /**
     * Operating-system released slot for one managed transport generation.
     */
    public static final class TransportLease implements Closeable {

        /**
         * The open lock file.
         */
        private final FileChannel channel;
        /**
         * The held lock on it.
         */
        private final FileLock lock;

        /**
         * Holds an acquired slot.
         *
         * @param channel the open lock file
         * @param lock    the held lock
         */
        private TransportLease(FileChannel channel, FileLock lock) {
            this.channel = channel;
            this.lock = lock;
        }

        /**
         * Releases the transport slot and its file handle.
         *
         * @throws IOException when the operating-system resources cannot close
         */
        @Override
        public void close() throws IOException {
            try {
                lock.release();
            } finally {
                channel.close();
            }
        }
    }

    // endregion
}
