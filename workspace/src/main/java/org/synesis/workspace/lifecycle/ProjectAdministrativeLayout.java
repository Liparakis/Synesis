package org.synesis.workspace.lifecycle;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Names and locates the per-project administrative directory that cleanup, reconciliation, repair,
 * and session leases keep outside the control checkout under
 * {@code %LOCALAPPDATA%\Synesis\workspaces\<project-id>\admin}.
 *
 * <p>The directory and file names below are persisted layout: renaming one orphans the state
 * already written by earlier runs.</p>
 *
 * <p>The project id comes from {@code .synesis/project.json}, a committed file anyone with push access can edit, and
 * every cleanup, quarantine and repair path is built under the directory it names. So it is accepted only as one plain
 * path segment; an id that would leave the workspaces directory is refused rather than followed.</p>
 *
 * @since 1.0
 */
public final class ProjectAdministrativeLayout {

    // region Constants

    /**
     * Project id used when the control checkout has no readable {@code .synesis/project.json}.
     */
    private static final String DEFAULT_PROJECT_ID = "default-project";

    /**
     * The JSON key the project id is read from.
     */
    private static final String PROJECT_ID_KEY = "\"projectId\"";

    /**
     * One plain path segment: what a project id must be before it names a directory.
     */
    private static final Pattern SAFE_SEGMENT = Pattern.compile("[A-Za-z0-9._-]+");

    // region Constructors

    /**
     * Prevents instantiation of this static utility.
     */
    private ProjectAdministrativeLayout() {
    }

    // region Workspace root

    /**
     * Resolves the expected external Synesis workspace root for a control project.
     *
     * @param controlRoot control project root path
     * @return normalized absolute external workspace root path
     * @throws IllegalStateException if the project file names an id that is not one plain path segment
     */
    public static Path workspaceRoot(Path controlRoot) {
        Objects.requireNonNull(controlRoot, "controlRoot");
        var projectId = resolveProjectId(controlRoot);
        var base = System.getenv("LOCALAPPDATA");
        if (base == null || base.isBlank()) {
            base = Path.of(System.getProperty("user.home"), ".synesis").toString();
        }

        return Path.of(base, "Synesis", "workspaces", projectId).toAbsolutePath().normalize();
    }

    /**
     * Reads the project id from the control checkout's project file without a JSON parser, as earlier builds did, and
     * refuses an id that is not one plain path segment.
     *
     * <p>Every reader of the id shares this method, so a path-shaped id is refused the same way whether it would name
     * a directory or only feed a digest.</p>
     *
     * @param controlRoot control project root path
     * @return the project id, or empty when the file is missing, unreadable or names none
     * @throws IllegalStateException if the id is not one plain path segment
     */
    public static Optional<String> projectId(Path controlRoot) {
        var projectFile = Objects.requireNonNull(controlRoot, "controlRoot").resolve(".synesis/project.json");
        var projectId = readProjectId(projectFile);
        // An id such as "../../elsewhere" used to move every administrative path, and so every cleanup, out of the workspaces directory
        if (projectId.isPresent() && (!SAFE_SEGMENT.matcher(projectId.get()).matches() || projectId.get().equals(".") || projectId.get().equals(".."))) {
            throw new IllegalStateException("Invalid projectId in " + projectFile + ": " + projectId.get() + ", expected one path segment of letters, digits, '.', '_' or '-'");
        }

        return projectId;
    }

    /**
     * Reads the project id from the control checkout's project file.
     *
     * @param controlRoot control project root path
     * @return the project id, or {@value #DEFAULT_PROJECT_ID} when the file is missing or names none
     * @throws IllegalStateException if the id is not one plain path segment
     */
    private static String resolveProjectId(Path controlRoot) {
        return projectId(controlRoot).orElse(DEFAULT_PROJECT_ID);
    }

    /**
     * Reads the {@code projectId} string from a project file.
     *
     * @param projectFile project file
     * @return the id, or empty when the file is missing, unreadable or names none
     */
    private static Optional<String> readProjectId(Path projectFile) {
        if (!Files.exists(projectFile)) {
            return Optional.empty();
        }

        try {
            var content = Files.readString(projectFile);
            var key = content.indexOf(PROJECT_ID_KEY);
            if (key == -1) {
                return Optional.empty();
            }

            var colon = content.indexOf(':', key);
            var open = content.indexOf('"', colon + 1);
            var close = content.indexOf('"', open + 1);
            if (colon != -1 && open != -1 && close != -1) {
                return Optional.of(content.substring(open + 1, close));
            }
        } catch (Exception unreadable) {
            // An unreadable project file reads as no project file, as it always has
        }

        return Optional.empty();
    }

    // region Administrative paths

    /**
     * Resolves the administrative directory of a control project.
     *
     * @param controlRoot control project root path
     * @return administrative directory
     */
    public static Path adminDirectory(Path controlRoot) {
        return workspaceRoot(controlRoot).resolve("admin");
    }

    /**
     * Resolves the directory holding persisted cleanup plans.
     *
     * @param controlRoot control project root path
     * @return cleanup plans directory
     */
    public static Path cleanupPlans(Path controlRoot) {
        return adminDirectory(controlRoot).resolve("cleanup-plans");
    }

    /**
     * Resolves the directory holding cleanup execution journals.
     *
     * @param controlRoot control project root path
     * @return cleanup executions directory
     */
    public static Path cleanupExecutions(Path controlRoot) {
        return adminDirectory(controlRoot).resolve("cleanup-executions");
    }

    /**
     * Resolves the lock file held while a cleanup plan executes.
     *
     * @param controlRoot control project root path
     * @return cleanup execution lock file
     */
    public static Path cleanupExecutionLock(Path controlRoot) {
        return adminDirectory(controlRoot).resolve("cleanup-execution.lock");
    }

    /**
     * Resolves the directory holding the resources a cleanup moved aside.
     *
     * @param controlRoot control project root path
     * @return quarantine directory
     */
    public static Path quarantine(Path controlRoot) {
        return adminDirectory(controlRoot).resolve("quarantine");
    }

    /**
     * Resolves the directory holding persisted reconciliation plans.
     *
     * @param controlRoot control project root path
     * @return reconciliation plans directory
     */
    public static Path reconciliationPlans(Path controlRoot) {
        return adminDirectory(controlRoot).resolve("reconciliation-plans");
    }

    /**
     * Resolves the directory holding reconciliation execution journals.
     *
     * @param controlRoot control project root path
     * @return reconciliation executions directory
     */
    public static Path reconciliationExecutions(Path controlRoot) {
        return adminDirectory(controlRoot).resolve("reconciliation-executions");
    }

    /**
     * Resolves the lock file held while a reconciliation plan executes.
     *
     * @param controlRoot control project root path
     * @return reconciliation execution lock file
     */
    public static Path reconciliationExecutionLock(Path controlRoot) {
        return adminDirectory(controlRoot).resolve("reconciliation-execution.lock");
    }

    /**
     * Resolves the directory holding persisted repair plans.
     *
     * @param controlRoot control project root path
     * @return repair plans directory
     */
    public static Path repairPlans(Path controlRoot) {
        return adminDirectory(controlRoot).resolve("repair-plans");
    }

    /**
     * Resolves the directory holding repair execution journals.
     *
     * @param controlRoot control project root path
     * @return repair executions directory
     */
    public static Path repairExecutions(Path controlRoot) {
        return adminDirectory(controlRoot).resolve("repair-executions");
    }

    /**
     * Resolves the lock file held while a repair plan executes.
     *
     * @param controlRoot control project root path
     * @return repair execution lock file
     */
    public static Path repairExecutionLock(Path controlRoot) {
        return adminDirectory(controlRoot).resolve("repair-execution.lock");
    }

    /**
     * Resolves the directory holding the backups taken by one repair execution.
     *
     * @param controlRoot control project root path
     * @param executionId repair execution identifier
     * @return backup directory of that execution
     */
    public static Path repairBackups(Path controlRoot, String executionId) {
        return adminDirectory(controlRoot).resolve("repair-backups").resolve(executionId);
    }

    /**
     * Resolves the directory holding session leases.
     *
     * @param controlRoot control project root path
     * @return session leases directory
     */
    public static Path sessionLeases(Path controlRoot) {
        return adminDirectory(controlRoot).resolve("session-leases");
    }

    /**
     * Resolves the directory holding one file per participant with the time of its latest verified call.
     *
     * @param controlRoot control project root path
     * @return participant activity directory
     */
    public static Path participantActivity(Path controlRoot) {
        return adminDirectory(controlRoot).resolve("participant-activity");
    }
}
