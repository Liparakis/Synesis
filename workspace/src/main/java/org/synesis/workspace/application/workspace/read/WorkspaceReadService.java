package org.synesis.workspace.application.workspace.read;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.synesis.workspace.agent.AgentNextAction;
import org.synesis.workspace.agent.AgentReason;
import org.synesis.workspace.agent.AgentResponse;
import org.synesis.workspace.agent.AgentStatus;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.collaboration.ReviewSnapshotAccessService;
import org.synesis.workspace.application.integration.CapabilityValidationSnapshotAccessService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.workspace.ReadinessResult;
import org.synesis.workspace.application.workspace.WorkspacePathPolicy;
import org.synesis.workspace.application.workspace.WorkspaceReadinessService;
import org.synesis.workspace.infrastructure.filesystem.TextFileDocument;
import org.synesis.workspace.project.ProjectPathResolver;

/**
 * Application service for executing safe, bounded, session-verified workspace file reads.
 *
 * <p>Reads exclusively from the session's assigned Git worktree, enforcing path containment,
 * symlink safety, binary detection, UTF-8 bounding, and deterministic line-range slicing.
 *
 * @since 1.0
 */
@SuppressWarnings("DuplicatedCode")
public final class WorkspaceReadService {

    // region Constants

    /**
     * How many leading bytes are looked at to tell binary content from text.
     */
    private static final int BINARY_PROBE_BYTES = 8192;

    // endregion

    // region Fields

    /**
     * Locates the control project.
     */
    private final ProjectApplicationService projectService;

    /**
     * The shared readiness predicate.
     */
    private final WorkspaceReadinessService readinessService;

    /**
     * Resolves review snapshots a reviewer may read.
     */
    private final ReviewSnapshotAccessService reviewSnapshotAccessService;

    /**
     * Resolves validation snapshots a validator may read.
     */
    private final CapabilityValidationSnapshotAccessService validationSnapshotAccessService;

    // endregion

    // region Constructors

    /**
     * Creates a workspace read service instance.
     */
    public WorkspaceReadService() {
        this.projectService = new ProjectApplicationService();
        this.readinessService = new WorkspaceReadinessService();
        this.reviewSnapshotAccessService = new ReviewSnapshotAccessService();
        this.validationSnapshotAccessService = new CapabilityValidationSnapshotAccessService();
    }

    // endregion

    // region Public methods

    /**
     * Adds the review snapshot a read was served from to its result.
     *
     * @param result       the read's result
     * @param reviewAccess the review access, or {@code null} when the read was not a review
     */
    private static void addReviewMetadata(Map<String, Object> result, ReviewSnapshotAccessService.Access reviewAccess) {
        if (reviewAccess == null) {
            return;
        }
        result.put("workspace", "immutable_review_snapshot");
        result.put("reviewGrantId", reviewAccess.grant().grantId().toString());
        result.put("reviewSnapshotId", reviewAccess.snapshot().snapshotId());
        result.put("reviewCommitSha", reviewAccess.snapshot().commitSha());
    }

    /**
     * Tells whether content looks binary: a zero byte within its first {@link #BINARY_PROBE_BYTES}.
     *
     * @param bytes the content
     * @return whether it is binary
     */
    private static boolean isBinary(byte[] bytes) {
        int checkLen = Math.min(bytes.length, BINARY_PROBE_BYTES);
        for (int i = 0; i < checkLen; i++) {
            byte b = bytes[i];
            if (b == 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Cuts a text to at most a number of UTF-8 bytes without splitting a character.
     *
     * @param text     the text
     * @param maxBytes the byte limit
     * @return the text, cut when it was longer
     */
    private static String truncateUtf8(String text, int maxBytes) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return text;
        }
        int end = maxBytes;
        while (end > 0 && (bytes[end] & 0xC0) == 0x80) {
            end--;
        }
        return new String(bytes, 0, end, StandardCharsets.UTF_8);
    }

    /**
     * Executes a session-bound file read.
     *
     * @param request read request parameters
     * @return concise agent response
     */
    public AgentResponse readFile(ReadRequest request) {
        if (request == null || request.relativePath() == null || request.relativePath().isBlank()) {
            return AgentResponse.blocked(AgentReason.INVALID_PATH);
        }

        // 1. Session & Worktree Verification
        Path root = request.controlRoot().toAbsolutePath().normalize();
        if (!Files.exists(root.resolve(".synesis/project.json"))) {
            return WorkspaceReadinessService.workspaceNotReady();
        }

        String rawPath = request.relativePath();
        if (WorkspacePathPolicy.isInvalidOrProtectedReadPath(rawPath)) {
            return AgentResponse.blocked(AgentReason.INVALID_PATH);
        }

        ProjectLocation location;
        ReviewSnapshotAccessService.Access reviewAccess = null;
        CapabilityValidationSnapshotAccessService.Access validationAccess = null;
        Path assignedWorktree;
        try {
            location = projectService.locate(root);
            CapabilityValidationSnapshotAccessService.AccessResult validationResolution = validationSnapshotAccessService.resolve(root,
                    request.provider(),
                    request.connectionInstanceId(),
                    request.capabilityRequestHandle(),
                    request.implementationRevision());
            if (validationResolution.denied()) {
                return new AgentResponse(AgentStatus.BLOCKED, AgentReason.POLICY_DENIED, AgentNextAction.RETRY, Map.of("error", validationResolution.error()));
            }
            if (validationResolution.available()) {
                validationAccess = validationResolution.access();
                assignedWorktree = validationAccess.worktreePath();
            } else {
                ReviewSnapshotAccessService.AccessResult reviewResolution = reviewSnapshotAccessService.resolve(root, request.provider(), request.connectionInstanceId());
                if (reviewResolution.denied()) {
                    return new AgentResponse(AgentStatus.BLOCKED, AgentReason.POLICY_DENIED, AgentNextAction.RETRY, Map.of("error", reviewResolution.error()));
                }
                if (reviewResolution.available()) {
                    reviewAccess = reviewResolution.access();
                    assignedWorktree = reviewAccess.worktreePath();
                } else {
                    ReadinessResult readiness = readinessService.assess(location, request.provider(), request.connectionInstanceId());
                    if (!readiness.ready()) {
                        return readiness.response();
                    }
                    assignedWorktree = readiness.worktree();
                }
            }
        } catch (Exception ex) {
            return WorkspaceReadinessService.workspaceNotReady();
        }

        // 2. Relative Path & Traversal Validation
        String resolvedRelative;
        try {
            resolvedRelative = ProjectPathResolver.resolve(assignedWorktree, rawPath);
        } catch (Exception ex) {
            return AgentResponse.blocked(AgentReason.INVALID_PATH);
        }

        // Protected internal path check (.synesis, .codex, .git)
        if (WorkspacePathPolicy.isInvalidOrProtectedReadPath(resolvedRelative)) {
            return AgentResponse.blocked(AgentReason.INVALID_PATH);
        }

        Path targetFile = assignedWorktree.resolve(resolvedRelative).toAbsolutePath().normalize();
        if (!targetFile.startsWith(assignedWorktree)) {
            return AgentResponse.blocked(AgentReason.INVALID_PATH);
        }
        if (!Files.exists(targetFile) && Files.isRegularFile(root.resolve(resolvedRelative))) {
            return WorkspaceReadinessService.workspaceMismatch(root, assignedWorktree);
        }

        // A valid repository-relative target may be intentionally absent in a
        // fresh isolated lane. Report that state as createable rather than
        // misclassifying it as an invalid path; mutation authorization remains
        // enforced by WorkspacePatchService and the active claim epoch.
        if (!Files.exists(targetFile)) {
            Map<String, Object> missing = new LinkedHashMap<>();
            missing.put("path", resolvedRelative);
            missing.put("exists", false);
            missing.put("content", "");
            missing.put("contentHash", "");
            missing.put("truncated", false);
            missing.put("createAllowed", true);
            addReviewMetadata(missing, reviewAccess);
            addValidationMetadata(missing, validationAccess);
            return new AgentResponse(AgentStatus.COMPLETED, null, null, missing);
        }

        // Symlink Escape Check
        try {
            Path canonicalAssigned = assignedWorktree.toRealPath();
            if (!Files.exists(targetFile) || !Files.isRegularFile(targetFile)) {
                return AgentResponse.blocked(AgentReason.INVALID_PATH);
            }
            if (!targetFile.toRealPath().startsWith(canonicalAssigned)) {
                return AgentResponse.blocked(AgentReason.INVALID_PATH);
            }
        } catch (IOException ex) {
            return AgentResponse.blocked(AgentReason.INVALID_PATH);
        }

        // 3. Binary File Check
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(targetFile);
        } catch (IOException ex) {
            return AgentResponse.blocked(AgentReason.INVALID_PATH);
        }

        if (isBinary(bytes)) {
            return AgentResponse.blocked(AgentReason.INVALID_PATH);
        }

        // 4. Logical LF text with raw-byte revision preservation
        final TextFileDocument document;
        try {
            document = TextFileDocument.decode(bytes);
        } catch (IOException ex) {
            return AgentResponse.blocked(AgentReason.INVALID_PATH);
        }
        String fullContent = document.logicalText();
        List<String> lines = fullContent.lines().toList();

        int start = (request.startLine() == null || request.startLine() < 1) ? 1 : request.startLine();
        if (start > lines.size() && !lines.isEmpty()) {
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("path", resolvedRelative);
            res.put("content", "");
            res.put("contentHash", document.revision());
            res.put("truncated", true);
            addReviewMetadata(res, reviewAccess);
            return new AgentResponse(AgentStatus.COMPLETED, null, null, res);
        }

        int end = (request.endLine() == null || request.endLine() > lines.size()) ? lines.size() : request.endLine();
        if (end < start) {
            end = start - 1;
        }

        boolean lineSliced = (start > 1) || (request.endLine() != null && request.endLine() < lines.size());
        String slicedContent;
        if (!lineSliced) {
            slicedContent = fullContent;
        } else {
            StringBuilder sb = new StringBuilder();
            for (int i = start - 1; i < end && i < lines.size(); i++) {
                sb.append(lines.get(i)).append("\n");
            }
            slicedContent = sb.toString();
        }

        int requestedMax = (request.maxBytes() == null || request.maxBytes() <= 0) ? 65536 : Math.min(request.maxBytes(), 65536);
        byte[] slicedBytes = slicedContent.getBytes(StandardCharsets.UTF_8);

        boolean truncated = lineSliced || (slicedBytes.length > requestedMax);
        String finalContent;
        if (slicedBytes.length > requestedMax) {
            finalContent = truncateUtf8(slicedContent, requestedMax);
        } else {
            finalContent = slicedContent;
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("path", resolvedRelative);
        result.put("content", finalContent);
        result.put("contentHash", document.revision());
        result.put("truncated", truncated);
        addReviewMetadata(result, reviewAccess);
        addValidationMetadata(result, validationAccess);

        return new AgentResponse(AgentStatus.COMPLETED, null, null, result);
    }

    // endregion

    // region Helpers

    /**
     * Adds the validation snapshot a read was served from to its result.
     *
     * @param result           the read's result
     * @param validationAccess the validation access, or {@code null} when the read was not a validation
     */
    private static void addValidationMetadata(Map<String, Object> result, CapabilityValidationSnapshotAccessService.Access validationAccess) {
        if (validationAccess == null) {
            return;
        }
        result.put("workspace", "capability_validation_snapshot");
        result.put("capabilityRequestHandle", validationAccess.requestHandle());
        result.put("implementationRevision", validationAccess.revision());
        result.put("implementationCommitSha", validationAccess.commitSha());
    }

    // endregion
}
