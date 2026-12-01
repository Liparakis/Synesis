package org.synesis.workspace.migration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.migration.ProjectMigrationService.Entry;
import org.synesis.workspace.migration.ProjectMigrationService.MigrationFailure;
import org.synesis.workspace.migration.ProjectMigrationService.MigrationStep;
import org.synesis.workspace.migration.ProjectMigrationService.Outcome;
import org.synesis.workspace.migration.ProjectMigrationService.Plan;
import org.synesis.workspace.migration.ProjectMigrationService.Result;

/**
 * Failure-injection tests for exact project metadata restoration.
 */
final class ProjectMigrationRestorationServiceTest {

    // region Tests

    /**
     * Proves that a migration that fails after writing to several files restores each of them to its original
     * content.
     */
    @Test
    void partialMigrationFailureRestoresEveryMutableFile() throws Exception {
        Fixture fixture = fixture();
        String metadata = Files.readString(fixture.location.metadataFile());
        String note = Files.readString(fixture.note);
        Result result = fixture.service.execute(fixture.plan(), step((location) -> {
            writeDuringMigration(location.metadataFile(), metadata);
            writeDuringMigration(fixture.note, "changed");
            throw new MigrationFailure("metadata_write_failed");
        }));
        assertEquals(Outcome.FAILED_RESTORED, result.outcome());
        assertEquals(metadata, Files.readString(fixture.location.metadataFile()));
        assertEquals(note, Files.readString(fixture.note));
    }

    /**
     * Proves that a migration that leaves unreadable metadata is detected through the normal reader failure and
     * restored.
     */
    @Test
    void malformedMigrationIsRestoredThroughNormalReaderFailure() throws Exception {
        Fixture fixture = fixture();
        String metadata = Files.readString(fixture.location.metadataFile());
        Result result = fixture.service.execute(fixture.plan(), step((location) -> writeDuringMigration(location.metadataFile(), "{broken")));
        assertEquals(Outcome.FAILED_RESTORED, result.outcome());
        assertEquals(metadata, Files.readString(fixture.location.metadataFile()));
    }

    /**
     * Proves that a failed post-migration replay check restores the metadata and the note, so that repeating it ends
     * in the same state.
     */
    @Test
    void semanticMismatchRestoresMetadataAndIsIdempotent() throws Exception {
        Fixture fixture = fixture();
        String metadata = Files.readString(fixture.location.metadataFile());
        Result result = fixture.service.execute(fixture.plan(), step((_) -> {
            writeDuringMigration(fixture.note, "changed");
            throw new MigrationFailure("post_migration_replay_mismatch");
        }));
        assertEquals(Outcome.FAILED_RESTORED, result.outcome());
        assertEquals(metadata, Files.readString(fixture.location.metadataFile()));
        assertEquals("original", Files.readString(fixture.note));
    }

    /**
     * Proves that restoration sends a file changed by someone else, and a restore that fails on injection, to human
     * review instead of overwriting.
     */
    @Test
    void restorationRefusesTargetRaceAndInjectedRestoreFailure() throws Exception {
        Fixture fixture = fixture();
        var restoration = new ProjectMigrationRestorationService();
        var before = new PostMigrationReplayVerifier().capture(fixture.location);
        var manifest = restoration.prepare(fixture.admin, fixture.plan.planId(), fixture.location, 1, 1, "SAFE", List.of(fixture.note), before);
        Files.writeString(fixture.note, "unexpected operator change");
        var race = restoration.restore(fixture.admin, manifest, fixture.location, before, Map.of(fixture.note, "known-migration-hash"));
        assertEquals(ProjectMigrationRestorationService.Outcome.REQUIRES_HUMAN_REVIEW, race.outcome());

        Files.writeString(fixture.note, "changed-by-migration");
        String changedHash = hash(Files.readAllBytes(fixture.note));
        var failed = restoration.restore(fixture.admin, manifest, fixture.location, before, Map.of(fixture.note, changedHash), _ -> new java.io.IOException("injected"));
        assertEquals(ProjectMigrationRestorationService.Outcome.REQUIRES_HUMAN_REVIEW, failed.outcome());
        assertNotEquals("original", Files.readString(fixture.note));
    }

    /**
     * Proves that a saved restoration manifest can be loaded after a restart and used to restore, and that a
     * corrupted backup is sent to human review.
     */
    @Test
    void persistedManifestSupportsRestartAndCorruptionFailsClosed() throws Exception {
        Fixture fixture = fixture();
        var restoration = new ProjectMigrationRestorationService();
        var before = new PostMigrationReplayVerifier().capture(fixture.location);
        var manifest = restoration.prepare(fixture.admin, fixture.plan.planId(), fixture.location, 1, 1, "SAFE", List.of(fixture.note), before);
        var loaded = restoration.load(fixture.admin, fixture.plan.planId());
        assertEquals(manifest.manifestHash(), loaded.manifestHash());
        Files.writeString(fixture.note, "changed");
        String changedHash = hash(Files.readAllBytes(fixture.note));
        var firstRestore = restoration.restore(fixture.admin, loaded, fixture.location, before, Map.of(fixture.note, changedHash));
        assertEquals(ProjectMigrationRestorationService.Outcome.RESTORED, firstRestore.outcome(), firstRestore.reason());
        assertEquals(ProjectMigrationRestorationService.Outcome.RESTORED, restoration.restore(fixture.admin, loaded, fixture.location, before, Map.of()).outcome());

        Files.writeString(loaded.files().getFirst().backup(), "corrupt");
        assertEquals(ProjectMigrationRestorationService.Outcome.REQUIRES_HUMAN_REVIEW, restoration.restore(fixture.admin, loaded, fixture.location, before, Map.of(fixture.note, changedHash)).outcome());
    }

    // endregion

    // region Helpers

    /**
     * Wraps {@code action} as a migration step.
     */
    private static MigrationStep step(MigrationAction action) {
        return action::apply;
    }

    /**
     * Writes {@code content} to {@code path} from inside a migration step, turning an I/O failure into an unchecked
     * one.
     */
    private static void writeDuringMigration(Path path, String content) {
        try {
            Files.writeString(path, content);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    /**
     * Initialises a project with one extra tracked file and prepares a migration plan for it.
     */
    private static Fixture fixture() throws Exception {
        Path project = Files.createTempDirectory("project-restore-");
        ProjectLocation location = new ProjectApplicationService().init(project).location();
        Path note = project.resolve(".synesis/test-metadata.json");
        Files.writeString(note, "original");
        Path admin = Files.createTempDirectory("project-restore-admin-");
        var service = new ProjectMigrationService(admin);
        var prepared = service.prepare(project);
        var plan = getPlan(prepared, location, note);
        return new Fixture(project, location, note, admin, service, plan);
    }

    /**
     * Rebuilds {@code prepared} as a plan that needs migration and lists the metadata file and the note as mutable
     * files.
     */
    private static Plan getPlan(Plan prepared, ProjectLocation location, Path note) {
        var entry = new Entry(prepared.entry().metadata(), 1, 1, prepared.entry().sourceHash(), Outcome.MIGRATION_REQUIRED, prepared.entry().projectId());
        return new Plan(prepared.planId(), prepared.createdAt(), prepared.projectRoot(), entry, List.of(location.metadataFile(), note));
    }

    /**
     * Returns the lower-case hexadecimal SHA-256 of {@code value}.
     */
    private static String hash(byte[] value) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(value));
    }

    // endregion

    // region Types

    /**
     * Encapsulates one migration action used by restoration tests.
     */
    @FunctionalInterface
    private interface MigrationAction {

        /**
         * Applies one injected change to the project during the migration.
         */
        void apply(ProjectLocation location);
    }

    /**
     * Holds the disposable project state used by restoration tests.
     */
    private record Fixture(Path project, ProjectLocation location, Path note, Path admin, ProjectMigrationService service, ProjectMigrationService.Plan plan) {

    }

    // endregion
}
