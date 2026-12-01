package org.synesis.workspace.migration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.infrastructure.digest.Sha256;

/**
 * Verifies that a migration lock left by a crashed holder is reclaimed only when the holder is provably gone.
 */
final class ProjectMigrationLockProposalFixTest {

    // region Tests

    /**
     * A lock naming a process that has exited no longer blocks a migration.
     *
     * @param project temporary project root
     * @throws Exception when the test setup fails
     */
    @Test
    void lockOfAnExitedProcessIsReclaimed(@TempDir Path project) throws Exception {
        var exited = new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(), "-version").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        var started = exited.toHandle().info().startInstant().map(Instant::toEpochMilli).orElseThrow();
        exited.waitFor(30, TimeUnit.SECONDS);
        var fixture = prepare(project);
        Files.writeString(fixture.lock(), "project=x\nphase=LOCKED\npid=" + exited.pid() + "\nprocessStartTime=" + started + "\nnonce=old\n");

        assertEquals(ProjectMigrationService.Outcome.UP_TO_DATE, fixture.service().execute(fixture.plan()).outcome());
        assertFalse(Files.exists(fixture.lock()));
    }

    /**
     * A lock naming a live process keeps blocking a migration.
     *
     * @param project temporary project root
     * @throws Exception when the test setup fails
     */
    @Test
    void lockOfALiveProcessStaysHeld(@TempDir Path project) throws Exception {
        var fixture = prepare(project);
        var self = ProcessHandle.current();
        var started = self.info().startInstant().map(Instant::toEpochMilli).orElseThrow();
        Files.writeString(fixture.lock(), "pid=" + self.pid() + "\nprocessStartTime=" + started + "\nnonce=other\n");

        assertEquals("migration_lock_held", fixture.service().execute(fixture.plan()).reason());
    }

    /**
     * A lock without a holder, as written before holders were recorded, keeps blocking a migration.
     *
     * @param project temporary project root
     * @throws Exception when the test setup fails
     */
    @Test
    void lockWithoutAHolderStaysHeld(@TempDir Path project) throws Exception {
        var fixture = prepare(project);
        Files.writeString(fixture.lock(), "project=x\nphase=LOCKED\n");

        assertEquals("migration_lock_held", fixture.service().execute(fixture.plan()).reason());
    }

    // endregion

    // region Fixture

    /**
     * Initializes a project and prepares its migration plan.
     *
     * @param project the project root
     * @return the service, its plan and the path of the project's lock file
     * @throws Exception when initialization or planning fails
     */
    private static Fixture prepare(Path project) throws Exception {
        new ProjectApplicationService().init(project);
        var admin = project.resolve("admin");
        var service = new ProjectMigrationService(admin);
        var plan = service.prepare(project);
        var lock = admin.resolve("migration-locks").resolve(Sha256.hex(plan.projectRoot().toAbsolutePath().normalize().toString()) + ".lock");
        Files.createDirectories(lock.getParent());
        return new Fixture(service, plan, lock);
    }

    /**
     * A prepared migration and the lock file that guards it.
     *
     * @param service the migration service
     * @param plan    the prepared plan
     * @param lock    the project's lock file
     */
    private record Fixture(ProjectMigrationService service, ProjectMigrationService.Plan plan, Path lock) {
    }

    // endregion
}
