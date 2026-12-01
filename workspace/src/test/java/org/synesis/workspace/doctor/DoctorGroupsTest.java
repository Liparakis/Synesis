package org.synesis.workspace.doctor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.domain.operator.OperatorRequest;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.persistence.ReplicationSettings;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.infrastructure.process.ProcessInspector;
import org.synesis.workspace.lifecycle.cleanup.inventory.LifecycleInventoryService;
import org.synesis.workspace.lifecycle.cleanup.plan.CleanupEligibilityService;
import org.synesis.workspace.lifecycle.lease.SessionLeaseService;
import org.synesis.workspace.lifecycle.lease.SessionLeaseStore;

/**
 * The environment, network and work groups of {@code synesis doctor} (ADR-0103, decision 4): what each finds, how it is
 * marked, that each carries a fix, and how the report lays the groups out.
 */
class DoctorGroupsTest {

    // region Fields

    /**
     * The temporary directory that holds the fake home and the projects of a test.
     */
    @TempDir Path temp;

    /**
     * The {@code user.home} of the JVM before the test, restored afterwards.
     */
    private String previousUserHome;

    // endregion

    // region Setup

    /**
     * Points {@code user.home} at an empty directory so that the doctor never reads the developer's real files.
     */
    @BeforeEach
    void isolateUserHome() throws Exception {
        previousUserHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(temp.resolve("home")).toString());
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
     * Proves that a missing Git is a confirmed environment error with an install fix and makes the report unhealthy.
     */
    @Test
    void missingGitIsAConfirmedEnvironmentErrorWithAFix() throws Exception {
        DoctorReport report = doctor(() -> false, name -> true, NetworkProbe.UNKNOWN).diagnose(project("p"));

        DoctorFinding git = in(report, DoctorGroup.ENVIRONMENT).getFirst();
        assertEquals(DoctorFindingCode.GIT_MISSING, git.code());
        assertEquals("confirmed", git.confidence().mark());
        assertEquals(DoctorSeverity.ERROR, git.severity());
        assertTrue(git.fix().contains("git-scm.com"), git.fix());
        assertEquals(DoctorStatus.UNHEALTHY, report.overallStatus());
    }

    /**
     * Proves that a connected agent missing from the PATH is only suspected, while one whose provider files are stale
     * is confirmed, each with its details and fix.
     */
    @Test
    void aConnectedAgentThatIsNotOnThePathIsSuspectedAndOneWhoseFilesAreBrokenIsConfirmed() throws Exception {
        Path root = project("connected");
        Path metadata = root.resolve(".synesis/local/providers/codex.json");
        Files.createDirectories(metadata.getParent());
        Files.writeString(metadata, "{}");

        DoctorReport missing = doctor(() -> true, name -> false, NetworkProbe.UNKNOWN).diagnose(root);
        DoctorReport present = doctor(() -> true, name -> true, NetworkProbe.UNKNOWN).diagnose(root);

        DoctorFinding notOnPath = in(missing, DoctorGroup.ENVIRONMENT).stream().filter(f -> f.code() == DoctorFindingCode.AGENT_NOT_ON_PATH).findFirst().orElseThrow();
        assertEquals("suspected", notOnPath.confidence().mark());
        assertEquals(Map.of("provider", "codex"), notOnPath.details());
        assertTrue(notOnPath.fix().contains("codex"), notOnPath.fix());
        DoctorFinding stale = in(missing, DoctorGroup.ENVIRONMENT).stream().filter(f -> f.code() == DoctorFindingCode.PROVIDER_FILES_STALE).findFirst().orElseThrow();
        assertEquals("confirmed", stale.confidence().mark());
        assertTrue(stale.fix().contains("synesis doctor --fix"), stale.fix());
        List<DoctorFindingCode> found = in(present, DoctorGroup.ENVIRONMENT).stream().map(DoctorFinding::code).toList();
        assertTrue(found.contains(DoctorFindingCode.PROVIDER_FILES_STALE), found.toString());
        assertFalse(found.contains(DoctorFindingCode.AGENT_NOT_ON_PATH), found.toString());
        in(missing, DoctorGroup.ENVIRONMENT).forEach(DoctorGroupsTest::assertHasFix);
    }

    /**
     * Proves that a project with no connected agent has no environment findings whatever the PATH holds.
     */
    @Test
    void aProjectWithNoConnectedAgentHasNoAgentFindingsWhateverThePath() throws Exception {
        DoctorReport report = doctor(() -> true, name -> false, NetworkProbe.UNKNOWN).diagnose(project("alone"));

        assertEquals(List.of(), in(report, DoctorGroup.ENVIRONMENT));
    }

    /**
     * Proves that a shared project whose runtime is down and whose firewall rule is stale or missing gets network
     * findings in order, with the right marks and a fix each.
     */
    @Test
    void aSharedProjectWithoutARuntimeOrFirewallRuleIsReportedInTheNetworkGroup() throws Exception {
        Path root = project("shared");
        ReplicationSettings.leader(Set.of("member-node")).write(Files.createDirectories(root.resolve(".synesis/coordination")));
        var probe = new Probe();
        probe.running = Optional.of(false);
        probe.firewall = Optional.of(NetworkProbe.Firewall.STALE);

        DoctorReport report = doctor(() -> true, name -> true, probe).diagnose(root);

        assertTrue(report.shared());
        assertEquals(List.of(DoctorFindingCode.PROJECT_RUNTIME_NOT_RUNNING, DoctorFindingCode.LINK_FIREWALL_STALE), in(report, DoctorGroup.NETWORK).stream().map(DoctorFinding::code).toList());
        assertEquals("suspected", in(report, DoctorGroup.NETWORK).getFirst().confidence().mark());
        assertEquals("confirmed", in(report, DoctorGroup.NETWORK).get(1).confidence().mark());
        in(report, DoctorGroup.NETWORK).forEach(DoctorGroupsTest::assertHasFix);
        probe.firewall = Optional.of(NetworkProbe.Firewall.MISSING);
        assertEquals(DoctorFindingCode.LINK_FIREWALL_MISSING, in(doctor(() -> true, name -> true, probe).diagnose(root), DoctorGroup.NETWORK).get(1).code());
    }

    /**
     * Proves that an unshared project has no network findings and that a probe that cannot tell adds none either.
     */
    @Test
    void aProjectNotSharedHasNoNetworkFindingsAndAProbeThatCannotTellAddsNone() throws Exception {
        var probe = new Probe();
        probe.running = Optional.of(false);
        probe.firewall = Optional.of(NetworkProbe.Firewall.MISSING);
        Path alone = project("alone");
        Path shared = project("shared");
        ReplicationSettings.leader(Set.of("member-node")).write(Files.createDirectories(shared.resolve(".synesis/coordination")));

        DoctorReport notShared = doctor(() -> true, name -> true, probe).diagnose(alone);
        DoctorReport unknown = doctor(() -> true, name -> true, NetworkProbe.UNKNOWN).diagnose(shared);

        assertFalse(notShared.shared());
        assertEquals(List.of(), in(notShared, DoctorGroup.NETWORK));
        assertEquals(List.of(), in(unknown, DoctorGroup.NETWORK));
    }

    /**
     * Proves that an open operator request is advice in the work-group section, names the command to list it, and
     * leaves the status healthy.
     */
    @Test
    void anOpenOperatorRequestIsAdviceThatDoesNotChangeTheHealth() throws Exception {
        Path root = project("operator");
        ProjectLocation location = new ProjectApplicationService().locate(root);
        var asked = OperatorRequest.askedByLane("opr_lane000000000001", UUID.randomUUID().toString(), "Which license?", "participant agt_x");
        var identity = location.loadOrCreateIdentity();
        location.openCoordinationStore().append(UUID.randomUUID(), PredictionEventType.OPERATOR_REQUEST_RAISED, identity.nodeId(), asked.encodeRaised(), identity);

        DoctorReport report = doctor(() -> true, name -> true, NetworkProbe.UNKNOWN).diagnose(root);

        DoctorFinding advice = in(report, DoctorGroup.WORK_GROUPS).getFirst();
        assertEquals(DoctorFindingCode.OPERATOR_REQUESTS_OPEN, advice.code());
        assertEquals("advice", advice.confidence().mark());
        assertEquals(Map.of("open", "1"), advice.details());
        assertEquals("run 'synesis operator list'", advice.fix());
        assertEquals(DoctorStatus.HEALTHY, report.overallStatus());
    }

    /**
     * Proves that a project file that disagrees with the signed policy is flagged as ignored, while one that agrees
     * is not, and that the signed policy is the one used.
     */
    @Test
    void aProjectFileThatDisagreesWithTheSignedPolicyIsFlaggedAndTheSignedPolicyIsUsed() throws Exception {
        Path root = project("signed");
        ProjectLocation location = new ProjectApplicationService().locate(root);
        org.synesis.workspace.application.project.ProjectPolicyService.decide(location, newKey -> "a passphrase for tests".toCharArray(),
                Map.of(org.synesis.coordination.domain.policy.PolicyEntries.PolicyName.REVIEW, "MANDATORY"), Optional.empty());
        var head = "{\"schemaVersion\":2,\"projectId\":\"" + location.projectId() + "\",\"createdAt\":\"" + location.createdAt() + "\"";
        Files.writeString(location.metadataFile(), head + ",\"review\":{\"mandatory\":true}}");
        DoctorReport agrees = doctor(() -> true, name -> true, NetworkProbe.UNKNOWN).diagnose(root);
        assertEquals(List.of(), in(agrees, DoctorGroup.PROJECT).stream().filter(finding -> finding.code() == DoctorFindingCode.PROJECT_FILE_POLICY_IGNORED).toList());

        // The file says no review; the signed policy says mandatory, and is the one used.
        Files.writeString(location.metadataFile(), "{\"schemaVersion\":2,\"projectId\":\"" + location.projectId() + "\",\"createdAt\":\"" + location.createdAt() + "\"}");
        DoctorReport report = doctor(() -> true, name -> true, NetworkProbe.UNKNOWN).diagnose(root);

        DoctorFinding ignored = in(report, DoctorGroup.PROJECT).stream().filter(finding -> finding.code() == DoctorFindingCode.PROJECT_FILE_POLICY_IGNORED).findFirst().orElseThrow();
        assertTrue(ignored.details().get("detail").contains("the signed policy is used"));
        assertEquals(DoctorStatus.HEALTHY, report.overallStatus(), "an ignored edit is advice");
        assertTrue(new ProjectApplicationService().locate(root).review().mandatory());
    }

    /**
     * Proves that an older finding is placed in the project group, marked suspected when the evidence is strong but
     * not exact, and carries a fix.
     */
    @Test
    void findingsFromBeforeTheGroupsAreGroupedAndEveryOneHasAFix() throws Exception {
        Path root = project("old");
        Path admin = Files.createDirectories(org.synesis.workspace.lifecycle.cleanup.inventory.LifecyclePathVerifier.resolveWorkspaceRoot(root).resolve("admin"));
        Files.writeString(admin.resolve("cleanup-execution.lock"), "{ \"pid\": 9999999 }");

        DoctorReport report = doctor(() -> true, name -> true, NetworkProbe.UNKNOWN).diagnose(root);

        DoctorFinding lock = report.findings().stream().filter(f -> f.code() == DoctorFindingCode.STALE_CLEANUP_EXECUTION_LOCK).findFirst().orElseThrow();
        assertEquals(DoctorGroup.PROJECT, lock.group());
        assertEquals("suspected", lock.confidence().mark(), "strong but not exact evidence is suspected");
        report.findings().forEach(DoctorGroupsTest::assertHasFix);
    }

    /**
     * Proves that the default report prints a project finding with its status, code, message and fix, and that the
     * JSON report states the project status.
     */
    @Test
    void aProjectFindingIsPrintedWithItsReasonAndFixInTheDefaultReport() throws Exception {
        Path root = project("project-group");
        Path admin = Files.createDirectories(org.synesis.workspace.lifecycle.cleanup.inventory.LifecyclePathVerifier.resolveWorkspaceRoot(root).resolve("admin"));
        Files.writeString(admin.resolve("cleanup-execution.lock"), "{ \"pid\": 9999999 }");

        DoctorReport report = doctor(() -> true, name -> true, NetworkProbe.UNKNOWN).diagnose(root);
        List<String> lines = DoctorRenderer.renderConcise(report).lines().toList();

        assertTrue(lines.contains("PROJECT_STATUS=ATTENTION"), lines.toString());
        assertTrue(lines.contains("PROJECT_FINDING_1=stale_cleanup_lock"), lines.toString());
        assertTrue(lines.stream().anyMatch(line -> line.startsWith("PROJECT_FINDING_1_MESSAGE=") && line.length() > "PROJECT_FINDING_1_MESSAGE=".length()), lines.toString());
        assertTrue(lines.stream().anyMatch(line -> line.startsWith("PROJECT_FINDING_1_FIX=") && line.length() > "PROJECT_FINDING_1_FIX=".length()), lines.toString());
        assertTrue(DoctorRenderer.renderJson(report).contains("\"project\":\"ATTENTION\""));
    }

    /**
     * Proves that the concise report keeps the earlier lines and adds one section per group after the next-action
     * line.
     */
    @Test
    void theConciseReportKeepsEveryEarlierLineAndAddsOneSectionPerGroup() throws Exception {
        Path root = project("render");
        ReplicationSettings.leader(Set.of("member-node")).write(Files.createDirectories(root.resolve(".synesis/coordination")));
        var probe = new Probe();
        probe.running = Optional.of(false);

        DoctorReport report = doctor(() -> false, name -> true, probe).diagnose(root);
        String concise = DoctorRenderer.renderConcise(report);
        List<String> lines = concise.lines().toList();

        assertEquals("DOCTOR_RESULT=UNHEALTHY", lines.getFirst());
        assertTrue(lines.contains("MUTATIONS_PERFORMED=0"));
        assertTrue(lines.stream().anyMatch(line -> line.startsWith("NEXT_ACTION=")));
        assertTrue(lines.indexOf("ENVIRONMENT_STATUS=ATTENTION") > lines.indexOf(lines.stream().filter(line -> line.startsWith("NEXT_ACTION=")).findFirst().orElseThrow()), "the groups come after the earlier lines");
        assertTrue(lines.contains("ENVIRONMENT_FINDINGS=1"));
        assertTrue(lines.contains("ENVIRONMENT_FINDING_1=git_missing"));
        assertTrue(lines.contains("ENVIRONMENT_FINDING_1_MARK=confirmed"));
        assertTrue(lines.stream().anyMatch(line -> line.startsWith("ENVIRONMENT_FINDING_1_FIX=install Git")));
        assertTrue(lines.contains("NETWORK_STATUS=ATTENTION"));
        assertTrue(lines.contains("NETWORK_FINDING_1=project_runtime_not_running"));
        assertTrue(lines.contains("NETWORK_FINDING_1_MARK=suspected"));
        assertTrue(lines.contains("WORK_GROUPS_STATUS=OK"));
        assertTrue(lines.contains("WORK_GROUPS_FINDINGS=0"));
    }

    /**
     * Proves that the network group reports not applicable for an unshared project while the environment group is OK.
     */
    @Test
    void theNetworkGroupSaysItDoesNotApplyToAProjectThatIsNotShared() throws Exception {
        DoctorReport report = doctor(() -> true, name -> true, NetworkProbe.UNKNOWN).diagnose(project("solo"));

        List<String> lines = DoctorRenderer.renderConcise(report).lines().toList();

        assertTrue(lines.contains("NETWORK_STATUS=NOT_APPLICABLE"), lines.toString());
        assertTrue(lines.contains("ENVIRONMENT_STATUS=OK"), lines.toString());
    }

    /**
     * Proves that the mutation count passed to the renderers appears in both the concise and the JSON report.
     */
    @Test
    void theMutationCountIsWhatDoctorFixReports() throws Exception {
        DoctorReport report = doctor(() -> true, name -> true, NetworkProbe.UNKNOWN).diagnose(project("fixed"));

        assertTrue(DoctorRenderer.renderConcise(report, 2).lines().anyMatch("MUTATIONS_PERFORMED=2"::equals));
        assertTrue(DoctorRenderer.renderJson(report, 2).contains("\"mutationsPerformed\":2"));
    }

    /**
     * Proves that the JSON report carries each finding's group, mark and fix and the status of every group.
     */
    @Test
    void theJsonReportCarriesEachFindingsGroupMarkAndFixAndTheGroupStatuses() throws Exception {
        DoctorReport report = doctor(() -> false, name -> true, NetworkProbe.UNKNOWN).diagnose(project("json"));

        String json = DoctorRenderer.renderJson(report);

        assertTrue(json.contains("\"group\":\"environment\""), json);
        assertTrue(json.contains("\"mark\":\"confirmed\""), json);
        assertTrue(json.contains("\"fix\":\"install Git"), json);
        assertTrue(json.contains("\"groups\":{\"project\":\"OK\",\"environment\":\"ATTENTION\",\"network\":\"NOT_APPLICABLE\",\"work_groups\":\"OK\"}"), json);
    }

    /**
     * Proves that each confidence maps to one of the three marks: confirmed, suspected or advice.
     */
    @Test
    void aMarkIsConfirmedSuspectedOrAdviceAndNothingElse() {
        assertEquals("confirmed", DoctorConfidence.CONFIRMED.mark());
        assertEquals("suspected", DoctorConfidence.HIGH_CONFIDENCE.mark());
        assertEquals("suspected", DoctorConfidence.SUSPECTED.mark());
        assertEquals("suspected", DoctorConfidence.AMBIGUOUS.mark());
        assertEquals("advice", DoctorConfidence.ADVICE.mark());
    }

    /**
     * Proves that diagnosing a project with provider files writes no file.
     */
    @Test
    void doctorWritesNothingWhileLookingAtTheGroups() throws Exception {
        Path root = project("readonly");
        Path metadata = root.resolve(".synesis/local/providers/codex.json");
        Files.createDirectories(metadata.getParent());
        Files.writeString(metadata, "{}");
        long before = count(root);

        doctor(() -> true, name -> false, NetworkProbe.UNKNOWN).diagnose(root);

        assertEquals(before, count(root));
    }

    // endregion

    // region Helpers

    /**
     * Builds a doctor whose Git check, PATH check and network probe are the given fixed answers.
     */
    private DoctorService doctor(BooleanSupplier git, Predicate<String> onPath, NetworkProbe network) {
        return new DoctorService(
                new ProjectApplicationService(),
                new LifecycleInventoryService(),
                new CleanupEligibilityService(),
                new SessionLeaseService(),
                new SessionLeaseStore(),
                ProcessInspector.system(),
                () -> temp.resolve("no-installer/Synesis/bin/synesis"),
                git,
                onPath,
                network);
    }

    /**
     * Creates and initialises a project named {@code name} under the test directory.
     */
    private Path project(String name) throws Exception {
        Path root = Files.createDirectories(temp.resolve(name));
        new ProjectApplicationService().init(root);
        return root;
    }

    /**
     * Returns the findings of {@code report} that belong to {@code group}.
     */
    private static List<DoctorFinding> in(DoctorReport report, DoctorGroup group) {
        return report.findings().stream().filter(finding -> finding.group() == group).toList();
    }

    /**
     * Asserts that {@code finding} carries a non-blank fix.
     */
    private static void assertHasFix(DoctorFinding finding) {
        assertFalse(finding.fix().isBlank(), finding.code() + " has a fix");
    }

    /**
     * Counts every file and directory under {@code dir}.
     */
    private static long count(Path dir) throws IOException {
        try (var stream = Files.walk(dir)) {
            return stream.count();
        }
    }

    // endregion

    // region Types

    /**
     * A network probe whose answers a test sets directly.
     */
    private static final class Probe implements NetworkProbe {
        /**
         * The answer of the runtime check; unknown by default.
         */
        Optional<Boolean> running = Optional.empty();

        /**
         * The answer of the firewall check; unknown by default.
         */
        Optional<Firewall> firewall = Optional.empty();

        /**
         * Returns the configured runtime answer.
         */
        @Override
        public Optional<Boolean> runtimeRunning(Path projectRoot) {
            return running;
        }

        /**
         * Returns the configured firewall answer.
         */
        @Override
        public Optional<Firewall> firewall() {
            return firewall;
        }
    }

    // endregion
}
