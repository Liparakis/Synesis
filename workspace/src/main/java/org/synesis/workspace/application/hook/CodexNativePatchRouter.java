package org.synesis.workspace.application.hook;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.application.workspace.WorkspacePathPolicy;
import org.synesis.workspace.application.workspace.mutation.WorkspaceMutationBroker;
import org.synesis.workspace.infrastructure.digest.Sha256;
import org.synesis.workspace.project.ProjectPathResolver;
import org.synesis.workspace.provider.codex.CodexApplyPatchParser;

/**
 * Routes supported Codex native patches through the Synesis mutation broker.
 */
final class CodexNativePatchRouter {

    // region Fields

    /**
     * Reads the files and operations a native patch names.
     */
    private final CodexApplyPatchParser parser = new CodexApplyPatchParser();

    /**
     * Applies each file change under the workspace invariants.
     */
    private final WorkspaceMutationBroker broker = new WorkspaceMutationBroker();

    // endregion

    // region Constructors

    /**
     * Creates a native patch router.
     */
    CodexNativePatchRouter() {
    }

    // endregion

    // region Public methods

    /**
     * Routes one complete Codex patch into the assigned worktree.
     *
     * @param location initialized project location
     * @param binding  provider session binding
     * @param patch    complete Codex apply-patch payload
     * @return route result
     */
    public RouteResult route(ProjectLocation location, ProviderSessionBindingService.Binding binding, String patch) {
        Objects.requireNonNull(location, "location");
        Objects.requireNonNull(binding, "binding");
        CodexApplyPatchParser.ParseResult parsed = parser.parse(patch);
        if (!parsed.valid()) {
            return new RouteResult(false, "Invalid Codex patch: " + parsed.errorMessage());
        }
        if (parsed.changes().stream().anyMatch(change -> change.operation() == CodexApplyPatchParser.Operation.DELETE || change.operation() == CodexApplyPatchParser.Operation.MOVE)) {
            return new RouteResult(false, "Synesis native routing currently supports add/update patches only");
        }
        if (parsed.changes().size() != 1) {
            return new RouteResult(false, "Synesis native routing currently requires one file per patch");
        }
        Path worktree = Path.of(binding.worktreePath()).toAbsolutePath().normalize();
        List<String> lines = Arrays.asList(patch.replace("\r", "").split("\n", -1));
        for (CodexApplyPatchParser.FileChange change : parsed.changes()) {
            String section = section(lines, change.sourcePath());
            String resolvedRelative;
            try {
                resolvedRelative = ProjectPathResolver.resolve(worktree, change.sourcePath());
            } catch (IllegalArgumentException escape) {
                return new RouteResult(false, "Native patch target escapes the assigned worktree");
            }
            if (WorkspacePathPolicy.isProtectedTarget(resolvedRelative)) {
                return new RouteResult(false, "Native patch target is protected by Synesis");
            }
            Path target = worktree.resolve(resolvedRelative).normalize();
            if (!target.startsWith(worktree)) {
                return new RouteResult(false, "Native patch target escapes the assigned worktree");
            }
            try {
                if (!WorkspacePathPolicy.targetResolvesWithinWorktree(worktree, target)) {
                    return new RouteResult(false,
                            "Native patch target escapes the assigned worktree");
                }
                boolean createOnly = change.operation() == CodexApplyPatchParser.Operation.ADD;
                byte[] beforeBytes = null;
                if (!createOnly && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    if (!Files.isRegularFile(target)) {
                        return new RouteResult(false, "Native patch target is not a regular file");
                    }
                    beforeBytes = Files.readAllBytes(target);
                }
                String before = beforeBytes == null ? ""
                        : new String(beforeBytes, StandardCharsets.UTF_8);
                String after = change.operation() == CodexApplyPatchParser.Operation.ADD ? addedContent(section) : updatedContent(before, section);
                WorkspaceMutationBroker.MutationResult result = broker.applyMutation(new WorkspaceMutationBroker.MutationRequest(location,
                        "codex",
                        binding.sessionId(),
                        change.sourcePath(),
                        "apply_patch",
                        after,
                        true,
                        false,
                        beforeBytes == null ? null : Sha256.hex(beforeBytes),
                        createOnly));
                if (!result.success()) {
                    return new RouteResult(false, result.message());
                }
            } catch (Exception failure) {
                return new RouteResult(false, "Could not route native patch: " + failure.getMessage());
            }
        }
        return new RouteResult(true, "Synesis applied the native patch in the assigned worktree; do not retry it natively.");
    }

    // endregion

    // region Helpers

    /**
     * Returns the body of the patch section that changes one file.
     *
     * @param lines the patch's lines
     * @param path  the file
     * @return the section's lines, joined
     * @throws IllegalArgumentException when the patch has no section for the file
     */
    private static String section(List<String> lines, String path) {
        String marker = "*** Update File: " + path;
        String addMarker = "*** Add File: " + path;
        int start = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (marker.equals(lines.get(i)) || addMarker.equals(lines.get(i))) {
                start = i + 1;
                break;
            }
        }
        if (start < 0) {
            throw new IllegalArgumentException("Patch section not found for " + path);
        }
        int end = start;
        while (end < lines.size() && !lines.get(end).startsWith("*** ")) {
            end++;
        }
        return String.join("\n", lines.subList(start, end));
    }

    /**
     * Returns the content of an added file: the section's {@code +} lines.
     *
     * @param section the section
     * @return the new file's content
     */
    private static String addedContent(String section) {
        List<String> result = new ArrayList<>();
        for (String line : section.split("\n", -1)) {
            if (line.startsWith("+")) {
                result.add(line.substring(1));
            }
        }
        return String.join("\n", result);
    }

    /**
     * Applies a section's hunks to a file's content, in order.
     *
     * @param before  the file's current content
     * @param section the section
     * @return the patched content
     * @throws IllegalArgumentException when a hunk's context is not in the file
     */
    private static String updatedContent(String before, String section) {
        List<String> current = new ArrayList<>(Arrays.asList(before.replace("\r", "").split("\n", -1)));
        List<String> oldLines = new ArrayList<>();
        List<String> newLines = new ArrayList<>();
        for (String line : section.split("\n", -1)) {
            if (line.startsWith("@@")) {
                applyHunk(current, oldLines, newLines);
                oldLines.clear();
                newLines.clear();
            } else if (line.startsWith(" ")) {
                String value = line.substring(1);
                oldLines.add(value);
                newLines.add(value);
            } else if (line.startsWith("-")) {
                oldLines.add(line.substring(1));
            } else if (line.startsWith("+")) {
                newLines.add(line.substring(1));
            }
        }
        applyHunk(current, oldLines, newLines);
        return String.join("\n", current);
    }

    /**
     * Replaces the first occurrence of a hunk's old lines with its new lines.
     *
     * @param current  the file's lines, changed in place
     * @param oldLines the hunk's context and removed lines
     * @param newLines the hunk's context and added lines
     * @throws IllegalArgumentException when the old lines are not in the file
     */
    private static void applyHunk(List<String> current, List<String> oldLines, List<String> newLines) {
        if (oldLines.isEmpty() && newLines.isEmpty()) {
            return;
        }
        int index = find(current, oldLines);
        if (index < 0) {
            throw new IllegalArgumentException("Patch context does not match the assigned worktree");
        }
        current.subList(index, index + oldLines.size()).clear();
        current.addAll(index, newLines);
    }

    /**
     * Returns where a run of lines first occurs.
     *
     * @param current the file's lines
     * @param wanted  the run
     * @return its first index, or {@code -1} when absent
     */
    private static int find(List<String> current, List<String> wanted) {
        if (wanted.isEmpty()) {
            return current.size();
        }
        for (int i = 0; i + wanted.size() <= current.size(); i++) {
            if (current.subList(i, i + wanted.size()).equals(wanted)) {
                return i;
            }
        }
        return -1;
    }

    // endregion

    // region Types

    /**
     * Result of a routed native patch.
     *
     * @param handled whether Synesis handled the patch
     * @param message bounded result message
     */
    public record RouteResult(boolean handled, String message) {

        /**
         * Validates the route result.
         */
        public RouteResult {
            Objects.requireNonNull(message, "message");
        }
    }

    // endregion
}
