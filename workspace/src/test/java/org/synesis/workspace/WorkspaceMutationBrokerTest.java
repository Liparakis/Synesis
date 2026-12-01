package org.synesis.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Comparator;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.synesis.projectrecord.domain.ProjectConfig;
import org.synesis.projectrecord.domain.ProjectConstraint;

import org.synesis.workspace.application.constraint.ConstraintApplicationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.application.provider.ProviderSessionBindingService.WorkspaceVerificationResult;
import org.synesis.workspace.application.workspace.mutation.WorkspaceMutationBroker;
import org.synesis.workspace.application.workspace.mutation.WorkspaceMutationBroker.Decision;
import org.synesis.workspace.application.workspace.mutation.WorkspaceMutationBroker.MutationRequest;
import org.synesis.workspace.application.workspace.mutation.WorkspaceMutationBroker.MutationResult;
import org.synesis.workspace.infrastructure.json.ProviderJson;

/**
 * Exercises workspace mutation admission and repository safety boundaries.
 */
class WorkspaceMutationBrokerTest {

    // region Fields

    /**
     * The control checkout of the project under test.
     */
    private Path tempDir;

    /**
     * The location of the initialised project.
     */
    private ProjectLocation location;

    /**
     * The service that holds and verifies the provider session bindings.
     */
    private ProviderSessionBindingService bindingService;

    /**
     * The broker under test.
     */
    private WorkspaceMutationBroker broker;

    // endregion

    // region Setup

    /**
     * Creates a Git project, initialises Synesis in it, installs the Codex provider and builds the broker.
     */
    @BeforeEach
    void setUp() throws Exception {
        tempDir = Files.createTempDirectory("synesis-broker-test-");
        runGit(tempDir, "init");
        runGit(tempDir, "config", "user.name", "Test User");
        runGit(tempDir, "config", "user.email", "test@example.com");
        Files.writeString(tempDir.resolve("README.md"), "# Test\n");
        runGit(tempDir, "add", "README.md");
        runGit(tempDir, "commit", "-m", "initial commit");

        var projectService = new ProjectApplicationService();
        location = projectService.init(tempDir).location();
        UUID projectId = location.projectId();
        new ProjectConfig(projectId, java.util.Set.of("sl1-" + "0".repeat(64))).save(location.profile().resolve("project.conf"));

        bindingService = new ProviderSessionBindingService();
        bindingService.ensure(location, "codex", null);
        broker = new WorkspaceMutationBroker();
    }

    /**
     * Deletes the project and everything under it.
     */
    @AfterEach
    void tearDown() throws Exception {
        if (tempDir != null && Files.exists(tempDir)) {
            try (var paths = Files.walk(tempDir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                    }
                });
            }
        }
    }

    // endregion

    // region Tests

    /**
     * Proves that the worktree registered for a session can be verified, and the result carries evidence.
     */
    @Test
    void test01RealRegisteredWorktreeCanTransitionToVerified() throws Exception {
        var binding = bindingService.list(location, "codex").getLast();
        var worktreePath = Path.of(binding.worktreePath());

        WorkspaceVerificationResult res = bindingService.verifyWorkspaceTrust(location, "codex", binding.sessionId(), worktreePath);

        assertTrue(res.verified());
        assertEquals("WORKSPACE_VERIFIED", res.code());
        assertNotNull(res.evidenceDigest());
        assertEquals("VERIFIED", res.binding().providerTrustState());
    }

    /**
     * Proves that a session file that merely names a worktree, without valid Git evidence for it, stays unverified.
     */
    @Test
    void test02MatchingStringsWithoutValidGitEvidenceRemainUnverified() throws Exception {
        Path fakeWorktree = tempDir.getParent().resolve("fake_worktree_" + UUID.randomUUID());
        Files.createDirectories(fakeWorktree);

        try {
            Path sessionDir = location.synesisDirectory().resolve("local/sessions");
            Map<String, Object> map = Map.ofEntries(Map.entry("schemaVersion", 2),
                    Map.entry("sessionId", "session-fake"),
                    Map.entry("projectId", location.projectId().toString()),
                    Map.entry("nodeId", "node1"),
                    Map.entry("provider", "codex"),
                    Map.entry("providerInstanceFingerprint", "fakefingerprint"),
                    Map.entry("supervisorId", "sup1"),
                    Map.entry("workerId", "work1"),
                    Map.entry("worktreeId", "wt1"),
                    Map.entry("worktreePath", fakeWorktree.toString()),
                    Map.entry("controlCheckoutPath", location.root().toString()),
                    Map.entry("branch", "synesis/codex/session-fake"),
                    Map.entry("baseCommit", "37eaa5aad4bf2f192c76a8a3e001120eeeb603e4"),
                    Map.entry("creationState", "ALLOCATED"),
                    Map.entry("verificationState", "UNVERIFIED"),
                    Map.entry("lastSeenState", "UNVERIFIED"),
                    Map.entry("status", "BOUND"),
                    Map.entry("createdAtEpochMillis", System.currentTimeMillis()),
                    Map.entry("lastSeenEpochMillis", System.currentTimeMillis()),
                    Map.entry("lastVerifiedProjectSequence", 0L),
                    Map.entry("providerTrustState", "WORKSPACE_UNVERIFIED"),
                    Map.entry("bindingVersion", 1));
            Files.writeString(sessionDir.resolve("codex-fakefingerprint.json"), ProviderJson.write(map));

            WorkspaceVerificationResult res = bindingService.verifyWorkspaceTrust(location, "codex", "session-fake", fakeWorktree);

            assertFalse(res.verified());
            assertEquals("WORKTREE_NOT_REGISTERED", res.code());
        } finally {
            Files.deleteIfExists(fakeWorktree);
        }
    }

    /**
     * Proves that the control checkout can never be verified as a lane worktree.
     */
    @Test
    void test03ControlCheckoutCannotBecomeVerified() throws Exception {
        var binding = bindingService.list(location, "codex").getLast();

        WorkspaceVerificationResult res = bindingService.verifyWorkspaceTrust(location, "codex", binding.sessionId(), location.root());

        assertFalse(res.verified());
        assertEquals("CONTROL_CHECKOUT_MUTATION_DENIED", res.code());
    }

    /**
     * Proves that a session cannot verify the worktree of another session.
     */
    @Test
    @SuppressWarnings("unchecked")
    void test04AnotherSessionsWorktreeCannotBecomeVerified() throws Exception {
        var b1 = bindingService.list(location, "codex").getLast();

        Path fakeKey = location.synesisDirectory().resolve("local/providers/codex.bootstrap-key");
        Files.deleteIfExists(fakeKey);
        var b2Res = bindingService.ensure(location, "codex", "evidence-two");
        var b2 = b2Res.binding();

        Path sessionDir = location.synesisDirectory().resolve("local/sessions");
        Path b2Path = sessionDir.resolve("codex-" + b2.providerInstanceFingerprint() + ".json");
        Map<String, Object> map = (Map<String, Object>) ProviderJson.parse(Files.readString(b2Path));
        map.put("worktreePath", b1.worktreePath());
        map.put("branch", b1.branch());
        Files.writeString(b2Path, ProviderJson.write(map));

        WorkspaceVerificationResult res = bindingService.verifyWorkspaceTrust(location, "codex", b2.sessionId(), Path.of(b1.worktreePath()));

        assertFalse(res.verified());
        assertEquals("DUPLICATE_ACTIVE_WORKTREE", res.code());
    }

    /**
     * Proves that a target with {@code ..} is rejected as an invalid target with a decision id.
     */
    @Test
    void test05PathTraversalIsRejected() throws Exception {
        setVerifiedTrustState();

        var request = new MutationRequest(location, "codex", bindingService.list(location, "codex").getLast().sessionId(), "../escaped.txt", "write_file", "content", true, false);
        MutationResult result = broker.applyMutation(request);

        assertFalse(result.success());
        assertEquals(Decision.INVALID_TARGET, result.decision());
        assertNotNull(result.decisionId());
        assertNotNull(result.interceptionEvidence());
        assertFalse(Files.exists(tempDir.getParent().resolve("escaped.txt")));
    }

    /**
     * Proves that an absolute target path is rejected as an invalid target.
     */
    @Test
    void test06AbsoluteTargetPathsAreRejected() throws Exception {
        setVerifiedTrustState();

        String absPath = tempDir.getRoot().resolve("escaped_abs.txt").toString();
        var request = new MutationRequest(location, "codex", bindingService.list(location, "codex").getLast().sessionId(), absPath, "write_file", "content", true, false);
        MutationResult result = broker.applyMutation(request);

        assertFalse(result.success());
        assertEquals(Decision.INVALID_TARGET, result.decision());
        assertNotNull(result.decisionId());
        assertNotNull(result.interceptionEvidence());
    }

    /**
     * Proves that a target reached through a symbolic link that leaves the worktree is rejected.
     */
    @Test
    void test07SymlinkEscapeIsRejected() throws Exception {
        setVerifiedTrustState();

        var binding = bindingService.list(location, "codex").getLast();
        var worktreePath = Path.of(binding.worktreePath());
        Path outsideDir = tempDir.resolve("outside");
        Files.createDirectories(outsideDir);

        Path symlink = worktreePath.resolve("symdir");
        try {
            Files.createSymbolicLink(symlink, outsideDir);
        } catch (Exception e) {
            return;
        }

        var request = new MutationRequest(location, "codex", bindingService.list(location, "codex").getLast().sessionId(), "symdir/file.txt", "write_file", "content", true, false);
        MutationResult result = broker.applyMutation(request);

        assertFalse(result.success());
        assertEquals(Decision.INVALID_TARGET, result.decision());
    }

    /**
     * Proves that a mutation before the workspace is verified is rejected, with a decision id and interception
     * evidence.
     */
    @Test
    void test08MutationWithoutVerifiedTrustIsRejected() throws Exception {
        var request = new MutationRequest(location, "codex", bindingService.list(location, "codex").getLast().sessionId(), "src/file.txt", "write_file", "content", true, false);
        MutationResult result = broker.applyMutation(request);

        assertFalse(result.success());
        assertEquals(Decision.WORKSPACE_UNVERIFIED, result.decision());
        assertNotNull(result.decisionId());
        assertNotNull(result.interceptionEvidence());
    }

    /**
     * Proves that a path a blocking constraint covers is denied by policy, with a decision id and interception
     * evidence.
     */
    @Test
    void test09MutationWithoutAllowIsRejected() throws Exception {
        setVerifiedTrustState();

        var constraintService = new ConstraintApplicationService();
        constraintService.create(location, "Block src", "No edits", "src/protected.txt", ProjectConstraint.Effect.BLOCK);

        var request = new MutationRequest(location, "codex", bindingService.list(location, "codex").getLast().sessionId(), "src/protected.txt", "write_file", "content", true, false);
        MutationResult result = broker.applyMutation(request);

        assertFalse(result.success());
        assertEquals(Decision.DENY_POLICY, result.decision());
        assertNotNull(result.decisionId());
        assertNotNull(result.interceptionEvidence());
    }

    /**
     * Proves that an allowed create succeeds and reports the path it changed.
     */
    @Test
    void test10ExactAllowedCreateOperationSucceeds() throws Exception {
        setVerifiedTrustState();

        var request = new MutationRequest(location, "codex", bindingService.list(location, "codex").getLast().sessionId(), "src/created.txt", "write_file", "hello world", true, false);
        MutationResult result = broker.applyMutation(request);

        assertTrue(result.success(), "applyMutation failed: " + result.message() + " decision: " + result.decision());
        assertEquals(Decision.ALLOW, result.decision());
        assertNotNull(result.mutatedPath());
        assertTrue(Files.exists(result.mutatedPath()));
        assertEquals("hello world", Files.readString(result.mutatedPath()));
    }

    /**
     * Proves that a successful mutation returns its evidence and a decision id.
     */
    @Test
    void test11EvidenceAndDecisionIdAreReturned() throws Exception {
        setVerifiedTrustState();

        var request = new MutationRequest(location, "codex", bindingService.list(location, "codex").getLast().sessionId(), "src/evidence.txt", "write_file", "data", true, false);
        MutationResult result = broker.applyMutation(request);

        assertTrue(result.success(), "applyMutation failed: " + result.message() + " decision: " + result.decision());
        assertNotNull(result.decisionId());
        assertTrue(result.decisionId().startsWith("dec-"));
        assertNotNull(result.interceptionEvidence());
        assertEquals(64, result.interceptionEvidence().length());
    }

    /**
     * Proves that a mutation changes the worktree only and the control checkout reports unchanged.
     */
    @Test
    void test15ControlCheckoutRemainsUnchanged() throws Exception {
        setVerifiedTrustState();

        var request = new MutationRequest(location, "codex", bindingService.list(location, "codex").getLast().sessionId(), "src/worktree_only.txt", "write_file", "content", true, false);
        MutationResult result = broker.applyMutation(request);

        assertTrue(result.success(), "applyMutation failed: " + result.message() + " decision: " + result.decision());
        assertTrue(result.controlCheckoutUnchanged());
        assertFalse(Files.exists(location.root().resolve("src/worktree_only.txt")));
    }

    /**
     * Proves that a request without a session identity is rejected as unbound and writes nothing.
     */
    @Test
    void test16MutationWithoutExactConnectionIsRejected() {
        var request = new MutationRequest(location, "codex", "src/no-identity.txt", "write_file", "content", true, false);
        MutationResult result = broker.applyMutation(request);

        assertFalse(result.success());
        assertEquals(Decision.SESSION_UNBOUND, result.decision());
        assertEquals("EXACT_SESSION_REQUIRED", result.reasonCode());
        assertFalse(Files.exists(location.root().resolve("src/no-identity.txt")));
    }

    /**
     * Proves that a protected configuration path is recognised whatever its letter case.
     */
    @Test
    void protectedConfigurationTargetsAreCaseInsensitive() throws Exception {
        setVerifiedTrustState();
        var binding = bindingService.list(location, "codex").getLast();

        MutationResult result = broker.applyMutation(new MutationRequest(location, "codex",
                binding.sessionId(), ".SyNeSiS/local/private.json", "write_file", "content",
                true, false));

        assertFalse(result.success());
        assertEquals(Decision.DENY_POLICY, result.decision());
        assertEquals("PROTECTED_CONFIGURATION_TARGET", result.reasonCode());
        assertFalse(Files.exists(Path.of(binding.worktreePath()).resolve(
                ".synesis/local/private.json")));
    }

    /**
     * Proves that the broker checks the expected hash before applying: a wrong hash is a stale-context rejection and
     * the file keeps its content.
     */
    @Test
    void previousHashIsCheckedByTheBrokerBeforeApplyingTheMutation() throws Exception {
        setVerifiedTrustState();
        var binding = bindingService.list(location, "codex").getLast();
        var target = Path.of(binding.worktreePath()).resolve("src/precondition.txt");
        Files.createDirectories(target.getParent());
        Files.writeString(target, "before");
        String expectedHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest("before".getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        MutationResult stale = broker.applyMutation(new MutationRequest(location, "codex",
                binding.sessionId(), "src/precondition.txt", "write_file", "rejected", true,
                false, "0".repeat(64), false));
        assertFalse(stale.success());
        assertEquals(Decision.STALE_CONTEXT, stale.decision());
        assertEquals("HASH_MISMATCH", stale.reasonCode());
        assertEquals("before", Files.readString(target));
        MutationResult otherStale = broker.applyMutation(new MutationRequest(location, "codex",
                binding.sessionId(), "src/precondition.txt", "write_file", "rejected", true,
                false, "1".repeat(64), false));
        assertNotEquals(stale.interceptionEvidence(), otherStale.interceptionEvidence());

        MutationResult accepted = broker.applyMutation(new MutationRequest(location, "codex",
                binding.sessionId(), "src/precondition.txt", "write_file", "after", true,
                false, expectedHash, false));
        assertTrue(accepted.success(), "applyMutation failed: " + accepted.message());
        assertEquals("after", Files.readString(target));
        assertEquals(64, accepted.updatedRevision().length());
    }

    /**
     * Proves that a create-only request for a file that already exists is rejected as stale context.
     */
    @Test
    void createOnlyTreatsAnExistingTargetAsStaleContext() throws Exception {
        setVerifiedTrustState();
        var binding = bindingService.list(location, "codex").getLast();
        var target = Path.of(binding.worktreePath()).resolve("src/create-only.txt");
        Files.createDirectories(target.getParent());
        Files.writeString(target, "already here");

        MutationResult result = broker.applyMutation(new MutationRequest(location, "codex",
                binding.sessionId(), "src/create-only.txt", "write_file", "replacement", true,
                false, null, true));

        assertFalse(result.success());
        assertEquals(Decision.STALE_CONTEXT, result.decision());
        assertEquals("FILE_ALREADY_EXISTS", result.reasonCode());
        assertEquals("already here", Files.readString(target));
    }

    // endregion

    // region Helpers

    /**
     * Verifies the workspace trust of the latest session binding so that mutations are allowed.
     */
    private void setVerifiedTrustState() throws Exception {
        var binding = bindingService.list(location, "codex").getLast();
        var worktreePath = Path.of(binding.worktreePath());
        var res = bindingService.verifyWorkspaceTrust(location, "codex", binding.sessionId(), worktreePath);
        assertTrue(res.verified(), "setVerifiedTrustState failed: " + res.code());
    }

    /**
     * Runs a required Git command in {@code root}.
     */
    private static void runGit(Path root, String... args) throws Exception {
        org.synesis.workspace.test.TestGit.run(root, args);
    }

    // endregion
}
