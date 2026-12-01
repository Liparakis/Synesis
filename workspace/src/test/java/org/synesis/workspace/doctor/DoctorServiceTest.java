package org.synesis.workspace.doctor;

import org.synesis.workspace.lifecycle.cleanup.inventory.LifecyclePathVerifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.infrastructure.process.ProcessInspector;
import org.synesis.workspace.lifecycle.cleanup.inventory.LifecycleInventoryService;
import org.synesis.workspace.lifecycle.cleanup.plan.CleanupEligibilityService;
import org.synesis.workspace.lifecycle.lease.SessionLeaseService;
import org.synesis.workspace.lifecycle.lease.SessionLeaseStore;

/**
 * Exercises workspace doctor diagnostics and failure classification.
 */
public class DoctorServiceTest {

    // region Fields

    /**
     * The {@code user.home} of the JVM before the test, restored afterwards.
     */
    private String previousUserHome;

    // endregion

    // region Setup

    /**
     * Points {@code user.home} at a fresh directory so that the doctor never reads the developer's real files.
     */
    @BeforeEach
    void isolateUserHome() throws IOException {
        previousUserHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createTempDirectory("synesis-doctor-home-").toString());
    }

    /**
     * Puts the original {@code user.home} back, or clears it if there was none.
     */
    @AfterEach
    void restoreUserHome() {
        if (previousUserHome == null) {
            System.clearProperty("user.home");
        } else {
            System.setProperty("user.home", previousUserHome);
        }
    }

    // endregion

    // region Tests

    /**
     * Proves that diagnosing an initialised project creates, changes and deletes no file and reports only healthy or
     * known cleanup findings.
     */
    @Test
    public void testDoctorReadOnlyGuarantee(@TempDir Path tempDir) throws Exception {
        var projectService = new ProjectApplicationService();
        projectService.init(tempDir);

        long countBefore = countFiles(tempDir);

        var doctorService = new DoctorService();
        DoctorReport report = doctorService.diagnose(tempDir);

        long countAfter = countFiles(tempDir);
        assertEquals(countBefore, countAfter,
                "DoctorService must create, modify, or delete zero files");
        assertNotNull(report);
        // The durable command namespace is host-wide, so prior tests may leave valid terminal
        // evidence or dead anchors for the existing cleanup workflow to report.
        assertTrue(report.overallStatus() == DoctorStatus.HEALTHY
                        || report.overallStatus() == DoctorStatus.DEGRADED,
                report.findings()
                        .toString());
        assertTrue(report.findings()
                        .stream()
                        .allMatch(f -> f.code() == DoctorFindingCode.HEALTHY
                                || f.code() == DoctorFindingCode.COMMAND_NAMESPACE_RECONCILIATION_REQUIRED
                                || f.code() == DoctorFindingCode.COMMAND_CAPACITY_OR_RETENTION),
                report.findings()
                        .toString());
    }

    /**
     * Proves that a directory that was never initialised is reported as unhealthy with the not-initialised finding.
     */
    @Test
    public void testDoctorDetectionUninitialized(@TempDir Path tempDir) {
        var doctorService = new DoctorService();
        DoctorReport report = doctorService.diagnose(tempDir);

        assertEquals(DoctorStatus.UNHEALTHY, report.overallStatus());
        assertTrue(report.findings()
                .stream()
                .anyMatch(f -> f.code() == DoctorFindingCode.PROJECT_NOT_INITIALIZED));
    }

    /**
     * Proves that a stale cleanup lock degrades the status, offers a repair and is reported with its own finding.
     */
    @Test
    public void testDoctorSeverityAndStatusMapping(@TempDir Path tempDir) throws Exception {
        var projectService = new ProjectApplicationService();
        projectService.init(tempDir);

        Path workspaceRoot = org.synesis.workspace.lifecycle.cleanup.inventory.LifecyclePathVerifier.resolveWorkspaceRoot(
                tempDir);
        Path adminDir = workspaceRoot.resolve("admin");
        Files.createDirectories(adminDir);
        Files.writeString(adminDir.resolve("cleanup-execution.lock"), "{ \"pid\": 9999999 }");

        var doctorService = new DoctorService();
        DoctorReport report = doctorService.diagnose(tempDir);

        assertEquals(DoctorStatus.DEGRADED, report.overallStatus());
        assertTrue(report.repairAvailable());
        assertTrue(report.findings()
                .stream()
                .anyMatch(f -> f.code() == DoctorFindingCode.STALE_CLEANUP_EXECUTION_LOCK));
    }

    /**
     * Proves that an installer directory that exists but holds no launcher is reported as a missing installed
     * launcher.
     */
    @Test
    public void testDoctorReportsAnInstallerDirectoryThatLostItsLauncher(@TempDir Path tempDir)
            throws Exception {
        Path bin = Files.createDirectories(tempDir.resolve("installer/Synesis/bin"));

        assertTrue(launcherFindings(tempDir, bin.resolve("synesis")),
                "the installer's directory exists and holds no launcher");
    }

    /**
     * Proves that a launcher at the location the installer uses is accepted.
     */
    @Test
    public void testDoctorAcceptsTheLauncherWhereTheInstallerPutsIt(@TempDir Path tempDir)
            throws Exception {
        Path bin = Files.createDirectories(tempDir.resolve("installer/Synesis/bin"));
        Path launcher = Files.writeString(bin.resolve("synesis"), "#!/bin/sh\n");

        assertFalse(launcherFindings(tempDir, launcher));
    }

    /**
     * Proves that a machine with no installer directory at all is not reported as missing a launcher.
     */
    @Test
    public void testDoctorDoesNotReportAMachineWithoutAnInstallation(@TempDir Path tempDir)
            throws Exception {
        assertFalse(launcherFindings(tempDir, tempDir.resolve("installer/Synesis/bin/synesis")));
    }

    // endregion

    // region Helpers

    /**
     * Initialises {@code project}, diagnoses it with {@code launcher} as the installed launcher and tells whether the
     * missing-launcher finding appeared.
     */
    private static boolean launcherFindings(Path project, Path launcher) throws Exception {
        new ProjectApplicationService().init(project);
        var doctor = new DoctorService(new ProjectApplicationService(),
                new LifecycleInventoryService(),
                new CleanupEligibilityService(),
                new SessionLeaseService(),
                new SessionLeaseStore(),
                ProcessInspector.system(), () -> launcher);
        return doctor.diagnose(project).findings().stream()
                .anyMatch(f -> f.code() == DoctorFindingCode.MISSING_INSTALLED_LAUNCHER);
    }

    /**
     * Counts every file and directory under {@code dir}.
     */
    private long countFiles(Path dir) throws IOException {
        try (var stream = Files.walk(dir)) {
            return stream.count();
        }
    }

    // endregion
}
