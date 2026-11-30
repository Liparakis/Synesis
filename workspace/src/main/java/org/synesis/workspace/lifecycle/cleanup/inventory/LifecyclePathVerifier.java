package org.synesis.workspace.lifecycle.cleanup.inventory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import org.synesis.workspace.lifecycle.ProjectAdministrativeLayout;
import org.synesis.workspace.lifecycle.process.GitProcessRunner;

/**
 * Reusable safety verifier ensuring candidate filesystem paths remain strictly under the allowed external Synesis
 * project workspace root and do not escape via symlinks, junctions, or path traversal.
 *
 * <p>A path is safe only when it lies strictly inside the workspace root, both as written and after resolving links,
 * is not the control checkout or any part of it, is not inside the administrative directory that holds the plans,
 * journals, leases and quarantine, and, when it is a Git worktree, belongs to the control repository. Any failure to
 * prove one of these answers unsafe.</p>
 *
 * @since 1.0
 */
@SuppressWarnings("DuplicatedCode")
public final class LifecyclePathVerifier {

    // region Constants

    /**
     * Reason code of a verified path.
     */
    private static final String PATH_VERIFIED = "path_verified";

    // region Constructors

    /**
     * Creates a path verifier.
     */
    public LifecyclePathVerifier() {
    }

    // region Public methods

    /**
     * Resolves the expected external Synesis workspace root for a control project.
     *
     * @param controlRoot control project root path
     * @return normalized absolute external workspace root path
     * @see ProjectAdministrativeLayout#workspaceRoot(Path)
     */
    public static Path resolveWorkspaceRoot(Path controlRoot) {
        return ProjectAdministrativeLayout.workspaceRoot(controlRoot);
    }

    /**
     * Verifies that a candidate resource path is safe for inspection/planning.
     *
     * @param controlRoot   control project root path
     * @param candidatePath candidate filesystem path
     * @return path verification result
     */
    public PathVerificationResult verifyPath(Path controlRoot, Path candidatePath) {
        Objects.requireNonNull(controlRoot, "controlRoot");
        Objects.requireNonNull(candidatePath, "candidatePath");

        var normControl = controlRoot.toAbsolutePath().normalize();
        var normCandidate = candidatePath.toAbsolutePath().normalize();
        if (normCandidate.startsWith(normControl) || normControl.startsWith(normCandidate)) {
            return unsafe(CleanupReason.CONTROL_CHECKOUT_PROTECTED, normCandidate, null);
        }

        if (normCandidate.getFileName() != null && ".git".equals(normCandidate.getFileName().toString())) {
            return unsafe(CleanupReason.CONTROL_CHECKOUT_PROTECTED, normCandidate, null);
        }

        var workspaceRoot = ProjectAdministrativeLayout.workspaceRoot(normControl);
        // The workspace root itself used to pass, so a plan could name the whole project workspace, admin state included
        if (!isStrictlyInside(normCandidate, workspaceRoot)) {
            return unsafe(CleanupReason.PATH_OUTSIDE_WORKSPACE_ROOT, normCandidate, null);
        }

        if (normCandidate.startsWith(ProjectAdministrativeLayout.adminDirectory(normControl))) {
            return unsafe(CleanupReason.EVENT_LOG_PROTECTED, normCandidate, null);
        }

        try {
            return verifyCanonical(normControl, normCandidate, workspaceRoot);
        } catch (Exception failure) {
            return unsafe(CleanupReason.PATH_IDENTITY_UNVERIFIED, normCandidate, null);
        }
    }

    // region Verification helpers

    /**
     * Repeats the containment checks on real paths, so a link or junction cannot lead out of the workspace or into the
     * control checkout or the administrative directory, then checks a worktree's repository.
     *
     * @param normControl   normalized control root
     * @param normCandidate normalized candidate
     * @param workspaceRoot normalized workspace root
     * @return the verification result
     * @throws IOException if a real path cannot be resolved
     */
    private static PathVerificationResult verifyCanonical(Path normControl, Path normCandidate, Path workspaceRoot) throws IOException {
        var canonicalWorkspace = Files.exists(workspaceRoot) ? workspaceRoot.toRealPath() : workspaceRoot;
        var canonicalCandidate = Files.exists(normCandidate) ? normCandidate.toRealPath() : normCandidate;
        if (!isStrictlyInside(canonicalCandidate, canonicalWorkspace)) {
            return unsafe(CleanupReason.PATH_IDENTITY_UNVERIFIED, normCandidate, null);
        }

        if (canonicalCandidate.startsWith(normControl.toRealPath())) {
            return unsafe(CleanupReason.CONTROL_CHECKOUT_PROTECTED, normCandidate, canonicalCandidate);
        }

        if (canonicalCandidate.startsWith(canonicalWorkspace.resolve(ProjectAdministrativeLayout.adminDirectory(normControl).getFileName()))) {
            return unsafe(CleanupReason.EVENT_LOG_PROTECTED, normCandidate, canonicalCandidate);
        }

        if (Files.isDirectory(normCandidate) && Files.exists(normCandidate.resolve(".git")) && !verifyGitCommonDirectory(normControl, normCandidate)) {
            return unsafe(CleanupReason.GIT_REPOSITORY_MISMATCH, normCandidate, canonicalCandidate);
        }

        return new PathVerificationResult(true, PATH_VERIFIED, normCandidate, canonicalCandidate);
    }

    /**
     * Tells whether a path lies inside a directory and is not the directory itself.
     *
     * @param path      candidate
     * @param directory directory
     * @return whether the path is a strict descendant
     */
    private static boolean isStrictlyInside(Path path, Path directory) {
        return path.startsWith(directory) && !path.equals(directory);
    }

    /**
     * Tells whether a worktree's Git common directory is the control repository's.
     *
     * @param controlRoot  control root
     * @param worktreePath worktree
     * @return whether they share one repository; any failure answers no
     */
    private static boolean verifyGitCommonDirectory(Path controlRoot, Path worktreePath) {
        try {
            var expectedCommon = controlRoot.resolve(commonDirectory(controlRoot)).toAbsolutePath().normalize();
            var actualCommon = worktreePath.resolve(commonDirectory(worktreePath)).toAbsolutePath().normalize();
            var realExpected = Files.exists(expectedCommon) ? expectedCommon.toRealPath() : expectedCommon;
            var realActual = Files.exists(actualCommon) ? actualCommon.toRealPath() : actualCommon;
            return realExpected.equals(realActual);
        } catch (Exception failure) {
            return false;
        }
    }

    /**
     * Asks Git for a checkout's common directory.
     *
     * @param workdir checkout
     * @return the common directory as Git prints it
     * @throws IOException if Git fails
     */
    private static String commonDirectory(Path workdir) throws IOException {
        return GitProcessRunner.run(workdir, "rev-parse", "--git-common-dir").trim();
    }

    /**
     * Builds an unsafe result.
     *
     * @param reason     reason
     * @param normalized normalized candidate
     * @param canonical  real candidate, or {@code null}
     * @return the result
     */
    private static PathVerificationResult unsafe(CleanupReason reason, Path normalized, Path canonical) {
        return new PathVerificationResult(false, reason.code(), normalized, canonical);
    }

    // region Nested types

    /**
     * Result of lifecycle path safety verification.
     *
     * @param safe       {@code true} if path is verified safe under external workspace root
     * @param reasonCode stable reason code
     * @param normalized normalized candidate path
     * @param canonical  canonical real path, or {@code null} if unverified
     */
    public record PathVerificationResult(boolean safe, String reasonCode, Path normalized, Path canonical) {

        /**
         * Validates non-null components.
         */
        public PathVerificationResult {
            Objects.requireNonNull(reasonCode, "reasonCode");
            Objects.requireNonNull(normalized, "normalized");
        }
    }
}
