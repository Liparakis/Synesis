package org.synesis.coordination.persistence;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.application.ContinuationResult;
import org.synesis.coordination.application.WorkIntentService;
import org.synesis.coordination.domain.collaboration.CollaborationCodec;
import org.synesis.coordination.domain.collaboration.LaneContinuation;
import org.synesis.coordination.domain.collaboration.Participant;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.link.identity.NodeIdentity;

/**
 * Exercises every durable prefix of a recovery continuation append.
 */
final class RecoveryContinuationCrashSafetyTest {

    // region Constants

    /**
     * The status of a continuation that was committed.
     */
    private static final String COMMITTED = "COMMITTED";

    // endregion

    // region Tests

    /**
     * A crash before the durable move leaves the source recoverable with no successor and no temporary file, and a retry
     * commits once.
     */
    @Test
    void crashBeforeDurableMoveLeavesSourceEligibleAndRetryCommitsOnce(@TempDir Path temp) throws Exception {
        Scenario scenario = prepare(temp.resolve("before-move"));
        installFailure(PredictionEventStore.AppendBoundary.BEFORE_DURABLE_MOVE);
        try {
            assertThrows(IOException.class, () -> continueLane(scenario));
        } finally {
            PredictionEventStore.clearTestFaultInjector();
        }

        var restarted = new PredictionEventStore(scenario.root(), scenario.project());
        assertNoSuccessor(restarted, scenario.owner());
        assertEquals(Participant.State.RECOVERY_HELD,
                restarted.collaborationProjection().participantState(scenario.owner().participant()).orElseThrow());
        assertEquals(0, continuationEvents(restarted));
        assertNoTemporaryFiles(scenario.root());

        ContinuationResult result = assertDoesNotThrow(() -> continueLane(scenario));
        assertEquals(COMMITTED, result.status());
        assertSingleSuccessor(new PredictionEventStore(scenario.root(), scenario.project()), scenario);
    }

    /**
     * A crash after the durable move still replays one successor, a retry changes nothing and a competing continuation
     * reports already committed.
     */
    @Test
    void crashAfterDurableMoveReplaysOneSuccessorAndRetryIsIdempotent(@TempDir Path temp) throws Exception {
        Scenario scenario = prepare(temp.resolve("after-move"));
        installFailure(PredictionEventStore.AppendBoundary.AFTER_DURABLE_MOVE);
        try {
            assertThrows(IOException.class, () -> continueLane(scenario));
        } finally {
            PredictionEventStore.clearTestFaultInjector();
        }

        var restarted = new PredictionEventStore(scenario.root(), scenario.project());
        assertSingleSuccessor(restarted, scenario);
        assertEquals(1, continuationEvents(restarted));
        assertFalse(restarted.workGroupProjection().grantAvailable(scenario.continuation().grantId()));

        ContinuationResult retry = assertDoesNotThrow(() -> continueLane(scenario));
        assertEquals(COMMITTED, retry.status());
        assertEquals(1, continuationEvents(new PredictionEventStore(scenario.root(), scenario.project())));

        LaneContinuation competing = alternateContinuation(scenario);
        ContinuationResult losingRetry = new WorkIntentService(new PredictionEventStore(scenario.root(),
                scenario.project()), NodeIdentity.generate()).continueEligibleFromRecovery(competing);
        assertEquals("ALREADY_COMMITTED", losingRetry.status());
        assertEquals(scenario.continuation().targetIntent().intentId(), losingRetry.successorIntentId());
    }

    /**
     * A crash after the projection models a lost response, with one successor and a retry that commits without a second
     * event.
     */
    @Test
    void crashAfterProjectionModelsLostResponseWithoutDuplicateAuthority(@TempDir Path temp) throws Exception {
        Scenario scenario = prepare(temp.resolve("after-projection"));
        installFailure(PredictionEventStore.AppendBoundary.AFTER_PROJECTION);
        try {
            assertThrows(IOException.class, () -> continueLane(scenario));
        } finally {
            PredictionEventStore.clearTestFaultInjector();
        }

        var restarted = new PredictionEventStore(scenario.root(), scenario.project());
        assertSingleSuccessor(restarted, scenario);
        assertEquals(1, continuationEvents(restarted));
        ContinuationResult retry = new WorkIntentService(restarted,
                NodeIdentity.generate()).continueEligibleFromRecovery(scenario.continuation());
        assertEquals(COMMITTED, retry.status());
        assertEquals(1, continuationEvents(new PredictionEventStore(scenario.root(), scenario.project())));
    }

    /**
     * A child process halted at each durable boundary leaves either no successor, before the move, or exactly one, and a
     * continuation then commits once.
     */
    @Test
    @Timeout(120)
    void abruptProcessLossAtDurableBoundariesReplaysOneOwnershipOutcome(@TempDir Path temp) throws Exception {
        for (PredictionEventStore.AppendBoundary boundary : List.of(PredictionEventStore.AppendBoundary.BEFORE_DURABLE_MOVE,
                PredictionEventStore.AppendBoundary.AFTER_DURABLE_MOVE,
                PredictionEventStore.AppendBoundary.AFTER_PROJECTION)) {
            Scenario scenario = prepare(temp.resolve(boundary.name()));
            String continuation = Base64.getEncoder()
                    .encodeToString(CollaborationCodec.encodeContinuation(scenario.continuation()));
            Process process = new ProcessBuilder(javaExecutable(),
                    "-cp",
                    System.getProperty("java.class.path"),
                    CrashWorker.class.getName(),
                    scenario.root().toString(),
                    scenario.project().toString(),
                    continuation,
                    boundary.name()).redirectErrorStream(true).start();
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "crash worker timed out at " + boundary);
            var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(86, process.exitValue(), output);

            var restarted = new PredictionEventStore(scenario.root(), scenario.project());
            if (boundary == PredictionEventStore.AppendBoundary.BEFORE_DURABLE_MOVE) {
                assertNoSuccessor(restarted, scenario.owner());
                assertEquals(Participant.State.RECOVERY_HELD,
                        restarted.collaborationProjection().participantState(scenario.owner().participant())
                                .orElseThrow());
                assertEquals(0, continuationEvents(restarted));
                assertAbandonedTemporaryFilesAreRemoved(scenario);
                assertEquals(COMMITTED, continueLane(scenario).status());
            } else {
                assertSingleSuccessor(restarted, scenario);
                assertEquals(1, continuationEvents(restarted));
                assertEquals(COMMITTED, continueLane(scenario).status());
            }
            assertSingleSuccessor(new PredictionEventStore(scenario.root(), scenario.project()), scenario);
            assertEquals(1, continuationEvents(new PredictionEventStore(scenario.root(), scenario.project())));
        }
    }

    // endregion

    // region Helpers

    /**
     * Makes the next append fail with a simulated process loss when it reaches a boundary.
     */
    private static void installFailure(PredictionEventStore.AppendBoundary boundary) {
        PredictionEventStore.setTestFaultInjector(reached -> {
            if (reached == boundary) {
                throw new IOException("SIMULATED_PROCESS_LOSS_" + boundary.name());
            }
        });
    }

    /**
     * Continues the lane from its recovery with a fresh store and node identity.
     */
    private static ContinuationResult continueLane(Scenario scenario) throws Exception {
        return new WorkIntentService(new PredictionEventStore(scenario.root(), scenario.project()),
                NodeIdentity.generate()).continueEligibleFromRecovery(scenario.continuation());
    }

    /**
     * Builds a project with an owner lane that is suspended with a held recovery, and the continuation that would take
     * it over.
     */
    private static Scenario prepare(Path root) throws Exception {
        var project = UUID.randomUUID();
        var identity = NodeIdentity.generate();
        var store = new PredictionEventStore(root, project);
        var service = new WorkIntentService(store, identity);
        var owner = new WorkIntent(UUID.randomUUID(),
                project,
                "agt-source",
                "codex",
                UUID.randomUUID(),
                "Implement the task tracker",
                "All focused checks pass",
                "base",
                List.of(ResourceSelector.pathSubtree("src")),
                1,
                WorkIntent.Status.ANNOUNCED);
        assertTrue(service.announce(owner).acquired());
        service.suspend(owner.participant());
        String reference = root.resolve("recovery").toAbsolutePath() + "#hash";
        service.holdRecovery(owner.participant(), reference);
        var targetIntentId = UUID.nameUUIDFromBytes(("target:" + owner.intentId()).getBytes(StandardCharsets.UTF_8));
        var grantId = UUID.nameUUIDFromBytes(("grant:" + owner.intentId()).getBytes(StandardCharsets.UTF_8));
        var target = new WorkIntent(targetIntentId,
                project,
                "agt-successor",
                "codex",
                owner.taskId(),
                owner.goal(),
                owner.acceptance(),
                owner.baseCommit(),
                owner.selectors(),
                owner.version() + 1,
                owner.workGroupId(),
                owner.authorityLineageId(),
                WorkIntent.Status.ANNOUNCED,
                owner.role(),
                owner.reviewTargetSelectors(),
                owner.knownDependencies());
        var continuation = new LaneContinuation(grantId,
                owner.intentId(),
                target,
                owner.participant(),
                target.participant(),
                owner.version(),
                reference);
        return new Scenario(root, project, owner, continuation);
    }

    /**
     * Builds a competing continuation of the same lane by another successor.
     */
    private static LaneContinuation alternateContinuation(Scenario scenario) {
        WorkIntent source = scenario.owner();
        WorkIntent original = scenario.continuation().targetIntent();
        var participant = "agt-other-successor";
        var targetIntentId = UUID.nameUUIDFromBytes(("alternate-target:"
                + source.intentId()).getBytes(StandardCharsets.UTF_8));
        var target = new WorkIntent(targetIntentId,
                source.projectId(),
                participant,
                original.provider(),
                source.taskId(),
                source.goal(),
                source.acceptance(),
                source.baseCommit(),
                source.selectors(),
                source.version() + 1,
                source.workGroupId(),
                source.authorityLineageId(),
                WorkIntent.Status.ANNOUNCED,
                source.role(),
                source.reviewTargetSelectors(),
                source.knownDependencies());
        var grantId = UUID.nameUUIDFromBytes(("alternate-grant:"
                + source.intentId()).getBytes(StandardCharsets.UTF_8));
        return new LaneContinuation(grantId,
                source.intentId(),
                target,
                source.participant(),
                participant,
                source.version(),
                scenario.continuation().snapshotReference());
    }

    /**
     * Asserts that the owner lane has no successor and is still active.
     */
    private static void assertNoSuccessor(PredictionEventStore store, WorkIntent owner) {
        assertTrue(store.collaborationProjection().successorIntent(owner.intentId()).isEmpty());
        assertTrue(store.collaborationProjection().activeIntents().stream()
                .anyMatch(intent -> intent.intentId().equals(owner.intentId())));
    }

    /**
     * Asserts that exactly one successor lane is active for the task and the owner is detached.
     */
    private static void assertSingleSuccessor(PredictionEventStore store, Scenario scenario) {
        assertEquals(scenario.continuation().targetIntent().intentId(),
                store.collaborationProjection().successorIntent(scenario.owner().intentId()).orElseThrow());
        assertEquals(1,
                store.collaborationProjection().activeIntents().stream()
                        .filter(intent -> intent.taskId().equals(scenario.owner().taskId())).count());
        assertEquals(Participant.State.DETACHED,
                store.collaborationProjection().participantState(scenario.owner().participant()).orElseThrow());
    }

    /**
     * Counts the continuation-accepted events in the store.
     */
    private static int continuationEvents(PredictionEventStore store) {
        return (int) store.events().stream()
                .filter(event -> event.type() == PredictionEventType.LANE_CONTINUATION_ACCEPTED).count();
    }

    /**
     * Asserts that no temporary event file remains.
     */
    private static void assertNoTemporaryFiles(Path root) throws IOException {
        Path events = root.resolve("events");
        try (var files = Files.list(events)) {
            assertTrue(files.noneMatch(path -> path.getFileName().toString().contains(".tmp-")));
        }
    }

    /**
     * The killed writer left its temporary file. A store that opens right away leaves it alone, since
     * a file that young may belong to a writer that is still appending; once it is old enough to be
     * abandoned the next open removes it.
     */
    private static void assertAbandonedTemporaryFilesAreRemoved(Scenario scenario) throws Exception {
        try (var files = Files.list(scenario.root().resolve("events"))) {
            for (Path leftover : files.filter(path -> path.getFileName().toString().contains(".tmp-")).toList()) {
                Files.setLastModifiedTime(leftover, FileTime.from(Instant.now().minus(Duration.ofMinutes(10))));
            }
        }
        new PredictionEventStore(scenario.root(), scenario.project());
        assertNoTemporaryFiles(scenario.root());
    }

    /**
     * Returns the path of the Java launcher of the running JVM.
     */
    private static String javaExecutable() {
        return Path.of(System.getProperty("java.home"),
                "bin",
                System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java").toString();
    }

    // endregion

    // region Types

    /**
     * Child JVM used to terminate the current process at a durable event boundary.
     */
    public static final class CrashWorker {

        /**
         * Not instantiable; the class is only a process entry point.
         */
        private CrashWorker() {
        }

        /**
         * Replays one encoded continuation in an isolated JVM.
         *
         * @param arguments event root, project ID, encoded continuation, and crash boundary
         * @throws Exception persistence or validation failure
         */
        static void main(String[] arguments) throws Exception {
            var root = Path.of(arguments[0]);
            var project = UUID.fromString(arguments[1]);
            LaneContinuation continuation = CollaborationCodec.decodeContinuation(Base64.getDecoder()
                    .decode(arguments[2]));
            String crashBoundary = arguments[3];
            PredictionEventStore.setTestFaultInjector(boundary -> {
                if (boundary.name().equals(crashBoundary)) {
                    Runtime.getRuntime().halt(86);
                }
            });
            new WorkIntentService(new PredictionEventStore(root, project),
                    NodeIdentity.generate()).continueEligibleFromRecovery(continuation);
            throw new IllegalStateException("CRASH_BOUNDARY_NOT_REACHED");
        }
    }

    /**
     * The project state a test starts from: the folder, the project, the owner lane and its continuation.
     */
    private record Scenario(Path root, UUID project, WorkIntent owner, LaneContinuation continuation) {}

    // endregion
}
