package org.synesis.workspace.application.provider;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;

import org.synesis.coordination.domain.collaboration.Participant;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.persistence.ProjectAppendLock;
import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.provider.ProviderSessionBindingService.Binding;
import org.synesis.workspace.application.provider.ProviderSessionBindingService.BindingException;
import org.synesis.workspace.application.task.SnapshotArtifactPolicy;
import org.synesis.workspace.lifecycle.process.GitProcessRunner;

import static org.synesis.workspace.application.provider.ProviderBindingFile.read;
import static org.synesis.workspace.application.provider.ProviderBindingFile.write;
import static org.synesis.workspace.application.provider.ProviderSessionCoordinationFacts.atJudgedBase;
import static org.synesis.workspace.application.provider.ProviderSessionCoordinationFacts.hasActiveManagedAttachment;
import static org.synesis.workspace.application.provider.ProviderWorkspaceVerification.verifyWorkspace;
import static org.synesis.workspace.application.provider.ProviderWorktreeAllocation.withWorktree;
import static org.synesis.workspace.application.provider.ProviderWorktreeGitFacts.currentCommit;
import static org.synesis.workspace.application.provider.ProviderWorktreeGitFacts.gitPaths;
import static org.synesis.workspace.application.provider.ProviderWorktreeGitFacts.validCommit;
import static org.synesis.workspace.application.provider.ProviderWorktreeGitFacts.verifyBinding;

/**
 * Decides whether a stored worktree still matches the control checkout and, when the control
 * branch has advanced, replaces it without losing the session or any uncommitted claimed work.
 * The refresh copies only files covered by the session's active claims and re-verifies both
 * worktrees before the binding file is rewritten, so a failure at any step leaves the original
 * binding and worktree untouched and reports {@code WORKSPACE_STALE_DIRTY}. It is separate from
 * {@link ProviderSessionBindingService} because it is the one place that moves user changes
 * between worktrees, which warrants being read and reviewed on its own.
 */
final class ProviderWorkspaceRefresh {

    // region Constants

    /**
     * The most uncommitted claimed content a refresh carries over, so a lane full of build output is refused instead
     * of copied.
     */
    private static final long MAX_CARRIED_BYTES = 16 * 1024 * 1024;

    /**
     * The prefix of a reallocated worktree's suffix.
     */
    private static final String REALLOCATION_PREFIX = "r-";

    /**
     * How many hex characters of a random UUID follow {@link #REALLOCATION_PREFIX}. The derived worktree path stays below
     * Windows' legacy checkout-path limit even when the project contains deep private metadata paths.
     */
    private static final int REALLOCATION_HEX = 12;

    // endregion

    // region Constructors

    /**
     * Not instantiable: every operation is static.
     */
    private ProviderWorkspaceRefresh() {
    }

    // endregion

    // region Package methods

    /**
     * Whether a binding's worktree is still at its recorded base and that base is the one it is judged against.
     *
     * @param location the project
     * @param binding  the binding, or {@code null}
     * @return whether the workspace generation is current; unreadable state answers {@code false}
     */
    static boolean workspaceGenerationFresh(ProjectLocation location, Binding binding) {
        if (binding == null || binding.worktreePath() == null || !validCommit(binding.baseCommit())) {
            return false;
        }

        try {
            var worker = Path.of(binding.worktreePath());
            return Files.isDirectory(worker) && binding.baseCommit().equals(currentCommit(worker)) && atJudgedBase(location, binding, currentCommit(location.root()));
        } catch (Exception failure) {
            return false;
        }
    }

    /**
     * Whether the control branch moved past the binding's base while the worker has no private committed delta to lose:
     * it is still at its base, or already contains the control head.
     *
     * @param location the project
     * @param binding  the binding, or {@code null}
     * @return whether the worktree can be moved forward without loss
     */
    static boolean controlAdvancedWithoutUnintegratedWorkerWork(ProjectLocation location, Binding binding) {
        if (binding == null || binding.worktreePath() == null || !validCommit(binding.baseCommit())) {
            return false;
        }

        try {
            var controlHead = currentCommit(location.root());
            var workerHead = currentCommit(Path.of(binding.worktreePath()));
            // A clean worker that already contains the control head has no private committed delta to discard. Preserve its
            // session identity just as for an untouched worker; replacing the binding would strand any durable
            // collaboration intent on the previous participant
            return validCommit(controlHead) && validCommit(workerHead) && !binding.baseCommit().equals(controlHead) && (binding.baseCommit().equals(workerHead) || controlHead.equals(workerHead));
        } catch (Exception failure) {
            return false;
        }
    }

    /**
     * Gives the same session a fresh worktree at the current control head.
     *
     * @param location the project
     * @param binding  the binding
     * @return the binding with its new worktree, or with an allocation failure recorded
     */
    static Binding reallocatePreservingSession(ProjectLocation location, Binding binding) {
        var suffix = REALLOCATION_PREFIX + UUID.randomUUID().toString().replace("-", "").substring(0, REALLOCATION_HEX);
        var replacement = binding.withoutWorktree(location.root().toString(), currentCommit(location.root()), "UNASSIGNED", "WORKSPACE_REBOUND");
        return withWorktree(location, replacement, suffix);
    }

    /**
     * Moves a stale worktree's uncommitted claimed work into a fresh worktree at the control head, keeping the session
     * and its claims. Every check is repeated under the project append lock, and the binding is rewritten only once both
     * worktrees verify and the copied content matches.
     *
     * @param service     the binding service, for the terminal fence
     * @param location    the project
     * @param binding     the stale binding
     * @param bindingPath its file
     * @return the refreshed binding, or the current one when another refresh already moved it
     * @throws Exception {@code WORKSPACE_STALE_DIRTY} when any check fails, or when state cannot be read
     */
    static Binding refreshClaimedDirtyWorkspace(ProviderSessionBindingService service, ProjectLocation location, Binding binding, Path bindingPath) throws Exception {
        var coordination = location.coordinationDirectory();
        // The same lock fences claim transitions and peer integration while the new worktree is prepared. The old
        // worktree remains intact even after publication
        try (var lock = ProjectAppendLock.acquire(coordination)) {
            if (!lock.isHeld()) {
                throw staleDirty();
            }

            var current = read(bindingPath);
            if (!current.sessionId().equals(binding.sessionId()) || current.state() != ProviderBindingStatus.BOUND || service.isSessionTerminal(location, current.sessionId())) {
                throw staleDirty();
            }

            if (!current.worktreePath().equals(binding.worktreePath())) {
                if (!workspaceGenerationFresh(location, current)) {
                    throw staleDirty();
                }

                return verifyBinding(location.root(), current);
            }

            var source = Path.of(current.worktreePath());
            if (hasActiveManagedAttachment(location, current) || !verifyWorkspace(location, current, source, false, false).verified() || !controlAdvancedWithoutUnintegratedWorkerWork(location, current)
                    || !current.baseCommit().equals(currentCommit(source))) {
                throw staleDirty();
            }
            var projection = location.openCoordinationStore().collaborationProjection();
            var participant = WorkspaceCollaborationService.participantHandle(current.sessionId());
            if (projection.participantState(participant).filter(state -> state == Participant.State.ACTIVE).isEmpty()) {
                throw staleDirty();
            }

            var claims = projection.activeIntents().stream()
                    .filter(intent -> intent.projectId().equals(location.projectId()) && intent.provider().equals(current.provider()) && intent.participant().equals(participant)
                            && intent.status() == WorkIntent.Status.ANNOUNCED).flatMap(intent -> intent.selectors().stream()).toList();
            var controlHead = currentCommit(location.root());
            if (!GitProcessRunner.isAncestor(location.root(), current.baseCommit(), controlHead)) {
                throw staleDirty();
            }

            var peerChanges = gitPaths(location.root(), "diff", "--name-only", "--no-renames", "-z", current.baseCommit(), controlHead, "--");
            if (claims.isEmpty() || peerChanges.stream().anyMatch(path -> claims.stream().anyMatch(claim -> claim.overlaps(ResourceSelector.pathExact(path))))) {
                throw staleDirty();
            }

            var changes = claimedDirtyContents(source, claims);
            var replacement = reallocatePreservingSession(location, current);
            var target = Path.of(replacement.worktreePath());
            if (!controlHead.equals(replacement.baseCommit()) || !verifyWorkspace(location, replacement, target).verified()) {
                throw staleDirty();
            }

            for (var change : changes.entrySet()) {
                var destination = safeRefreshPath(target, change.getKey());
                if (change.getValue() == null) {
                    Files.deleteIfExists(destination);
                } else {
                    Files.createDirectories(destination.getParent());
                    Files.copy(safeRefreshPath(source, change.getKey()), destination, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                    if (!Arrays.equals(change.getValue(), Files.readAllBytes(destination))) {
                        throw staleDirty();
                    }
                }
            }
            var rechecked = claimedDirtyContents(source, claims);
            if (!changes.keySet().equals(rechecked.keySet()) || changes.entrySet().stream().anyMatch(change -> !Arrays.equals(change.getValue(), rechecked.get(change.getKey())))
                    || !verifyWorkspace(location, replacement, target).verified() || !verifyWorkspace(location, current, source, false, false).verified()) {
                throw staleDirty();
            }
            // Before this atomic write a retry uses the untouched original; afterwards it uses the fully prepared
            // replacement, with the same session and claims
            write(bindingPath, replacement.touch());
            return replacement;
        }
    }

    // endregion

    // region Helpers

    /**
     * Reads every uncommitted change of a worktree, refusing one outside the claims, a staged change, a non-regular
     * file, or more than {@link #MAX_CARRIED_BYTES} in all.
     *
     * @param source the worktree
     * @param claims the session's claims
     * @return the content of each changed path, {@code null} for a deletion, in path order
     * @throws Exception {@code WORKSPACE_STALE_DIRTY} when the changes cannot be carried over safely
     */
    private static Map<String, byte[]> claimedDirtyContents(Path source, List<ResourceSelector> claims) throws Exception {
        // An index-only edit needs its own replay semantics, so it is refused rather than discarded
        if (!gitPaths(source, "diff", "--cached", "--name-only", "-z", "--").isEmpty()) {
            throw staleDirty();
        }

        var paths = new TreeSet<>(gitPaths(source, "diff", "--name-only", "--no-renames", "-z", "HEAD", "--"));
        paths.addAll(gitPaths(source, "ls-files", "--others", "--exclude-standard", "-z"));
        var artifacts = new SnapshotArtifactPolicy().classify(List.copyOf(paths));
        if (!artifacts.valid()) {
            throw staleDirty();
        }

        var contents = new LinkedHashMap<String, byte[]>();
        long bytes = 0;
        for (var path : paths) {
            if (artifacts.allowedArtifacts().contains(path)) {
                continue;
            }

            if (claims.stream().noneMatch(claim -> claim.overlaps(ResourceSelector.pathExact(path)))) {
                throw staleDirty();
            }

            var file = safeRefreshPath(source, path);
            byte[] content = null;
            if (Files.exists(file)) {
                if (!Files.isRegularFile(file) || (bytes += Files.size(file)) > MAX_CARRIED_BYTES) {
                    throw staleDirty();
                }

                content = Files.readAllBytes(file);
            }
            contents.put(path, content);
        }
        return contents;
    }

    /**
     * Resolves a repository-relative path inside a worktree, refusing traversal and any link on the way.
     *
     * @param root     the worktree
     * @param relative the path
     * @return the resolved path
     * @throws Exception {@code WORKSPACE_STALE_DIRTY} when the path leaves the worktree
     */
    private static Path safeRefreshPath(Path root, String relative) throws Exception {
        var path = root.resolve(relative).normalize();
        if (!path.startsWith(root) || path.equals(root)) {
            throw staleDirty();
        }

        for (Path part = path; !part.equals(root); part = part.getParent()) {
            if (Files.isSymbolicLink(part) || (Files.exists(part) && !part.toRealPath().startsWith(root.toRealPath()))) {
                throw staleDirty();
            }
        }
        return path;
    }

    /**
     * The refusal of every refresh that cannot keep the uncommitted work safe.
     *
     * @return the failure
     */
    private static BindingException staleDirty() {
        return new BindingException("WORKSPACE_STALE_DIRTY", "Stored provider workspace cannot be refreshed without risking uncommitted work");
    }

    // endregion
}
