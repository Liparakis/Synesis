package org.synesis.workspace.doctor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.coordination.domain.policy.PolicyEntries.PolicyName;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.project.ProjectPolicyService;
import org.synesis.workspace.application.project.execution.sandbox.Sandbox;
import org.synesis.workspace.application.project.execution.sandbox.SandboxAvailability;
import org.synesis.workspace.application.project.execution.sandbox.SandboxPolicy;
import org.synesis.workspace.application.project.execution.sandbox.WrappedCommand;
import org.synesis.workspace.infrastructure.process.ProcessInspector;
import org.synesis.workspace.lifecycle.cleanup.inventory.LifecycleInventoryService;
import org.synesis.workspace.lifecycle.cleanup.plan.CleanupEligibilityService;
import org.synesis.workspace.lifecycle.lease.SessionLeaseService;
import org.synesis.workspace.lifecycle.lease.SessionLeaseStore;

/**
 * What doctor says about the sandbox and the unsandboxed-commands decision (ADR-0104, Part C): a missing or leaking
 * sandbox is a warning that carries the sandbox's own reason and fix, and a signed allowance is a warning that names
 * its revision. A working sandbox adds nothing.
 */
class DoctorSandboxTest {

    // region Fields

    /**
     * The directory that holds the fake user home and the project of each test.
     */
    @TempDir
    Path temp;

    /**
     * The {@code user.home} of the JVM before the test, restored afterwards.
     */
    private String previousUserHome;

    // endregion

    // region Setup

    /**
     * Points {@code user.home} at an empty directory so that the doctor never reads the developer's real policy or
     * keys.
     */
    @BeforeEach
    void isolateUserHome() throws Exception {
        previousUserHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(temp.resolve("home")).toString());
    }

    /**
     * Puts the original {@code user.home} back.
     */
    @AfterEach
    void restoreUserHome() {
        System.setProperty("user.home", previousUserHome);
    }

    // endregion

    // region Tests

    /**
     * Proves that an unavailable sandbox is a warning in the environment group that carries the sandbox's own fix and
     * reason and degrades the overall status.
     */
    @Test
    void aSandboxThatIsNotAvailableIsAWarningWithItsOwnReasonAndFix() throws Exception {
        DoctorReport report = diagnose(project(), SandboxAvailability.unavailable("no bwrap", "install bubblewrap"));

        DoctorFinding finding = find(report, DoctorFindingCode.SANDBOX_UNAVAILABLE).orElseThrow();
        assertEquals(DoctorSeverity.WARNING, finding.severity());
        assertEquals(DoctorGroup.ENVIRONMENT, finding.group());
        assertEquals("install bubblewrap", finding.fix());
        assertEquals(Map.of("sandbox", "stand-in", "reason", "no bwrap"), finding.details());
        assertEquals(DoctorStatus.DEGRADED, report.overallStatus());
    }

    /**
     * Proves that a ready sandbox adds neither a sandbox finding nor an unsandboxed-commands finding.
     */
    @Test
    void aWorkingSandboxAddsNoFinding() throws Exception {
        DoctorReport report = diagnose(project(), SandboxAvailability.ready());

        assertTrue(find(report, DoctorFindingCode.SANDBOX_UNAVAILABLE).isEmpty());
        assertTrue(find(report, DoctorFindingCode.UNSANDBOXED_COMMANDS_ALLOWED).isEmpty());
    }

    /**
     * Proves that a signed allow decision for unsandboxed commands yields a warning that names its revision and the
     * way to deny it, and that a later deny decision removes the warning.
     */
    @Test
    void aSignedAllowanceIsAWarningAndADenyClearsIt() throws Exception {
        Path root = project();
        var location = new ProjectApplicationService().locate(root);
        ProjectPolicyService.decide(location, newKey -> "a passphrase for tests".toCharArray(), Map.of(PolicyName.SANDBOX_UNSANDBOXED, "ALLOW"), Optional.empty());

        DoctorFinding allowed = find(diagnose(root, SandboxAvailability.ready()), DoctorFindingCode.UNSANDBOXED_COMMANDS_ALLOWED).orElseThrow();

        assertEquals(DoctorSeverity.WARNING, allowed.severity());
        assertTrue(allowed.details().containsKey("revision"), allowed.details().toString());
        assertTrue(allowed.fix().contains("deny-unsandboxed"), allowed.fix());

        ProjectPolicyService.decide(new ProjectApplicationService().locate(root), newKey -> "a passphrase for tests".toCharArray(), Map.of(PolicyName.SANDBOX_UNSANDBOXED, "DENY"), Optional.empty());
        assertTrue(find(diagnose(root, SandboxAvailability.ready()), DoctorFindingCode.UNSANDBOXED_COMMANDS_ALLOWED).isEmpty());
    }

    // endregion

    // region Helpers

    /**
     * Builds a sandbox stand-in that reports {@code availability} and refuses to wrap any command.
     */
    private static Sandbox sandbox(SandboxAvailability availability) {
        return new Sandbox() {
            @Override
            public String name() {
                return "stand-in";
            }

            @Override
            public SandboxAvailability probe() {
                return availability;
            }

            @Override
            public WrappedCommand wrap(SandboxPolicy policy, List<String> argv, Map<String, String> environment) {
                throw new UnsupportedOperationException();
            }
        };
    }

    /**
     * Runs the doctor on {@code root} with the stand-in sandbox and fixed answers for every other probe.
     */
    private DoctorReport diagnose(Path root, SandboxAvailability availability) {
        return new DoctorService(new ProjectApplicationService(), new LifecycleInventoryService(), new CleanupEligibilityService(), new SessionLeaseService(), new SessionLeaseStore(),
                ProcessInspector.system(), () -> temp.resolve("no-installer/Synesis/bin/synesis"), () -> true, name -> true, NetworkProbe.UNKNOWN, () -> sandbox(availability)).diagnose(root);
    }

    /**
     * Creates and initialises a Synesis project under the test directory.
     */
    private Path project() throws Exception {
        Path root = Files.createDirectories(temp.resolve("project"));
        new ProjectApplicationService().init(root);
        return root;
    }

    /**
     * Finds the first finding with {@code code} in {@code report}.
     */
    private static Optional<DoctorFinding> find(DoctorReport report, DoctorFindingCode code) {
        return report.findings().stream().filter(finding -> finding.code() == code).findFirst();
    }

    // endregion
}
