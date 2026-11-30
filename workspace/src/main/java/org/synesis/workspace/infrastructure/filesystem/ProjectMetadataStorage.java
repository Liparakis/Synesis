package org.synesis.workspace.infrastructure.filesystem;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributeView;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Owns the canonical project-local Synesis metadata root and its local presentation policy.
 *
 * <p>This class deliberately knows nothing about project identity, membership, authorization, Git tracking, or user
 * project files. It only validates or creates {@code .synesis} and best-effort applies the standard Windows Hidden
 * attribute to that directory. Unix-like systems have no additional policy because the leading dot already supplies
 * the intended presentation behavior. No path is ever followed through a link: a project root, metadata root or
 * metadata file that is a link is refused.</p>
 *
 * @since 1.0
 */
public final class ProjectMetadataStorage {

    // region Constants

    /**
     * Canonical project-internal metadata directory name on every platform.
     */
    public static final String DIRECTORY_NAME = ".synesis";

    /**
     * Portable project metadata file name beneath {@link #DIRECTORY_NAME}.
     */
    public static final String PROJECT_METADATA_FILE = "project.json";

    /**
     * Receives the cause of a visibility failure, which is reported to the caller only as a diagnostic code.
     */
    private static final Logger LOGGER = Logger.getLogger(ProjectMetadataStorage.class.getName());

    // endregion

    // region Fields

    /**
     * Applies the platform's presentation policy to a validated metadata root.
     */
    private final VisibilityApplier visibilityApplier;

    // endregion

    // region Constructors

    /**
     * Creates storage using the JDK DOS attribute view when the filesystem provides one.
     */
    public ProjectMetadataStorage() {
        this(ProjectMetadataStorage::applyWindowsVisibility);
    }

    /**
     * Creates storage with a package-local visibility seam for deterministic failure testing.
     *
     * @param visibilityApplier local visibility operation
     */
    ProjectMetadataStorage(VisibilityApplier visibilityApplier) {
        this.visibilityApplier = Objects.requireNonNull(visibilityApplier, "visibilityApplier");
    }

    // endregion

    // region Public methods

    /**
     * Returns the canonical metadata root for a project without creating it.
     *
     * @param projectRoot project directory
     * @return normalized {@code .synesis} path
     */
    public Path root(Path projectRoot) {
        return normalize(projectRoot).resolve(DIRECTORY_NAME);
    }

    /**
     * Creates or validates the metadata root and re-ensures local visibility.
     *
     * <p>Creation and validation failures are real storage failures and are propagated. A visibility-attribute
     * failure is deliberately returned as a diagnostic result so a valid project is not treated as corrupt. The method
     * never follows the metadata-root link and never changes metadata bytes.</p>
     *
     * @param projectRoot project directory
     * @return visibility outcome, including a bounded diagnostic
     * @throws IOException if the project root or metadata root is unsafe or cannot be created or read
     */
    public VisibilityResult ensure(Path projectRoot) throws IOException {
        var normalizedProjectRoot = normalize(projectRoot);
        validateDirectory(normalizedProjectRoot, "project root");
        var metadataRoot = root(normalizedProjectRoot);
        createRoot(metadataRoot);
        validateDirectory(metadataRoot, "metadata root");
        validateMetadataFile(metadataRoot.resolve(PROJECT_METADATA_FILE));
        try {
            return visibilityApplier.apply(metadataRoot);
        } catch (IOException | UnsupportedOperationException | SecurityException failure) {
            LOGGER.log(Level.FINE, "Could not apply project metadata visibility policy: HIDDEN_APPLY_FAILED", failure);
            return new VisibilityResult(false, true, "HIDDEN_APPLY_FAILED");
        }
    }

    // endregion

    // region Package methods

    /**
     * Returns the canonical portable metadata file for a project without creating it.
     *
     * @param projectRoot project directory
     * @return normalized {@code .synesis/project.json} path
     */
    Path projectMetadata(Path projectRoot) {
        return root(projectRoot).resolve(PROJECT_METADATA_FILE);
    }

    // endregion

    // region Validation

    /**
     * Normalizes a project root to an absolute path.
     *
     * @param projectRoot the project directory
     * @return the absolute, normalized path
     */
    private static Path normalize(Path projectRoot) {
        return Objects.requireNonNull(projectRoot, "projectRoot").toAbsolutePath().normalize();
    }

    /**
     * Requires a path to be a real directory, not a link or a special file.
     *
     * @param directory the path to check
     * @param label     what the path is, for the error message
     * @throws IOException when the path is missing or not a safe directory
     */
    private static void validateDirectory(Path directory, String label) throws IOException {
        var attributes = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attributes.isSymbolicLink() || attributes.isOther() || !attributes.isDirectory()) {
            throw new IOException(label + " is not a safe directory");
        }
    }

    /**
     * Requires the metadata file, when it exists, to be a real regular file.
     *
     * @param metadataFile the metadata file path
     * @throws IOException when the file exists but is a link or a special file
     */
    private static void validateMetadataFile(Path metadataFile) throws IOException {
        if (!Files.exists(metadataFile, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }

        var attributes = Files.readAttributes(metadataFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attributes.isSymbolicLink() || attributes.isOther() || !attributes.isRegularFile()) {
            throw new IOException("project metadata file is not a safe regular file");
        }
    }

    /**
     * Creates the metadata root unless something already exists there; what exists is validated by the caller.
     *
     * @param metadataRoot the metadata root path
     * @throws IOException when the directory cannot be created
     */
    private static void createRoot(Path metadataRoot) throws IOException {
        if (Files.exists(metadataRoot, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }

        try {
            Files.createDirectory(metadataRoot);
        } catch (FileAlreadyExistsException race) {
            // The competing creator is validated immediately below
        }
    }

    // endregion

    // region Visibility

    /**
     * Sets the DOS Hidden attribute on the metadata root, where the filesystem has one.
     *
     * @param metadataRoot validated metadata root
     * @return the outcome
     * @throws IOException when the attributes cannot be read or written, or the root is not a safe directory
     */
    private static VisibilityResult applyWindowsVisibility(Path metadataRoot) throws IOException {
        var view = Files.getFileAttributeView(metadataRoot, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (view == null) {
            return new VisibilityResult(false, false, "DOS_HIDDEN_NOT_APPLICABLE");
        }

        var attributes = view.readAttributes();
        if (attributes.isSymbolicLink() || attributes.isOther() || !attributes.isDirectory()) {
            throw new IOException("METADATA_ROOT_NOT_SAFE");
        }

        if (attributes.isHidden()) {
            return new VisibilityResult(true, true, "ALREADY_HIDDEN");
        }

        view.setHidden(true);
        return new VisibilityResult(true, true, "HIDDEN_APPLIED");
    }

    // endregion

    // region Types

    /**
     * Describes the local presentation-policy result without making it part of project identity or authority.
     *
     * @param hidden     whether the directory is known to be hidden
     * @param applicable whether a DOS visibility policy was applicable
     * @param diagnostic bounded result diagnostic
     */
    public record VisibilityResult(boolean hidden, boolean applicable, String diagnostic) {

        /**
         * Validates the diagnostic projection.
         *
         * @throws NullPointerException when the diagnostic is missing
         */
        public VisibilityResult {
            Objects.requireNonNull(diagnostic, "diagnostic");
        }
    }

    /**
     * Minimal test seam for the platform-specific presentation operation.
     */
    @FunctionalInterface
    interface VisibilityApplier {

        /**
         * Applies local directory presentation state.
         *
         * @param metadataRoot validated metadata root
         * @return bounded outcome
         * @throws IOException when the platform operation is unavailable or denied
         */
        VisibilityResult apply(Path metadataRoot) throws IOException;
    }

    // endregion
}
