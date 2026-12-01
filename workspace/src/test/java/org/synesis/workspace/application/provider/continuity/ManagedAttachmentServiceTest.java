package org.synesis.workspace.application.provider.continuity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.Test;

import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.ProjectApplicationService;

/**
 * Verifies hash-only managed attachment authentication and fencing.
 */
final class ManagedAttachmentServiceTest {

    // region Constants

    /**
     * The runtime home the first attachment uses.
     */
    private static final String HOME = "home-a";

    /**
     * A provider thread an attachment is not bound to.
     */
    private static final String OTHER_THREAD = "thread-b";

    /**
     * The provider thread an attachment is bound to.
     */
    private static final String THREAD = "thread-a";

    /**
     * A binding session the attachments do not belong to.
     */
    private static final String OTHER_BINDING = "binding-b";

    /**
     * The binding session the attachments belong to.
     */
    private static final String BINDING = "binding-a";

    /**
     * The provider whose attachments the tests issue.
     */
    private static final String PROVIDER = "codex";

    // endregion

    // region Tests

    /**
     * Issuing an attachment stores only a hash of its proof, and the exact attachment authenticates with the proof.
     */
    @Test
    void issuesHashOnlyProofAndAuthenticatesExactAttachment() throws Exception {
        Path root = Files.createTempDirectory("synesis-managed-attachment-");
        ProjectLocation location = new ProjectApplicationService().init(root).location();
        var store = new ManagedAttachmentStore(root.resolve("adapter/attachment.json"));
        var service = new ManagedAttachmentService();

        ManagedAttachmentService.IssuedAttachment issued = service.issue(location, location.projectId().toString(), PROVIDER, BINDING, THREAD, HOME, store);

        assertEquals(64, issued.proof().length());
        assertNotEquals(issued.proof(), issued.record().proofHash());
        assertFalse(Files.readString(store.file()).contains(issued.proof()));
        var authenticated = service.authenticate(location, new RuntimeAuthenticator.AttachmentRequest(PROVIDER, BINDING, THREAD, 1L, issued.proof()), location.projectId().toString(), store);
        assertEquals(BINDING, authenticated.bindingSessionId());
        assertEquals(1L, authenticated.attachmentGeneration());
    }

    /**
     * The production issue path takes the thread from durable ownership, starts pending, and activates only when asked.
     */
    @Test
    void productionIssuePathDerivesThreadFromDurableOwnership() throws Exception {
        Path root = Files.createTempDirectory("synesis-managed-owned-attachment-");
        ProjectLocation location = new ProjectApplicationService().init(root).location();
        var store = new ManagedAttachmentStore(root.resolve("adapter/attachment.json"));
        var ownership = new ProviderThreadOwnershipStore(root.resolve("ownership")).acquire(location.projectId().toString(), PROVIDER, "thread-owned", BINDING);

        var issued = new ManagedAttachmentService().issueFromOwnership(location, location.projectId().toString(), PROVIDER, BINDING, "normal-provider-home", ownership, store);

        assertEquals("thread-owned", issued.record().threadId());
        assertEquals(ProviderContinuityMode.MANAGED_CONTINUITY, issued.record().mode());
        assertEquals(ManagedAttachmentRecord.Status.PENDING_ACTIVATION, store.read().orElseThrow().status());
        assertThrows(IllegalStateException.class,
                () -> new ManagedAttachmentService().authenticate(location, new RuntimeAuthenticator.AttachmentRequest(PROVIDER, BINDING, "thread-owned", 1L, issued.proof()), location.projectId().toString(), store));
        assertEquals(ManagedAttachmentRecord.Status.PENDING_ACTIVATION,
                new ManagedAttachmentService().authenticateTransport(location, new RuntimeAuthenticator.AttachmentRequest(PROVIDER, BINDING, "thread-owned", 1L, issued.proof()), location.projectId().toString(), store)
                        .status());
        new ManagedAttachmentService().activate(store, 1L);
        assertEquals(ManagedAttachmentRecord.Status.ACTIVE, store.read().orElseThrow().status());
    }

    /**
     * Transport authentication still rejects a wrong proof, a stale generation, and a terminal pending record.
     */
    @Test
    void transportAuthenticationStillRejectsWrongProofAndStaleOrTerminalPendingRecords() throws Exception {
        Path root = Files.createTempDirectory("synesis-managed-transport-fence-");
        ProjectLocation location = new ProjectApplicationService().init(root).location();
        var store = new ManagedAttachmentStore(root.resolve("adapter/attachment.json"));
        var ownership = new ProviderThreadOwnershipStore(root.resolve("ownership")).acquire(location.projectId().toString(), PROVIDER, "thread-owned", BINDING);
        var service = new ManagedAttachmentService();
        var issued = service.issueFromOwnership(location, location.projectId().toString(), PROVIDER, BINDING, "normal-provider-home", ownership, store);

        assertThrows(IllegalStateException.class,
                () -> service.authenticateTransport(location, new RuntimeAuthenticator.AttachmentRequest(PROVIDER, BINDING, "thread-owned", 1L, "0".repeat(64)), location.projectId().toString(), store));
        assertThrows(IllegalStateException.class,
                () -> service.authenticateTransport(location, new RuntimeAuthenticator.AttachmentRequest(PROVIDER, BINDING, "thread-owned", 2L, issued.proof()), location.projectId().toString(), store));
        service.terminalize(store);
        assertThrows(IllegalStateException.class,
                () -> service.authenticateTransport(location, new RuntimeAuthenticator.AttachmentRequest(PROVIDER, BINDING, "thread-owned", 1L, issued.proof()), location.projectId().toString(), store));
    }

    /**
     * Only one transport connection can hold a pending generation at a time, and the next can take it once released.
     */
    @Test
    void oneTransportConnectionWinsPerPendingGeneration() throws Exception {
        Path root = Files.createTempDirectory("synesis-managed-transport-slot-");
        ProjectLocation location = new ProjectApplicationService().init(root).location();
        ManagedAttachmentStore store = ManagedAttachmentService.storeFor(location, BINDING);
        var ownership = new ProviderThreadOwnershipStore(root.resolve("ownership")).acquire(location.projectId().toString(), PROVIDER, "thread-owned", BINDING);
        new ManagedAttachmentService().issueFromOwnership(location, location.projectId().toString(), PROVIDER, BINDING, "normal-provider-home", ownership, store);
        var service = new ManagedAttachmentService();

        try (ManagedAttachmentService.TransportLease first = service.acquireTransport(location, BINDING, 1L)) {
            assertTrue(first != null);
            assertThrows(Exception.class, () -> service.acquireTransport(location, BINDING, 1L));
        }
        try (ManagedAttachmentService.TransportLease second = service.acquireTransport(location, BINDING, 1L)) {
            assertTrue(second != null);
        }
    }

    /**
     * Reattaching from ownership is refused when it names another thread.
     */
    @Test
    void ownershipReplacementRejectsAThreadSwitch() throws Exception {
        Path root = Files.createTempDirectory("synesis-managed-owned-replacement-");
        ProjectLocation location = new ProjectApplicationService().init(root).location();
        var store = new ManagedAttachmentStore(root.resolve("adapter/attachment.json"));
        var ownership = new ProviderThreadOwnershipStore(root.resolve("ownership")).acquire(location.projectId().toString(), PROVIDER, "thread-owned", BINDING);
        var service = new ManagedAttachmentService();
        var issued = service.issueFromOwnership(location, location.projectId().toString(), PROVIDER, BINDING, "normal-provider-home", ownership, store);

        assertThrows(IllegalStateException.class,
                () -> service.reattachFromOwnership(location,
                        new RuntimeAuthenticator.AttachmentRequest(PROVIDER, BINDING, "thread-other", 1L, issued.proof()),
                        location.projectId().toString(),
                        ownership,
                        "normal-provider-home",
                        store,
                        true));
    }

    /**
     * A wrong binding, thread or generation is rejected, and after a rotation the old proof no longer works.
     */
    @Test
    void rejectsWrongScopeProofThreadGenerationAndReplayAfterRotation() throws Exception {
        Path root = Files.createTempDirectory("synesis-managed-fence-");
        ProjectLocation location = new ProjectApplicationService().init(root).location();
        var store = new ManagedAttachmentStore(root.resolve("adapter/attachment.json"));
        var service = new ManagedAttachmentService();
        var issued = service.issue(location, location.projectId().toString(), PROVIDER, BINDING, THREAD, HOME, store);

        assertThrows(IllegalStateException.class,
                () -> service.authenticate(location, new RuntimeAuthenticator.AttachmentRequest(PROVIDER, OTHER_BINDING, THREAD, 1L, issued.proof()), location.projectId().toString(), store));
        assertThrows(IllegalStateException.class,
                () -> service.authenticate(location, new RuntimeAuthenticator.AttachmentRequest(PROVIDER, BINDING, OTHER_THREAD, 1L, issued.proof()), location.projectId().toString(), store));
        assertThrows(IllegalStateException.class,
                () -> service.authenticate(location, new RuntimeAuthenticator.AttachmentRequest(PROVIDER, BINDING, THREAD, 2L, issued.proof()), location.projectId().toString(), store));

        var replacement = service.reattach(location, new RuntimeAuthenticator.AttachmentRequest(PROVIDER, BINDING, THREAD, 1L, issued.proof()), location.projectId().toString(), THREAD, HOME, store, true);
        assertEquals(2L, replacement.record().generation());
        assertNotEquals(issued.proof(), replacement.proof());
        assertThrows(IllegalStateException.class,
                () -> service.authenticate(location, new RuntimeAuthenticator.AttachmentRequest(PROVIDER, BINDING, THREAD, 1L, issued.proof()), location.projectId().toString(), store));
        assertTrue(Files.readString(store.file()).contains(replacement.record().proofHash()));
    }

    /**
     * A terminal attachment cannot be reattached.
     */
    @Test
    void terminalAttachmentCannotBeRevived() throws Exception {
        Path root = Files.createTempDirectory("synesis-managed-terminal-");
        ProjectLocation location = new ProjectApplicationService().init(root).location();
        var store = new ManagedAttachmentStore(root.resolve("adapter/attachment.json"));
        var service = new ManagedAttachmentService();
        var issued = service.issue(location, location.projectId().toString(), PROVIDER, BINDING, THREAD, HOME, store);
        service.terminalize(store);
        assertThrows(IllegalStateException.class,
                () -> service.reattach(location, new RuntimeAuthenticator.AttachmentRequest(PROVIDER, BINDING, THREAD, 1L, issued.proof()), location.projectId().toString(), THREAD, HOME, store, true));
    }

    /**
     * A disconnected attachment can rotate to a new thread and home after the stop is proven.
     */
    @Test
    void disconnectedAttachmentCanRotateAfterProvenStop() throws Exception {
        Path root = Files.createTempDirectory("synesis-managed-disconnected-");
        ProjectLocation location = new ProjectApplicationService().init(root).location();
        var store = new ManagedAttachmentStore(root.resolve("adapter/attachment.json"));
        var service = new ManagedAttachmentService();
        var issued = service.issue(location, location.projectId().toString(), PROVIDER, BINDING, THREAD, HOME, store);
        service.markDisconnected(store);

        var replacement = service.reattach(location, new RuntimeAuthenticator.AttachmentRequest(PROVIDER, BINDING, THREAD, 1L, issued.proof()), location.projectId().toString(), OTHER_THREAD, "home-b", store, true);

        assertEquals(2L, replacement.record().generation());
        assertEquals(OTHER_THREAD, replacement.record().threadId());
        assertEquals(ManagedAttachmentRecord.Status.ACTIVE, store.read().orElseThrow().status());
    }

    /**
     * When two services race to replace an attachment, exactly one wins and the generation advances once.
     */
    @Test
    void crossServiceReplacementRaceHasOneWinner() throws Exception {
        Path root = Files.createTempDirectory("synesis-managed-race-");
        ProjectLocation location = new ProjectApplicationService().init(root).location();
        var store = new ManagedAttachmentStore(root.resolve("adapter/attachment.json"));
        var firstService = new ManagedAttachmentService();
        var secondService = new ManagedAttachmentService();
        var issued = firstService.issue(location, location.projectId().toString(), PROVIDER, BINDING, THREAD, HOME, store);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var winners = new AtomicInteger();
        try (var executor = Executors.newFixedThreadPool(2)) {
            for (var service : new ManagedAttachmentService[]{firstService, secondService}) {
                executor.submit(() -> {
                    try {
                        ready.countDown();
                        start.await();
                        service.reattach(location, new RuntimeAuthenticator.AttachmentRequest(PROVIDER, BINDING, THREAD, 1L, issued.proof()), location.projectId().toString(), THREAD, HOME, store, true);
                        winners.incrementAndGet();
                    } catch (Exception expected) {
                        // Exactly one caller must lose the compare-and-replace fence.
                    }
                    return null;
                });
            }
            ready.await();
            start.countDown();
        }
        assertEquals(1, winners.get());
        assertEquals(2L, store.read().orElseThrow().generation());
    }

    /**
     * An active attachment cannot be replaced without a trusted death receipt.
     */
    @Test
    void activeAttachmentWithoutTrustedDeathReceiptCannotBeReplaced() throws Exception {
        Path root = Files.createTempDirectory("synesis-managed-no-death-receipt-");
        ProjectLocation location = new ProjectApplicationService().init(root).location();
        ManagedAttachmentStore store = ManagedAttachmentService.storeFor(location, BINDING);
        var ownership = ProviderThreadOwnershipStore.storeFor(location).acquire(location.projectId().toString(), PROVIDER, THREAD, BINDING);
        var issued = new ManagedAttachmentService().issue(location, location.projectId().toString(), PROVIDER, BINDING, THREAD, HOME, store);

        assertThrows(IllegalStateException.class,
                () -> new ManagedAttachmentService().replaceAfterTrustedDeath(location,
                        location.projectId().toString(),
                        PROVIDER,
                        BINDING,
                        "home-b",
                        ownership,
                        store,
                        ManagedRuntimeDeathReceiptStore.storeFor(location),
                        1L));
        assertEquals(issued.record(), store.read().orElseThrow());
    }

    /**
     * A trusted death receipt allows replacement without the old proof, keeps the thread ownership, and can be used
     * once.
     */
    @Test
    void trustedDeathReceiptAllowsProoflessReplacementAndPreservesOwnership() throws Exception {
        Path root = Files.createTempDirectory("synesis-managed-proofless-replacement-");
        ProjectLocation location = new ProjectApplicationService().init(root).location();
        ManagedAttachmentStore store = ManagedAttachmentService.storeFor(location, BINDING);
        ProviderThreadOwnershipStore.storeFor(location).acquire(location.projectId().toString(), PROVIDER, THREAD, BINDING);
        var ownership = ProviderThreadOwnershipStore.storeFor(location).markPersistenceReady(location.projectId().toString(), PROVIDER, THREAD, BINDING);
        var service = new ManagedAttachmentService();
        var issued = service.issue(location, location.projectId().toString(), PROVIDER, BINDING, THREAD, HOME, store);
        var receiptStore = ManagedRuntimeDeathReceiptStore.storeFor(location);
        receiptStore.write(new ManagedRuntimeDeathReceipt(1,
                location.projectId().toString(),
                PROVIDER,
                BINDING,
                1L,
                7123L,
                991L,
                "codex.exe",
                "codex app-server",
                "managed-supervisor",
                1L,
                System.currentTimeMillis()));

        var replacement = service.replaceAfterTrustedDeath(location, location.projectId().toString(), PROVIDER, BINDING, "home-b", ownership, store, receiptStore, 1L);

        assertEquals(2L, replacement.record().generation());
        assertEquals(THREAD, replacement.record().threadId());
        assertNotEquals(issued.proof(), replacement.proof());
        assertEquals(ManagedAttachmentRecord.Status.PENDING_ACTIVATION, replacement.record().status());
        assertEquals(ownership, ProviderThreadOwnershipStore.storeFor(location).findByBinding(PROVIDER, BINDING).orElseThrow());
        assertThrows(IllegalStateException.class,
                () -> service.authenticate(location, new RuntimeAuthenticator.AttachmentRequest(PROVIDER, BINDING, THREAD, 1L, issued.proof()), location.projectId().toString(), store));
        assertThrows(IllegalStateException.class, () -> service.replaceAfterTrustedDeath(location, location.projectId().toString(), PROVIDER, BINDING, "home-c", ownership, store, receiptStore, 1L));
    }

    /**
     * A death receipt must match the exact generation and binding to allow a replacement.
     */
    @Test
    void deathReceiptMustMatchExactGenerationAndBinding() throws Exception {
        Path root = Files.createTempDirectory("synesis-managed-death-scope-");
        ProjectLocation location = new ProjectApplicationService().init(root).location();
        ManagedAttachmentStore store = ManagedAttachmentService.storeFor(location, BINDING);
        var ownership = ProviderThreadOwnershipStore.storeFor(location).acquire(location.projectId().toString(), PROVIDER, THREAD, BINDING);
        new ManagedAttachmentService().issue(location, location.projectId().toString(), PROVIDER, BINDING, THREAD, HOME, store);
        var receiptStore = ManagedRuntimeDeathReceiptStore.storeFor(location);
        receiptStore.write(new ManagedRuntimeDeathReceipt(1,
                location.projectId().toString(),
                PROVIDER,
                BINDING,
                2L,
                7123L,
                991L,
                "codex.exe",
                "codex app-server",
                "managed-supervisor",
                1L,
                System.currentTimeMillis()));

        assertThrows(IllegalStateException.class,
                () -> new ManagedAttachmentService().replaceAfterTrustedDeath(location, location.projectId().toString(), PROVIDER, BINDING, "home-b", ownership, store, receiptStore, 1L));
    }

    /**
     * A provisional provider thread cannot be replaced after a trusted death.
     */
    @Test
    void provisionalProviderThreadCannotBeReplacedAfterTrustedDeath() throws Exception {
        Path root = Files.createTempDirectory("synesis-managed-provisional-replacement-");
        ProjectLocation location = new ProjectApplicationService().init(root).location();
        ManagedAttachmentStore store = ManagedAttachmentService.storeFor(location, BINDING);
        var ownership = ProviderThreadOwnershipStore.storeFor(location).acquire(location.projectId().toString(), PROVIDER, THREAD, BINDING);
        new ManagedAttachmentService().issue(location, location.projectId().toString(), PROVIDER, BINDING, THREAD, HOME, store);
        var receiptStore = ManagedRuntimeDeathReceiptStore.storeFor(location);
        receiptStore.write(new ManagedRuntimeDeathReceipt(1,
                location.projectId().toString(),
                PROVIDER,
                BINDING,
                1L,
                7123L,
                991L,
                "codex.exe",
                "codex app-server",
                "managed-supervisor",
                1L,
                System.currentTimeMillis()));

        assertThrows(IllegalStateException.class,
                () -> new ManagedAttachmentService().replaceAfterTrustedDeath(location, location.projectId().toString(), PROVIDER, BINDING, "home-b", ownership, store, receiptStore, 1L));
        assertEquals(1L, store.read().orElseThrow().generation());
    }

    /**
     * A pending generation can bind its provider thread after start and before activation, once and not to another
     * thread.
     */
    @Test
    void pendingGenerationCanBindThreadAfterStartBeforeActivation() throws Exception {
        Path root = Files.createTempDirectory("synesis-managed-pending-thread-");
        ProjectLocation location = new ProjectApplicationService().init(root).location();
        ManagedAttachmentStore store = ManagedAttachmentService.storeFor(location, BINDING);
        var service = new ManagedAttachmentService();
        var issued = service.issuePending(location, location.projectId().toString(), PROVIDER, BINDING, HOME, store);

        assertEquals(null, issued.record().threadId());
        var bound = service.bindProviderThread(store, PROVIDER, BINDING, THREAD, 1L);

        assertEquals(THREAD, bound.threadId());
        assertEquals(ManagedAttachmentRecord.Status.PENDING_ACTIVATION, bound.status());
        assertEquals(bound, service.bindProviderThread(store, PROVIDER, BINDING, THREAD, 1L));
        assertThrows(IllegalStateException.class, () -> service.bindProviderThread(store, PROVIDER, BINDING, OTHER_THREAD, 1L));
        service.activate(store, 1L);
        assertEquals(THREAD, store.read().orElseThrow().threadId());
    }

    /**
     * Two replacement attempts without the old proof have exactly one winner.
     */
    @Test
    void twoProoflessReplacementAttemptsHaveOneWinner() throws Exception {
        Path root = Files.createTempDirectory("synesis-managed-proofless-race-");
        ProjectLocation location = new ProjectApplicationService().init(root).location();
        ManagedAttachmentStore store = ManagedAttachmentService.storeFor(location, BINDING);
        ProviderThreadOwnershipStore.storeFor(location).acquire(location.projectId().toString(), PROVIDER, THREAD, BINDING);
        var ownership = ProviderThreadOwnershipStore.storeFor(location).markPersistenceReady(location.projectId().toString(), PROVIDER, THREAD, BINDING);
        new ManagedAttachmentService().issue(location, location.projectId().toString(), PROVIDER, BINDING, THREAD, HOME, store);
        var receiptStore = ManagedRuntimeDeathReceiptStore.storeFor(location);
        receiptStore.write(new ManagedRuntimeDeathReceipt(1,
                location.projectId().toString(),
                PROVIDER,
                BINDING,
                1L,
                7123L,
                991L,
                "codex.exe",
                "codex app-server",
                "managed-supervisor",
                1L,
                System.currentTimeMillis()));
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var winners = new AtomicInteger();
        try (var executor = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 2; i++) {
                executor.submit(() -> {
                    try {
                        ready.countDown();
                        start.await();
                        new ManagedAttachmentService().replaceAfterTrustedDeath(location, location.projectId().toString(), PROVIDER, BINDING, "home-b", ownership, store, receiptStore, 1L);
                        winners.incrementAndGet();
                    } catch (Exception expected) {
                        // The generation/proof compare-and-replace fence rejects the loser.
                    }
                    return null;
                });
            }
            ready.await();
            start.countDown();
        }
        assertEquals(1, winners.get());
        assertEquals(2L, store.read().orElseThrow().generation());
    }

    /**
     * A terminal attachment cannot be replaced even with a death receipt.
     */
    @Test
    void terminalAttachmentCannotUseDeathReceiptForReplacement() throws Exception {
        Path root = Files.createTempDirectory("synesis-managed-terminal-death-");
        ProjectLocation location = new ProjectApplicationService().init(root).location();
        ManagedAttachmentStore store = ManagedAttachmentService.storeFor(location, BINDING);
        var ownership = ProviderThreadOwnershipStore.storeFor(location).acquire(location.projectId().toString(), PROVIDER, THREAD, BINDING);
        new ManagedAttachmentService().issue(location, location.projectId().toString(), PROVIDER, BINDING, THREAD, HOME, store);
        var service = new ManagedAttachmentService();
        service.terminalize(store);
        var receiptStore = ManagedRuntimeDeathReceiptStore.storeFor(location);
        receiptStore.write(new ManagedRuntimeDeathReceipt(1,
                location.projectId().toString(),
                PROVIDER,
                BINDING,
                1L,
                7123L,
                991L,
                "codex.exe",
                "codex app-server",
                "managed-supervisor",
                1L,
                System.currentTimeMillis()));

        assertThrows(IllegalStateException.class, () -> service.replaceAfterTrustedDeath(location, location.projectId().toString(), PROVIDER, BINDING, "home-b", ownership, store, receiptStore, 1L));
    }

    /**
     * A session identifier that could leave the attachment folder is refused as a file name.
     */
    @Test
    void aSessionIdThatCouldLeaveTheAttachmentFolderIsRefused() {
        assertTrue(ManagedAttachmentService.isFileNameSafe("session-1b2c"));
        assertFalse(ManagedAttachmentService.isFileNameSafe("../escape"));
        assertFalse(ManagedAttachmentService.isFileNameSafe("..\\escape"));
        assertFalse(ManagedAttachmentService.isFileNameSafe(".."));
        assertFalse(ManagedAttachmentService.isFileNameSafe(" "));
    }

    /**
     * The text form of an issued attachment never contains its proof.
     */
    @Test
    void anIssuedAttachmentNeverPrintsItsProof() {
        var proof = "a".repeat(64);
        var record = new ManagedAttachmentRecord(ManagedAttachmentRecord.CURRENT_SCHEMA_VERSION, "p", PROVIDER, ProviderContinuityMode.MANAGED_CONTINUITY, BINDING, null, 1L, "b".repeat(64),
                HOME, ManagedAttachmentRecord.Status.PENDING_ACTIVATION, 1L, 1L);
        assertFalse(new ManagedAttachmentService.IssuedAttachment(proof, record).toString().contains(proof));
    }

    // endregion
}
