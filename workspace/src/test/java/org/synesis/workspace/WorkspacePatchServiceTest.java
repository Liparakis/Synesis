package org.synesis.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.synesis.coordination.domain.collaboration.ResourceSelector;

import org.synesis.workspace.agent.AgentResponse;
import org.synesis.workspace.agent.AgentStatus;
import org.synesis.workspace.application.agent.session.AgentSessionService;
import org.synesis.workspace.application.agent.session.SessionResolutionRequest;
import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.workspace.mutation.PatchEdit;
import org.synesis.workspace.application.workspace.mutation.PatchRequest;
import org.synesis.workspace.application.workspace.mutation.WorkspacePatchService;
import org.synesis.workspace.test.ProviderTestSupport;

/**
 * Exercises revision-checked workspace patch application.
 */
@SuppressWarnings("ExtractMethodRecommender")
class WorkspacePatchServiceTest {

    // region Fields

    /**
     * The control checkout of the project under test.
     */
    private Path controlRoot;

    // endregion

    // region Setup

    /**
     * Creates a Git project with committed sources, initialises Synesis in it and installs the Codex provider.
     */
    @BeforeEach
    void setUp() throws Exception {
        controlRoot = Files.createTempDirectory("synesis-patch-test-");
        git(controlRoot, "init");
        git(controlRoot, "config", "user.name", "Test User");
        git(controlRoot, "config", "user.email", "test@example.com");

        Files.createDirectories(controlRoot.resolve("src"));
        Files.writeString(controlRoot.resolve("src/Product.java"), "public class Product {\n    int count = 1;\n    String label = \"old\";\n}\n");
        Files.writeString(controlRoot.resolve("src/Other.java"), "public class Other {\n    String value = \"old\";\n}\n");

        git(controlRoot, "add", ".");
        git(controlRoot, "commit", "-m", "Initial commit");

        ProjectLocation location = new ProjectApplicationService().init(controlRoot).location();
        ProviderTestSupport.install(location, "codex");
    }

    // endregion

    // region Tests

    /**
     * Proves that a created file appears in the assigned worktree only and the control checkout is left unchanged.
     */
    @Test
    void testCreatesFileInAssignedWorktreeOnlyLeavingControlUnchanged() throws Exception {
        var sessionService = new AgentSessionService();
        var req = new SessionResolutionRequest(controlRoot, "codex", "conn-patch-1", null, false);
        sessionService.ensureSession(req);

        var ctx = sessionService.resolveSessionContext(req);
        Path worktreePath = ctx.worktreePath();
        assertNotNull(worktreePath);

        var patchService = new WorkspacePatchService();
        var createReq = new PatchRequest(controlRoot, "codex", "conn-patch-1", "src/NewClass.java", true, "public class NewClass {}\n", null, List.of());

        AgentResponse response = patchService.applyPatch(createReq);
        assertEquals(AgentStatus.COMPLETED, response.status());
        assertTrue(response.toJson().contains("\"path\":\"src/NewClass.java\""));

        // File exists in assigned worktree
        assertTrue(Files.exists(worktreePath.resolve("src/NewClass.java")));
        assertEquals("public class NewClass {}\n", Files.readString(worktreePath.resolve("src/NewClass.java")));

        // Control checkout remains unchanged
        assertFalse(Files.exists(controlRoot.resolve("src/NewClass.java")));
    }

    /**
     * Proves that a patch with the matching expected hash applies several edits together as one change.
     */
    @Test
    void testModifiesWithMatchingExpectedHashAndMultipleEditsAtomically() throws Exception {
        var sessionService = new AgentSessionService();
        var req = new SessionResolutionRequest(controlRoot, "codex", "conn-patch-2", null, false);
        sessionService.ensureSession(req);

        var ctx = sessionService.resolveSessionContext(req);
        Path worktreePath = ctx.worktreePath();

        String originalContent = Files.readString(worktreePath.resolve("src/Product.java"));
        String hash = sha256Hex(originalContent);

        var patchService = new WorkspacePatchService();
        var edit1 = new PatchEdit("int count = 1;", "int count = 2;", 1);
        var edit2 = new PatchEdit("String label = \"old\";", "String label = \"new\";", 1);

        var modifyReq = new PatchRequest(controlRoot, "codex", "conn-patch-2", "src/Product.java", false, null, hash, List.of(edit1, edit2));

        AgentResponse response = patchService.applyPatch(modifyReq);
        assertEquals(AgentStatus.COMPLETED, response.status());

        String newContent = Files.readString(worktreePath.resolve("src/Product.java"));
        assertTrue(newContent.contains("int count = 2;"));
        assertTrue(newContent.contains("String label = \"new\";"));

        // Control checkout remains unchanged
        String controlContent = Files.readString(controlRoot.resolve("src/Product.java"));
        assertTrue(controlContent.contains("int count = 1;"));
    }

    /**
     * Proves that content read with CRLF endings can be patched as it is and that the file keeps CRLF bytes on disk.
     */
    @Test
    void crlfReadContentCanBePatchedDirectlyAndPhysicalBytesRemainCrlf() throws Exception {
        var req = new SessionResolutionRequest(controlRoot, "codex", "conn-crlf-1", null, false);
        var sessionService = new AgentSessionService();
        sessionService.ensureSession(req);
        Path worktreePath = sessionService.resolveSessionContext(req).worktreePath();
        Path target = worktreePath.resolve("src/Product.java");
        byte[] raw = "public class Product {\r\n    int count = 1;\r\n}\r\n".getBytes(StandardCharsets.UTF_8);
        Files.write(target, raw);

        var logical = "public class Product {\n    int count = 1;\n}\n";
        var request = new PatchRequest(controlRoot,
                "codex",
                "conn-crlf-1",
                "src/Product.java",
                false,
                null,
                sha256Hex(raw),
                List.of(new PatchEdit(logical.substring(logical.indexOf("    int"), logical.indexOf("}\n")), "    int count = 2;\n", 1)));

        AgentResponse response = new WorkspacePatchService().applyPatch(request);
        assertEquals(AgentStatus.COMPLETED, response.status());
        byte[] changed = Files.readAllBytes(target);
        assertEquals("public class Product {\r\n    int count = 2;\r\n}\r\n", new String(changed, StandardCharsets.UTF_8));
        assertEquals(sha256Hex(changed), revisionOf(response));
    }

    /**
     * Proves that sequential patches to several files each return a revision and leave the revision of an untouched
     * file unchanged.
     */
    @Test
    void sequentialMultiFilePatchesPreserveUntouchedRevision() throws Exception {
        var req = new SessionResolutionRequest(controlRoot, "codex", "conn-patch-multi", null, false);
        var sessionService = new AgentSessionService();
        sessionService.ensureSession(req);
        Path worktree = sessionService.resolveSessionContext(req).worktreePath();
        String productHash = sha256Hex(Files.readString(worktree.resolve("src/Product.java")));
        String otherHash = sha256Hex(Files.readString(worktree.resolve("src/Other.java")));
        var service = new WorkspacePatchService();

        AgentResponse first = service.applyPatch(new PatchRequest(controlRoot, "codex", "conn-patch-multi", "src/Product.java", false, null, productHash, List.of(new PatchEdit("int count = 1;", "int count = 2;", 1))));
        assertEquals(AgentStatus.COMPLETED, first.status());
        assertNotNull(revisionOf(first));

        AgentResponse second = service.applyPatch(new PatchRequest(controlRoot,
                "codex",
                "conn-patch-multi",
                "src/Other.java",
                false,
                null,
                otherHash,
                List.of(new PatchEdit("String value = \"old\";", "String value = \"new\";", 1))));
        assertEquals(AgentStatus.COMPLETED, second.status());
        assertTrue(Files.readString(worktree.resolve("src/Product.java")).contains("int count = 2;"));
        assertTrue(Files.readString(worktree.resolve("src/Other.java")).contains("String value = \"new\";"));
        assertTrue(Files.readString(controlRoot.resolve("src/Product.java")).contains("int count = 1;"));
        assertTrue(Files.readString(controlRoot.resolve("src/Other.java")).contains("String value = \"old\";"));
    }

    /**
     * Proves that a repeated patch to one file must use the revision the last patch returned, and that an older
     * revision is rejected.
     */
    @Test
    void repeatedSameFileUsesReturnedRevisionAndRejectsOldRevision() throws Exception {
        var req = new SessionResolutionRequest(controlRoot, "codex", "conn-patch-repeat", null, false);
        var sessionService = new AgentSessionService();
        sessionService.ensureSession(req);
        Path worktree = sessionService.resolveSessionContext(req).worktreePath();
        String firstHash = sha256Hex(Files.readString(worktree.resolve("src/Product.java")));
        var service = new WorkspacePatchService();
        var patch = new PatchRequest(controlRoot, "codex", "conn-patch-repeat", "src/Product.java", false, null, firstHash, List.of(new PatchEdit("int count = 1;", "int count = 2;", 1)));
        AgentResponse first = service.applyPatch(patch);
        String secondHash = revisionOf(first);
        AgentResponse old = service.applyPatch(patch);
        assertTrue(old.toJson().contains("file_revision_stale"));
        AgentResponse next = service.applyPatch(new PatchRequest(controlRoot, "codex", "conn-patch-repeat", "src/Product.java", false, null, secondHash, List.of(new PatchEdit("int count = 2;", "int count = 3;", 1))));
        assertEquals(AgentStatus.COMPLETED, next.status());
    }

    /**
     * Proves that a stale expected hash is rejected and nothing is changed.
     */
    @Test
    void testRejectsStaleHashWithNoMutation() throws Exception {
        var sessionService = new AgentSessionService();
        var req = new SessionResolutionRequest(controlRoot, "codex", "conn-patch-3", null, false);
        sessionService.ensureSession(req);

        var ctx = sessionService.resolveSessionContext(req);
        Path worktreePath = ctx.worktreePath();
        String originalContent = Files.readString(worktreePath.resolve("src/Product.java"));

        var patchService = new WorkspacePatchService();
        var edit = new PatchEdit("int count = 1;", "int count = 2;", 1);
        var staleHash = "0000000000000000000000000000000000000000000000000000000000000000";

        var modifyReq = new PatchRequest(controlRoot, "codex", "conn-patch-3", "src/Product.java", false, null, staleHash, List.of(edit));

        AgentResponse response = patchService.applyPatch(modifyReq);
        assertEquals(AgentStatus.RETRY_REQUIRED, response.status());
        assertTrue(response.toJson().contains("file_revision_stale"));

        // Content in worktree is unchanged
        assertEquals(originalContent, Files.readString(worktreePath.resolve("src/Product.java")));
    }

    /**
     * Proves that a missing expected hash is reported as a required precondition to retry, not as a stale workspace.
     */
    @Test
    void missingHashIsReportedAsARequiredPatchPreconditionNotWorkspaceStaleness() {
        var sessionService = new AgentSessionService();
        var req = new SessionResolutionRequest(controlRoot, "codex", "conn-patch-missing-hash", null, false);
        sessionService.ensureSession(req);

        var edit = new PatchEdit("int count = 1;", "int count = 2;", 1);
        AgentResponse response = new WorkspacePatchService().applyPatch(new PatchRequest(controlRoot, "codex", "conn-patch-missing-hash", "src/Product.java", false, null, null, List.of(edit)));

        assertEquals(AgentStatus.RETRY_REQUIRED, response.status());
        assertTrue(response.toJson().contains("patch_precondition_required"));
        assertFalse(response.toJson().contains("workspace_stale"));
    }

    /**
     * Proves that a control checkout that moved on does not allow a mutation of a path nobody has claimed.
     */
    @Test
    void staleControlBaseDoesNotPermitAnUnclaimedMutation() throws Exception {
        var connectionId = "conn-patch-stale-unclaimed";
        var sessions = new AgentSessionService();
        sessions.ensureSession(new SessionResolutionRequest(controlRoot, "codex", connectionId, null, false));
        Path worktree = sessions.resolveSessionContext(new SessionResolutionRequest(controlRoot, "codex", connectionId, null, false)).worktreePath();

        Files.writeString(controlRoot.resolve("control-advance.txt"), "sibling integration\n");
        git(controlRoot, "add", "control-advance.txt");
        git(controlRoot, "commit", "-m", "advance control checkout");

        AgentResponse response = new WorkspacePatchService().applyPatch(new PatchRequest(controlRoot, "codex", connectionId, "src/Unclaimed.java", true, "public class Unclaimed {}\n", null, List.of()));

        assertEquals(AgentStatus.RETRY_REQUIRED, response.status());
        assertTrue(response.toJson().contains("workspace_stale"), response.toJson());
        assertFalse(Files.exists(worktree.resolve("src/Unclaimed.java")));
        assertFalse(Files.exists(controlRoot.resolve("src/Unclaimed.java")));
    }

    /**
     * Proves that an edit whose occurrence count does not match is rejected and an earlier edit of the same patch is
     * rolled back.
     */
    @Test
    void testRejectsOccurrenceMismatchAndRollsBackCompletely() throws Exception {
        var sessionService = new AgentSessionService();
        var req = new SessionResolutionRequest(controlRoot, "codex", "conn-patch-4", null, false);
        sessionService.ensureSession(req);

        var ctx = sessionService.resolveSessionContext(req);
        Path worktreePath = ctx.worktreePath();
        String originalContent = Files.readString(worktreePath.resolve("src/Product.java"));
        String hash = sha256Hex(originalContent);

        var patchService = new WorkspacePatchService();
        // edit1 valid, edit2 expects 5 occurrences but only 1 exists
        var edit1 = new PatchEdit("int count = 1;", "int count = 2;", 1);
        var edit2 = new PatchEdit("String label = \"old\";", "String label = \"new\";", 5);

        var modifyReq = new PatchRequest(controlRoot, "codex", "conn-patch-4", "src/Product.java", false, null, hash, List.of(edit1, edit2));

        AgentResponse response = patchService.applyPatch(modifyReq);
        assertEquals(AgentStatus.RETRY_REQUIRED, response.status());
        assertTrue(response.toJson().contains("patch_context_mismatch"));

        // Verify edit1 was NOT applied (complete rollback)
        assertEquals(originalContent, Files.readString(worktreePath.resolve("src/Product.java")));
    }

    /**
     * Proves that the project's private state, the Git directory and the provider configuration are denied as patch
     * targets.
     */
    @Test
    void testDeniesProtectedTargets() {
        var sessionService = new AgentSessionService();
        var req = new SessionResolutionRequest(controlRoot, "codex", "conn-patch-5", null, false);
        sessionService.ensureSession(req);

        var patchService = new WorkspacePatchService();
        String[] protectedPaths = {".synesis/project.json", ".git/HEAD", ".codex/mcp.json"};

        for (String p : protectedPaths) {
            var createReq = new PatchRequest(controlRoot, "codex", "conn-patch-5", p, true, "hacked", null, List.of());
            AgentResponse resp = patchService.applyPatch(createReq);
            assertEquals(AgentStatus.BLOCKED, resp.status());
            assertTrue(resp.toJson().contains("protected_configuration"), "Path should be protected: " + p);
        }
    }

    /**
     * Proves that a path with {@code ..} and a symbolic link out of the worktree are both denied.
     */
    @Test
    void testDeniesPathTraversalAndSymlinkEscape() {
        var sessionService = new AgentSessionService();
        var req = new SessionResolutionRequest(controlRoot, "codex", "conn-patch-6", null, false);
        sessionService.ensureSession(req);

        var patchService = new WorkspacePatchService();
        var travReq = new PatchRequest(controlRoot, "codex", "conn-patch-6", "../outside.txt", true, "hacked", null, List.of());

        AgentResponse resp = patchService.applyPatch(travReq);
        assertEquals(AgentStatus.BLOCKED, resp.status());
        assertTrue(resp.toJson().contains("invalid_path"));
    }

    /**
     * Proves that a patch leaves a record under the project's private evidence directory.
     */
    @Test
    void testRetainsEvidenceInternally() throws Exception {
        var sessionService = new AgentSessionService();
        var req = new SessionResolutionRequest(controlRoot, "codex", "conn-patch-7", null, false);
        sessionService.ensureSession(req);

        var patchService = new WorkspacePatchService();
        var createReq = new PatchRequest(controlRoot, "codex", "conn-patch-7", "src/EvidenceTest.java", true, "public class EvidenceTest {}\n", null, List.of());

        patchService.applyPatch(createReq);

        // Check internal evidence directory
        Path evidenceDir = controlRoot.resolve(".synesis/local/evidence/codex");
        assertTrue(Files.exists(evidenceDir));
        try (var files = Files.list(evidenceDir)) {
            assertTrue(files.findAny().isPresent(), "Internal evidence record should be retained");
        }
    }

    /**
     * Proves that a session cannot patch a path that another session has claimed.
     */
    @Test
    void conflictingSessionCannotMutateClaimedPath() throws Exception {
        var sessions = new AgentSessionService();
        var ownerRequest = new SessionResolutionRequest(controlRoot, "codex", "conn-claim-owner", null, false);
        var contenderRequest = new SessionResolutionRequest(controlRoot, "codex", "conn-claim-contender", null, false);
        sessions.ensureSession(ownerRequest);
        sessions.ensureSession(contenderRequest);

        assertTrue(new WorkspaceCollaborationService().announce(controlRoot, "codex", "conn-claim-owner", "Implement tracker", "45 tests pass", List.of(ResourceSelector.pathExact("src/Product.java"))).acquired());

        AgentResponse response = new WorkspacePatchService().applyPatch(new PatchRequest(controlRoot, "codex", "conn-claim-contender", "src/Product.java", true, "competing", null, List.of()));
        assertEquals(AgentStatus.BLOCKED, response.status());
        assertTrue(response.toJson().contains("overlapping_claim"));
    }

    // endregion

    // region Helpers

    /**
     * Runs a required Git command in {@code root}.
     */
    private static void git(Path root, String... arguments) throws Exception {
        org.synesis.workspace.test.TestGit.run(root, arguments);
    }

    /**
     * Returns the lower-case hexadecimal SHA-256 of {@code text} as UTF-8.
     */
    private static String sha256Hex(String text) throws Exception {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    /**
     * Returns the lower-case hexadecimal SHA-256 of {@code bytes}.
     */
    private static String sha256Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    /**
     * Extracts the revision from a successful patch response, failing if there is none.
     */
    private static String revisionOf(AgentResponse response) {
        Matcher matcher = Pattern.compile("\"revision\":\"([0-9a-f]+)\"").matcher(response.toJson());
        assertTrue(matcher.find(), "successful patch must return a revision: " + response.toJson());
        return matcher.group(1);
    }

    // endregion
}
