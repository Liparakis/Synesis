package org.synesis.coordination.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.ProjectionValidation;
import org.synesis.coordination.domain.capability.CapabilityContract;
import org.synesis.coordination.domain.capability.CapabilityLifecycleState;
import org.synesis.coordination.domain.capability.CapabilityRequestHandle;
import org.synesis.coordination.domain.capability.CapabilityRequestPayload;
import org.synesis.coordination.domain.capability.CapabilityRequestProjection;
import org.synesis.coordination.domain.capability.CapabilityRequestRecord;
import org.synesis.coordination.domain.identity.ImplementationRevision;
import org.synesis.coordination.domain.integration.ImplementationEventPayload;
import org.synesis.coordination.domain.integration.ImplementationRevisionRecord;
import org.synesis.coordination.domain.integration.ValidationContextRecord;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.link.identity.NodeIdentity;

/**
 * Tests Stage 2B Slice 2 capability lifecycle events in the projection and codec.
 */
class ImplementationLifecycleTest {

    // region Constants

    /**
     * The handle of the capability request in every test.
     */
    private static final String REQUEST_HANDLE = "req_TEST1234567890ABCDEF";

    /**
     * The capability the request asks for.
     */
    private static final String CAPABILITY = "catalog.product-query";

    /**
     * The file the implementation changes.
     */
    private static final String MAIN_FILE = "src/Main.java";

    /**
     * The summary of the first published implementation.
     */
    private static final String FIRST_REVISION = "First revision";

    /** Sequence of the first event appended to a fresh store, which is the revision a request is created at. */
    private static final long CAPABILITY_CREATED_AT_SEQUENCE = 1L;

    // endregion

    // region Tests

    /**
     * An implementation payload decodes with every field as written.
     */
    @Test
    void implementationEventPayloadRoundTrip() throws Exception {
        var handle = CapabilityRequestHandle.parse(REQUEST_HANDLE);
        var ownerLineage = UUID.randomUUID();
        List<String> changedPaths = List.of("src/Foo.java", "src/Bar.java");
        List<String> failedTests = List.of("FooTest.shouldReturnBar");

        var payload = new ImplementationEventPayload(handle,
                ownerLineage,
                1,
                "abc123",
                "def456",
                changedPaths,
                "Initial implementation",
                "revision_required",
                "Test failure",
                failedTests,
                "/tmp/validation-worktree",
                "requester-session-1");

        byte[] encoded = payload.encode();
        var decoded = ImplementationEventPayload.decode(encoded);

        assertEquals(handle.value(), decoded.handle().value());
        assertEquals(ownerLineage, decoded.authorityLineageId());
        assertEquals(1, decoded.revisionNumber());
        assertEquals("abc123", decoded.baseCommit());
        assertEquals("def456", decoded.commitSha());
        assertEquals(changedPaths, decoded.changedPaths());
        assertEquals("Initial implementation", decoded.summary());
        assertEquals("revision_required", decoded.validationResult());
        assertEquals("Test failure", decoded.validationReason());
        assertEquals(failedTests, decoded.failedAcceptanceTests());
        assertEquals("/tmp/validation-worktree", decoded.worktreePath());
        assertEquals("requester-session-1", decoded.requesterSessionId());
    }

    /**
     * A request moves through accepted, implementation available, validating, revision required, a second implementation
     * and validated, with its validation context following.
     */
    @Test
    void fullLifecycleProjectionWithSlice2States(@TempDir Path tempDir) throws Exception {
        var projectId = UUID.randomUUID();
        var requesterIdentity = NodeIdentity.generate();
        var ownerIdentity = NodeIdentity.generate();

        var store = new PredictionEventStore(tempDir, projectId);

        var handle = CapabilityRequestHandle.parse(REQUEST_HANDLE);
        var lineage = UUID.randomUUID();
        var contract = new CapabilityContract("UUID id",
                "Optional<P>",
                List.of("behavior"),
                List.of("test"));

        // 1. Create request
        var created = new CapabilityRequestPayload(handle,
                CAPABILITY,
                requesterIdentity.nodeId(),
                ownerIdentity.nodeId(),
                lineage,
                contract,
                CapabilityLifecycleState.AWAITING_OWNER,
                null,
                0);
        store.append(UUID.randomUUID(),
                PredictionEventType.CAPABILITY_REQUEST_CREATED,
                requesterIdentity.nodeId(),
                created.encode(),
                requesterIdentity);

        // 2. Owner accepts
        var accepted = new CapabilityRequestPayload(handle,
                CAPABILITY,
                requesterIdentity.nodeId(),
                ownerIdentity.nodeId(),
                lineage,
                contract,
                CapabilityLifecycleState.ACCEPTED,
                null,
                CAPABILITY_CREATED_AT_SEQUENCE);
        store.append(UUID.randomUUID(),
                PredictionEventType.CAPABILITY_REQUEST_ACCEPTED,
                ownerIdentity.nodeId(),
                accepted.encode(),
                ownerIdentity);

        CapabilityRequestProjection proj = store.capabilityRequestProjection();
        assertEquals(CapabilityLifecycleState.ACCEPTED, proj.findByHandle(handle.value()).orElseThrow().state());

        // 3. Owner publishes implementation
        var published = new ImplementationEventPayload(handle,
                lineage,
                1,
                "abc0",
                "def1",
                List.of(MAIN_FILE),
                FIRST_REVISION,
                "",
                "",
                List.of(),
                "");
        store.append(UUID.randomUUID(),
                PredictionEventType.CAPABILITY_IMPLEMENTATION_PUBLISHED,
                ownerIdentity.nodeId(),
                published.encode(),
                ownerIdentity);

        assertEquals(CapabilityLifecycleState.IMPLEMENTATION_AVAILABLE,
                proj.findByHandle(handle.value()).orElseThrow().state());
        Optional<ImplementationRevisionRecord> impl = proj.findLatestImplementation(handle);
        assertTrue(impl.isPresent());
        assertEquals(new ImplementationRevision(1), impl.orElseThrow().revisionIdentity());
        assertEquals(impl, proj.findImplementation(handle, new ImplementationRevision(1)));
        assertEquals(1, impl.get().revisionNumber());
        assertEquals("def1", impl.get().commitSha());

        // 4. Requester starts validation
        var validationStarted = new ImplementationEventPayload(handle,
                lineage,
                1,
                "abc0",
                "def1",
                List.of(MAIN_FILE),
                FIRST_REVISION,
                "",
                "",
                List.of(),
                "/tmp/val-wt");
        store.append(UUID.randomUUID(),
                PredictionEventType.CAPABILITY_VALIDATION_STARTED,
                requesterIdentity.nodeId(),
                validationStarted.encode(),
                requesterIdentity);

        assertEquals(CapabilityLifecycleState.VALIDATING, proj.findByHandle(handle.value()).orElseThrow().state());
        Optional<ValidationContextRecord> ctx = proj.findValidationContext(handle.value());
        assertTrue(ctx.isPresent());
        assertEquals("/tmp/val-wt", ctx.get().worktreePath());

        // 5. Requester requests revision
        var revRequired = new ImplementationEventPayload(handle,
                lineage,
                1,
                "abc0",
                "def1",
                List.of(MAIN_FILE),
                FIRST_REVISION,
                "revision_required",
                "Missing test coverage",
                List.of("FooTest"),
                "");
        store.append(UUID.randomUUID(),
                PredictionEventType.CAPABILITY_IMPLEMENTATION_REVISION_REQUIRED,
                requesterIdentity.nodeId(),
                revRequired.encode(),
                requesterIdentity);

        assertEquals(CapabilityLifecycleState.IMPLEMENTING, proj.findByHandle(handle.value()).orElseThrow().state());
        assertFalse(proj.findValidationContext(handle.value()).isPresent());
        assertEquals("Missing test coverage", proj.findByHandle(handle.value()).orElseThrow().reason());

        // 6. Owner publishes revision 2
        var published2 = new ImplementationEventPayload(handle,
                lineage,
                2,
                "def1",
                "ghi2",
                List.of(MAIN_FILE, "src/MainTest.java"),
                "Second revision with tests",
                "",
                "",
                List.of(),
                "");
        store.append(UUID.randomUUID(),
                PredictionEventType.CAPABILITY_IMPLEMENTATION_PUBLISHED,
                ownerIdentity.nodeId(),
                published2.encode(),
                ownerIdentity);

        assertEquals(CapabilityLifecycleState.IMPLEMENTATION_AVAILABLE,
                proj.findByHandle(handle.value()).orElseThrow().state());
        assertEquals(2, proj.findLatestImplementation(handle.value()).orElseThrow().revisionNumber());

        // 7. Requester validates revision 2 (start + validate in one sequence)
        var val2Started = new ImplementationEventPayload(handle,
                lineage,
                2,
                "def1",
                "ghi2",
                List.of(MAIN_FILE, "src/MainTest.java"),
                "Second revision with tests",
                "",
                "",
                List.of(),
                "/tmp/val-wt-2");
        store.append(UUID.randomUUID(),
                PredictionEventType.CAPABILITY_VALIDATION_STARTED,
                requesterIdentity.nodeId(),
                val2Started.encode(),
                requesterIdentity);

        var validatedPayload = new ImplementationEventPayload(handle,
                lineage,
                2,
                "def1",
                "ghi2",
                List.of(),
                "done",
                "accepted",
                "",
                List.of(),
                "");
        store.append(UUID.randomUUID(),
                PredictionEventType.CAPABILITY_IMPLEMENTATION_VALIDATED,
                requesterIdentity.nodeId(),
                validatedPayload.encode(),
                requesterIdentity);

        assertEquals(CapabilityLifecycleState.VALIDATED, proj.findByHandle(handle.value()).orElseThrow().state());
        assertFalse(proj.findValidationContext(handle.value()).isPresent());
    }

    /**
     * A request that reached implementation available is read back with the same state and implementation after a store
     * reopens.
     */
    @Test
    void sliceLifecycleStatesArePersistedAndReplayable(@TempDir Path tempDir) throws Exception {
        var projectId = UUID.randomUUID();
        var requesterIdentity = NodeIdentity.generate();
        var ownerIdentity = NodeIdentity.generate();

        var store1 = new PredictionEventStore(tempDir, projectId);

        var handle = CapabilityRequestHandle.parse(REQUEST_HANDLE);
        var lineage = UUID.randomUUID();
        var contract = new CapabilityContract("UUID id",
                "Optional<P>",
                List.of("behavior"),
                List.of("test"));

        var created = new CapabilityRequestPayload(handle,
                CAPABILITY,
                requesterIdentity.nodeId(),
                ownerIdentity.nodeId(),
                lineage,
                contract,
                CapabilityLifecycleState.AWAITING_OWNER,
                null,
                0);
        store1.append(UUID.randomUUID(),
                PredictionEventType.CAPABILITY_REQUEST_CREATED,
                requesterIdentity.nodeId(),
                created.encode(),
                requesterIdentity);

        var accepted = new CapabilityRequestPayload(handle,
                CAPABILITY,
                requesterIdentity.nodeId(),
                ownerIdentity.nodeId(),
                lineage,
                contract,
                CapabilityLifecycleState.ACCEPTED,
                null,
                CAPABILITY_CREATED_AT_SEQUENCE);
        store1.append(UUID.randomUUID(),
                PredictionEventType.CAPABILITY_REQUEST_ACCEPTED,
                ownerIdentity.nodeId(),
                accepted.encode(),
                ownerIdentity);

        var published = new ImplementationEventPayload(handle,
                lineage,
                1,
                "abc0",
                "def1",
                List.of(MAIN_FILE),
                FIRST_REVISION,
                "",
                "",
                List.of(),
                "");
        store1.append(UUID.randomUUID(),
                PredictionEventType.CAPABILITY_IMPLEMENTATION_PUBLISHED,
                ownerIdentity.nodeId(),
                published.encode(),
                ownerIdentity);

        // Simulate restart by opening a new store on the same directory
        var store2 = new PredictionEventStore(tempDir, projectId);
        CapabilityRequestProjection proj = store2.capabilityRequestProjection();

        CapabilityRequestRecord record = proj.findByHandle(handle.value()).orElseThrow();
        assertNotNull(record);
        assertEquals(CapabilityLifecycleState.IMPLEMENTATION_AVAILABLE, record.state());
        assertEquals(1, proj.findLatestImplementation(handle.value()).orElseThrow().revisionNumber());
        assertEquals("def1", proj.findLatestImplementation(handle.value()).orElseThrow().commitSha());
    }

    /**
     * Validating each capability event on a copy gives the same result as applying it and leaves the projection
     * untouched.
     */
    @Test
    void capabilityValidationMatchesApplyOnACopyAndLeavesTheProjectionUntouched(@TempDir Path tempDir)
            throws Exception {
        var projectId = UUID.randomUUID();
        var requester = NodeIdentity.generate();
        var owner = NodeIdentity.generate();
        var store = new PredictionEventStore(tempDir, projectId);
        var handle = CapabilityRequestHandle.parse(REQUEST_HANDLE);
        var lineage = UUID.randomUUID();
        var contract = new CapabilityContract("UUID id", "Optional<P>", List.of("behavior"),
                List.of("test"));
        store.append(UUID.randomUUID(), PredictionEventType.CAPABILITY_REQUEST_CREATED, requester.nodeId(),
                new CapabilityRequestPayload(handle, CAPABILITY, requester.nodeId(), owner.nodeId(),
                        lineage, contract, CapabilityLifecycleState.AWAITING_OWNER, null, 0).encode(), requester);
        store.append(UUID.randomUUID(), PredictionEventType.CAPABILITY_REQUEST_ACCEPTED, owner.nodeId(),
                new CapabilityRequestPayload(handle, CAPABILITY, requester.nodeId(), owner.nodeId(),
                        lineage, contract, CapabilityLifecycleState.ACCEPTED, null, CAPABILITY_CREATED_AT_SEQUENCE)
                        .encode(), owner);
        store.append(UUID.randomUUID(), PredictionEventType.CAPABILITY_IMPLEMENTATION_PUBLISHED, owner.nodeId(),
                new ImplementationEventPayload(handle, lineage, 1, "abc0", "def1", List.of(MAIN_FILE),
                        FIRST_REVISION, "", "", List.of(), "").encode(), owner);

        ProjectionValidation.assertValidateMatchesApplyOnCopy(store.events());
    }

    /**
     * After validation the owner can publish a new revision at a new commit, but publishing again at the same commit is
     * refused.
     */
    @Test
    void ownerRevisionAfterValidationIsANewRevisionButTheSameCommitIsRefused(@TempDir Path tempDir) throws Exception {
        var projectId = UUID.randomUUID();
        var requester = NodeIdentity.generate();
        var owner = NodeIdentity.generate();
        var store = new PredictionEventStore(tempDir, projectId);
        var handle = CapabilityRequestHandle.parse(REQUEST_HANDLE);
        var lineage = UUID.randomUUID();
        var contract = new CapabilityContract("UUID id", "Optional<P>", List.of("behavior"), List.of("test"));
        store.append(UUID.randomUUID(), PredictionEventType.CAPABILITY_REQUEST_CREATED, requester.nodeId(),
                new CapabilityRequestPayload(handle, CAPABILITY, requester.nodeId(), owner.nodeId(),
                        lineage, contract, CapabilityLifecycleState.AWAITING_OWNER, null, 0).encode(), requester);
        store.append(UUID.randomUUID(), PredictionEventType.CAPABILITY_REQUEST_ACCEPTED, owner.nodeId(),
                new CapabilityRequestPayload(handle, CAPABILITY, requester.nodeId(), owner.nodeId(),
                        lineage, contract, CapabilityLifecycleState.ACCEPTED, null, CAPABILITY_CREATED_AT_SEQUENCE).encode(), owner);
        store.append(UUID.randomUUID(), PredictionEventType.CAPABILITY_IMPLEMENTATION_PUBLISHED, owner.nodeId(),
                implementation(handle, lineage, 1, "abc0", "commitX", ""), owner);
        store.append(UUID.randomUUID(), PredictionEventType.CAPABILITY_VALIDATION_STARTED, requester.nodeId(),
                implementation(handle, lineage, 1, "abc0", "commitX", "/tmp/val-wt"), requester);
        CapabilityRequestProjection proj = store.capabilityRequestProjection();
        assertTrue(proj.findValidationContext(handle.value()).isPresent());
        store.append(UUID.randomUUID(), PredictionEventType.CAPABILITY_IMPLEMENTATION_VALIDATED, requester.nodeId(),
                implementation(handle, lineage, 1, "abc0", "commitX", ""), requester);
        assertEquals(CapabilityLifecycleState.VALIDATED, proj.findByHandle(handle.value()).orElseThrow().state());

        store.append(UUID.randomUUID(), PredictionEventType.CAPABILITY_IMPLEMENTATION_PUBLISHED, owner.nodeId(),
                implementation(handle, lineage, 2, "commitX", "commitY", ""), owner);

        assertEquals(CapabilityLifecycleState.IMPLEMENTATION_AVAILABLE, proj.findByHandle(handle.value()).orElseThrow().state());
        assertEquals(2, proj.findLatestImplementation(handle.value()).orElseThrow().revisionNumber());
        assertEquals("commitY", proj.findLatestImplementation(handle.value()).orElseThrow().commitSha());
        assertFalse(proj.findValidationContext(handle.value()).isPresent());

        CoordinationException sameCommit = assertThrows(CoordinationException.class, () -> store.append(UUID.randomUUID(),
                PredictionEventType.CAPABILITY_IMPLEMENTATION_PUBLISHED, owner.nodeId(),
                implementation(handle, lineage, 3, "commitX", "commitY", ""), owner));
        assertEquals("CAPABILITY_REQUEST_NOT_ACCEPTED", sameCommit.getMessage());
        assertEquals(2, proj.findLatestImplementation(handle.value()).orElseThrow().revisionNumber());
    }

    // endregion

    // region Helpers

    /**
     * Builds an implementation payload for a revision, base, commit and worktree.
     */
    private static byte[] implementation(CapabilityRequestHandle handle, UUID lineage, int revision, String base, String commit, String worktree) {
        return new ImplementationEventPayload(handle, lineage, revision, base, commit, List.of(MAIN_FILE), "revision", "", "", List.of(), worktree).encode();
    }

    // endregion
}
