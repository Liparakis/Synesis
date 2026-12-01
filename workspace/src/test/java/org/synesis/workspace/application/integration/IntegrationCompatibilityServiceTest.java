package org.synesis.workspace.application.integration;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.synesis.coordination.domain.collaboration.ResourceSelector;

/**
 * Tests deterministic pre-merge compatibility decisions.
 */
class IntegrationCompatibilityServiceTest {

    // region Constants

    /**
     * The identifier of the contract the snapshots refer to.
     */
    private static final UUID CONTRACT = UUID.randomUUID();

    // endregion

    // region Fields

    /**
     * The compatibility service under test.
     */
    private final IntegrationCompatibilityService service = new IntegrationCompatibilityService();

    // endregion

    // region Tests

    /**
     * A snapshot that covers its path, refers to a current contract and passes its tests is accepted.
     */
    @Test
    void compatibleIndependentSnapshotPasses() {
        var snapshot = new IntegrationCompatibilityService.SnapshotInput("snap-a", "head",
                List.of("src/a.py"), List.of(ResourceSelector.pathExact("src/a.py")),
                List.of(new IntegrationCompatibilityService.ContractReference(CONTRACT, 1)), List.of());
        var result = service.check(
                new IntegrationCompatibilityService.CheckRequest("head", List.of(snapshot),
                        List.of(new IntegrationCompatibilityService.CurrentContract(CONTRACT, 1, true)), true));
        assertTrue(result.accepted());
    }

    /**
     * A snapshot on an old base and two snapshots that touch the same path are blocked with the stale base and overlap
     * failures.
     */
    @Test
    void staleAndOverlappingSnapshotsBlockWithActions() {
        var first = new IntegrationCompatibilityService.SnapshotInput("snap-a",
                "old",
                List.of("src/task_tracker.py"),
                List.of(ResourceSelector.pathExact("src/task_tracker.py")),
                List.of(),
                List.of());
        var second = new IntegrationCompatibilityService.SnapshotInput("snap-b",
                "head",
                List.of("src/task_tracker.py"),
                List.of(ResourceSelector.pathExact("src/task_tracker.py")),
                List.of(),
                List.of());
        var result = service.check(new IntegrationCompatibilityService.CheckRequest("head",
                List.of(first, second),
                List.of(),
                true));
        assertFalse(result.accepted());
        assertTrue(result.failures()
                .contains(IntegrationCompatibilityService.FailureCode.STALE_BASE));
        assertTrue(result.failures()
                .contains(IntegrationCompatibilityService.FailureCode.OVERLAPPING_SNAPSHOT));
    }

    /**
     * A path no claim covers, a stale contract, an out-of-band mutation and failing tests each block the check.
     */
    @Test
    void uncoveredDirectAndStaleContractChangesBlock() {
        var snapshot = new IntegrationCompatibilityService.SnapshotInput("snap-a", "head",
                List.of("src/api.py"), List.of(),
                List.of(new IntegrationCompatibilityService.ContractReference(CONTRACT, 1)),
                List.of("src/api.py"));
        var result = service.check(
                new IntegrationCompatibilityService.CheckRequest("head", List.of(snapshot),
                        List.of(new IntegrationCompatibilityService.CurrentContract(CONTRACT, 2, true)),
                        false));
        assertFalse(result.accepted());
        assertTrue(result.failures()
                .contains(IntegrationCompatibilityService.FailureCode.UNCOVERED_PATH));
        assertTrue(result.failures()
                .contains(IntegrationCompatibilityService.FailureCode.STALE_CONTRACT));
        assertTrue(result.failures()
                .contains(IntegrationCompatibilityService.FailureCode.OUT_OF_BAND_MUTATION));
        assertTrue(result.failures()
                .contains(IntegrationCompatibilityService.FailureCode.TESTS_FAILED));
    }

    // endregion
}
