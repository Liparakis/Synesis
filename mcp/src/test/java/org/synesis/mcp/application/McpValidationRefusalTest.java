package org.synesis.mcp.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.domain.operator.OperatorRequest;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.domain.task.TaskCompletionState;
import org.synesis.coordination.persistence.PredictionEventStore;

import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.agent.session.AgentSessionService;
import org.synesis.workspace.application.agent.session.SessionResolutionRequest;
import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.project.execution.ProjectCommandSpec;
import org.synesis.workspace.application.provider.ProviderManualService;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.infrastructure.filesystem.TextFileDocument;
import org.synesis.workspace.infrastructure.json.ProviderJson;

/**
 * A lane whose work the project's validation command refuses at integration is sent back through the MCP boundary
 * with the command's output, corrects its claimed file and finishes again.
 */
@SuppressWarnings("TextBlockMigration")
final class McpValidationRefusalTest {

    // region Constants

    /**
     * A validation command that passes only while todo.txt says "bad", which is what the operator changes it to.
     */
    private static final List<String> NEEDS_BAD = List.of("git", "grep", "-q", "bad", "HEAD", "--", "todo.txt");

    // endregion

    // region Tests

    /**
     * Proves that a lane whose work the validation command refuses is sent back with the command's output and a
     * repair count, corrects its file over two refusals, and then integrates.
     */
    @Test
    void aLaneRefusedByTheValidationCommandIsSentBackWithItsOutputCorrectsAndIntegrates(@TempDir Path temp) throws Exception {
        Path project = temp.resolve("validation-refusal");
        Files.createDirectories(project);
        git(project, "init");
        git(project, "config", "user.name", "Validation Test");
        git(project, "config", "user.email", "validation@example.test");
        Files.writeString(project.resolve("todo.txt"), "pending\n");
        git(project, "add", ".");
        git(project, "commit", "-m", "baseline");

        var projectService = new ProjectApplicationService();
        ProjectLocation location = projectService.init(project).location();
        // Passes only while the combined tree holds the corrected word.
        projectService.setValidation(project, new ProjectCommandSpec(List.of("git", "grep", "-q", "good", "HEAD", "--", "todo.txt"), ".", 60), false);
        McpProviderTestSupport.install(location, "codex");
        new ProviderManualService().install("codex");
        var sessions = new AgentSessionService();
        sessions.ensureSession(new SessionResolutionRequest(project, "codex", "validation-owner", null, false));
        var bindings = new ProviderSessionBindingService();
        for (var binding : bindings.list(location, "codex")) {
            if (binding.worktreePath() != null) {
                bindings.verifyWorkspaceTrust(location, "codex", binding.sessionId(), Path.of(binding.worktreePath()));
            }
        }
        var worktree = Path.of(bindings.find(location, "codex", "validation-owner").orElseThrow().worktreePath());
        var claim = new WorkspaceCollaborationService().announce(project, "codex", "validation-owner", "Complete the todo", "todo.txt says good", List.of(ResourceSelector.pathExact("todo.txt")));
        var owner = new McpProtocolHandler(sessions, project, "codex", "validation-owner");
        Files.writeString(worktree.resolve("todo.txt"), "bad\n");

        Map<String, Object> firstFinish = finish(owner);

        PredictionEventStore store = store(project);
        var refused = store.taskCompletionProjection().allSnapshots().getFirst();
        assertEquals(TaskCompletionState.VALIDATION_REFUSED, store.taskCompletionProjection().snapshotState(refused.snapshotId()).orElseThrow(), firstFinish.toString());
        assertEquals(2L, store.collaborationProjection().intent(claim.intent().intentId()).orElseThrow().version());

        Map<String, Object> revision = innerResult(owner.handleMessage(toolCall("get_next_action", "{}")));
        Map<String, Object> revisionResult = map(revision.get("result"));
        assertEquals("revision_required", revision.get("reason"), revision.toString());
        assertEquals(refused.snapshotId(), revisionResult.get("latestRejectedSnapshotId"), revision.toString());
        Map<String, Object> failure = map(map(revisionResult.get("rejectedSnapshot")).get("validationFailure"));
        assertEquals("non_zero_exit", failure.get("outcome"), failure.toString());
        assertEquals(2L, ((Number) failure.get("repairsLeft")).longValue(), failure.toString());
        assertEquals(store.taskCompletionProjection().validationRefusal(refused.snapshotId()).orElseThrow().candidateCommit(), failure.get("candidateCommit"));
        assertTrue(failure.containsKey("output"), failure.toString());
        assertEquals("[\"git\",\"grep\",\"-q\",\"good\",\"HEAD\",\"--\",\"todo.txt\"]", failure.get("command").toString().replaceAll("\\s", ""), failure.toString());
        assertEquals(".", failure.get("workingDirectory"), failure.toString());
        assertTrue(revisionResult.get("instruction").toString().contains("validationFailure"), revisionResult.toString());

        assertEquals("completed", replace(owner, worktree, "bad\n", "worse\n").get("status"));
        Map<String, Object> secondRefusal = finish(owner);
        store = store(project);
        assertEquals(2, store.taskCompletionProjection().validationRefusals(claim.intent().taskId(), claim.intent().authorityLineageId()), secondRefusal.toString());
        Map<String, Object> secondRevision = map(innerResult(owner.handleMessage(toolCall("get_next_action", "{}"))).get("result"));
        Map<String, Object> secondFailure = map(map(secondRevision.get("rejectedSnapshot")).get("validationFailure"));
        assertEquals(1L, ((Number) secondFailure.get("repairsLeft")).longValue(), "the second repair is the last: " + secondFailure);
        assertTrue(secondFailure.containsKey("output"), secondFailure.toString());

        assertEquals("completed", replace(owner, worktree, "worse\n", "good\n").get("status"));

        Map<String, Object> secondFinish = finish(owner);

        assertEquals("completed", secondFinish.get("status"), secondFinish.toString());
        Map<String, Object> terminal = innerResult(owner.handleMessage(toolCall("get_next_action", "{}")));
        assertEquals("completed", terminal.get("status"), terminal.toString());
        store = store(project);
        var corrected = store.taskCompletionProjection().allSnapshots().stream().filter(snapshot -> snapshot.provenance().claimEpoch() == 3L).findFirst().orElseThrow();
        assertNotEquals(refused.snapshotId(), corrected.snapshotId());
        assertEquals(TaskCompletionState.INTEGRATED, store.taskCompletionProjection().snapshotState(corrected.snapshotId()).orElseThrow());
        assertEquals(TaskCompletionState.VALIDATION_REFUSED, store.taskCompletionProjection().snapshotState(refused.snapshotId()).orElseThrow(), "the refusal stays on record");
        assertFalse(store.events().stream().anyMatch(event -> event.type() == PredictionEventType.TASK_INTEGRATED && new String(event.payload()).contains(refused.snapshotId())),
                "the refused snapshot was never integrated");
        assertEquals("COMPLETED", store.workGroupProjection().group(claim.intent().workGroupId()).orElseThrow().status().name());
        assertEquals("good", Files.readString(project.resolve("todo.txt")).trim());
    }

    /**
     * Proves that after the operator changed the command a refused lane may finish again, and its unchanged work is
     * integrated while the refusal stays on record.
     */
    @Test
    void aLaneRefusedForTheCommandAsksToFinishAgainAfterTheOperatorChangedItAndIntegratesItsWorkAsItIs(@TempDir Path temp) throws Exception {
        RefusedLane lane = laneRefusedForBad(temp);
        lane.projectService().setValidation(lane.project(), new ProjectCommandSpec(NEEDS_BAD, ".", 60), false);

        assertEquals("revision_required", nextAction(lane.owner()).get("reason"), "asked nothing, it is still sent back");

        Map<String, Object> asked = innerResult(lane.owner().handleMessage(toolCall("get_next_action", "{\"completionRequested\":true}")));
        assertNotEquals("revision_required", asked.get("reason"), asked.toString());
        Map<String, Object> finished = finish(lane.owner());

        assertEquals("completed", finished.get("status"), finished.toString());
        assertEquals("completed", nextAction(lane.owner()).get("status"));
        PredictionEventStore store = store(lane.project());
        var integrated = store.taskCompletionProjection().allSnapshots().stream().filter(snapshot -> snapshot.provenance().claimEpoch() == 2L).findFirst().orElseThrow();
        var refused = store.taskCompletionProjection().findSnapshotById(lane.refusedSnapshotId()).orElseThrow();
        assertEquals(TaskCompletionState.INTEGRATED, store.taskCompletionProjection().snapshotState(integrated.snapshotId()).orElseThrow());
        assertEquals(TaskCompletionState.VALIDATION_REFUSED, store.taskCompletionProjection().snapshotState(refused.snapshotId()).orElseThrow(), "the refusal stays on record");
        assertFalse(store.events().stream().anyMatch(event -> event.type() == PredictionEventType.TASK_INTEGRATED && new String(event.payload()).contains(refused.snapshotId())),
                "the refused snapshot was never integrated");
        assertEquals(blobOf(lane.project(), refused.commitSha()), blobOf(lane.project(), integrated.commitSha()), "the same content, published again");
        assertEquals("COMPLETED", store.workGroupProjection().group(lane.intent().workGroupId()).orElseThrow().status().name());
    }

    /**
     * Proves that a lane that changes nothing is refused twice, is then shown one repair left, and the third failure
     * raises an operator request instead of another refusal.
     */
    @Test
    void aLaneThatChangesNothingIsRefusedTwiceThenTheOperatorIsAskedAndNothingIsRefused(@TempDir Path temp) throws Exception {
        RefusedLane lane = laneRefusedForBad(temp);

        finish(lane.owner());

        PredictionEventStore store = store(lane.project());
        assertEquals(2, store.taskCompletionProjection().validationRefusals(lane.intent().taskId(), lane.intent().authorityLineageId()));
        var second = store.taskCompletionProjection().allSnapshots().stream().filter(snapshot -> snapshot.provenance().claimEpoch() == 2L).findFirst().orElseThrow();
        assertEquals(TaskCompletionState.VALIDATION_REFUSED, store.taskCompletionProjection().snapshotState(second.snapshotId()).orElseThrow());
        Map<String, Object> shown = map(nextAction(lane.owner()).get("result"));
        assertEquals(second.snapshotId(), shown.get("latestRejectedSnapshotId"), shown.toString());
        assertEquals(1L, ((Number) map(map(shown.get("rejectedSnapshot")).get("validationFailure")).get("repairsLeft")).longValue(), shown.toString());

        finish(lane.owner());

        store = store(lane.project());
        assertEquals(2, store.taskCompletionProjection().validationRefusals(lane.intent().taskId(), lane.intent().authorityLineageId()), "the third failure refuses nothing");
        assertTrue(store.operatorRequestProjection().open(OperatorRequest.INTEGRATION_VALIDATION_FAILING).isPresent(), store.events().toString());
    }

    /**
     * Proves that the instruction tells a lane that cannot make the command pass to tell the operator and does not
     * claim the command changed.
     */
    @Test
    void theInstructionTellsALaneThatCannotMakeTheCommandPassToAskTheOperatorAndDoesNotClaimAChange(@TempDir Path temp) throws Exception {
        RefusedLane lane = laneRefusedForBad(temp);

        String unchanged = map(nextAction(lane.owner()).get("result")).get("instruction").toString();

        assertFalse(unchanged.contains("has been changed"), unchanged);
        assertTrue(unchanged.contains("tell the operator why"), unchanged);
    }

    /**
     * Proves that the instruction names the new command once the operator changed it.
     */
    @Test
    void theInstructionNamesTheNewCommandOnceTheOperatorChangedIt(@TempDir Path temp) throws Exception {
        RefusedLane lane = laneRefusedForBad(temp);
        lane.projectService().setValidation(lane.project(), new ProjectCommandSpec(NEEDS_BAD, ".", 60), false);

        Map<String, Object> shown = nextAction(lane.owner());

        assertEquals("revision_required", shown.get("reason"), shown.toString());
        assertTrue(map(shown.get("result")).containsKey("instruction"), shown.toString());
        String instruction = map(shown.get("result")).get("instruction").toString();
        assertTrue(instruction.contains("has been changed"), instruction);
        assertTrue(instruction.contains(ProviderJson.write(NEEDS_BAD)), instruction);
    }

    /**
     * Proves that the instruction says the project declares no validation command once the operator cleared it.
     */
    @Test
    void theInstructionSaysTheProjectDeclaresNoCommandOnceTheOperatorClearedIt(@TempDir Path temp) throws Exception {
        RefusedLane lane = laneRefusedForBad(temp);
        lane.projectService().clearValidation(lane.project());

        Map<String, Object> shown = nextAction(lane.owner());

        assertTrue(map(shown.get("result")).containsKey("instruction"), shown.toString());
        assertTrue(map(shown.get("result")).get("instruction").toString().contains("declares no validation command any more"), shown.toString());
    }

    // endregion

    // region Helpers

    /**
     * Builds a tools/call request line from a tool name and raw JSON arguments.
     */
    private static String toolCall(String name, String arguments) {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\"," + "\"params\":{\"name\":\"" + name + "\",\"arguments\":" + arguments + "}}";
    }

    /**
     * Unwraps the JSON a tool returned as the text content of a JSON-RPC response.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> innerResult(String json) {
        var outer = (Map<String, Object>) ProviderJson.parse(json);
        var rpcResult = (Map<String, Object>) outer.get("result");
        var content = (List<Map<String, Object>>) rpcResult.get("content");
        return (Map<String, Object>) ProviderJson.parse((String) content.getFirst().get("text"));
    }

    /**
     * Casts a decoded JSON value to a JSON object.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    /**
     * Runs a Git command in the given directory and fails with its output when it exits non-zero.
     */
    private static void git(Path root, String... arguments) throws Exception {
        String[] command = new String[arguments.length + 3];
        command[0] = "git";
        command[1] = "-C";
        command[2] = root.toString();
        System.arraycopy(arguments, 0, command, 3, arguments.length);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        var output = new String(process.getInputStream().readAllBytes());
        if (process.waitFor() != 0) {
            throw new IllegalStateException(output);
        }
    }

    /**
     * Opens the project's coordination event store, replaying its log.
     */
    private static PredictionEventStore store(Path project) throws Exception {
        ProjectLocation location = new ProjectApplicationService().locate(project);
        return new PredictionEventStore(location.root().resolve(".synesis/coordination"), location.projectId());
    }

    /**
     * Asks for the completion action and finishes the lane with the arguments Synesis projects.
     */
    private static Map<String, Object> finish(McpProtocolHandler handler) {
        Map<String, Object> publication = innerResult(handler.handleMessage(toolCall("get_next_action", "{\"completionRequested\":true}")));
        Map<String, Object> finishArguments = map(map(map(publication.get("result")).get("workflow")).get("arguments"));
        return innerResult(handler.handleMessage(toolCall("finish_lane", ProviderJson.write(finishArguments))));
    }

    /**
     * Replaces text in todo.txt of the worktree, guarded by the file's current revision.
     */
    private static Map<String, Object> replace(McpProtocolHandler handler, Path worktree, String find, String replacement) throws Exception {
        String revision = TextFileDocument.decode(Files.readAllBytes(worktree.resolve("todo.txt"))).revision();
        return innerResult(handler.handleMessage(toolCall("apply_patch", ProviderJson.write(Map.of("path",
                "todo.txt",
                "expectedHash",
                revision,
                "edits",
                List.of(Map.of("find", find, "replace", replacement, "expectedOccurrences", 1)))))));
    }

    /**
     * Builds a lane whose todo.txt says "bad" and whose first finish the command, which wants "good", has refused.
     */
    private static RefusedLane laneRefusedForBad(Path temp) throws Exception {
        Path project = temp.resolve("validation-refusal");
        Files.createDirectories(project);
        git(project, "init");
        git(project, "config", "user.name", "Validation Test");
        git(project, "config", "user.email", "validation@example.test");
        Files.writeString(project.resolve("todo.txt"), "pending\n");
        git(project, "add", ".");
        git(project, "commit", "-m", "baseline");
        var projectService = new ProjectApplicationService();
        ProjectLocation location = projectService.init(project).location();
        projectService.setValidation(project, new ProjectCommandSpec(List.of("git", "grep", "-q", "good", "HEAD", "--", "todo.txt"), ".", 60), false);
        McpProviderTestSupport.install(location, "codex");
        new ProviderManualService().install("codex");
        var sessions = new AgentSessionService();
        sessions.ensureSession(new SessionResolutionRequest(project, "codex", "validation-owner", null, false));
        var bindings = new ProviderSessionBindingService();
        for (var binding : bindings.list(location, "codex")) {
            if (binding.worktreePath() != null) {
                bindings.verifyWorkspaceTrust(location, "codex", binding.sessionId(), Path.of(binding.worktreePath()));
            }
        }
        var worktree = Path.of(bindings.find(location, "codex", "validation-owner").orElseThrow().worktreePath());
        var claim = new WorkspaceCollaborationService().announce(project, "codex", "validation-owner", "Complete the todo", "todo.txt says good", List.of(ResourceSelector.pathExact("todo.txt")));
        var owner = new McpProtocolHandler(sessions, project, "codex", "validation-owner");
        Files.writeString(worktree.resolve("todo.txt"), "bad\n");
        Map<String, Object> firstFinish = finish(owner);
        PredictionEventStore store = store(project);
        var refused = store.taskCompletionProjection().allSnapshots().getFirst();
        assertEquals(TaskCompletionState.VALIDATION_REFUSED, store.taskCompletionProjection().snapshotState(refused.snapshotId()).orElseThrow(), firstFinish.toString());
        return new RefusedLane(project, projectService, owner, claim.intent(), refused.snapshotId());
    }

    /**
     * Reads the Git blob ID that todo.txt has in the given commit.
     */
    private static String blobOf(Path root, String commit) throws Exception {
        Process process = new ProcessBuilder("git", "-C", root.toString(), "rev-parse", commit + ":todo.txt").redirectErrorStream(true).start();
        var output = new String(process.getInputStream().readAllBytes()).trim();
        assertEquals(0, process.waitFor(), output);
        return output;
    }

    /**
     * Asks for the lane's next action.
     */
    private static Map<String, Object> nextAction(McpProtocolHandler handler) {
        return innerResult(handler.handleMessage(toolCall("get_next_action", "{}")));
    }

    // endregion

    // region Types

    /**
     * A lane whose first finish was refused, with the handles a test needs to continue it.
     */
    private record RefusedLane(Path project, ProjectApplicationService projectService, McpProtocolHandler owner, WorkIntent intent, String refusedSnapshotId) {
    }

    // endregion
}
