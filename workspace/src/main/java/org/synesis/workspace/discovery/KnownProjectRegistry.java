package org.synesis.workspace.discovery;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.synesis.workspace.application.project.ProjectIdentity;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.infrastructure.filesystem.AtomicFiles;
import org.synesis.workspace.infrastructure.filesystem.BoundedFileLock;
import org.synesis.workspace.infrastructure.json.JsonFields;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.lifecycle.AdministrativeStateLocator;

/**
 * Persists the installation-local index of Synesis projects observed through
 * validated Synesis lifecycle paths.
 *
 * <p>This registry is discovery metadata only. It does not own a project
 * runtime, cache project-local coordination state, scan the filesystem, or
 * persist liveness. Instances are safe for independent CLI, UI, and MCP
 * processes because updates use a bounded file lock and atomic replacement.
 * The supplied {@link ProjectApplicationService} remains the authority for
 * validating a remembered project identity.</p>
 *
 * @since 1.0
 */
public final class KnownProjectRegistry {

    // region Constants

    /**
     * Current registry document schema.
     */
    public static final int SCHEMA_VERSION = 1;

    /**
     * Maximum number of remembered local project records.
     */
    static final int MAX_PROJECTS = 256;

    /**
     * Maximum registry document size in UTF-8 bytes.
     */
    public static final int MAX_BYTES = 1_048_576;

    /**
     * The directory of the registry, under the application state root.
     */
    private static final String PROJECTS_DIRECTORY = "projects";

    /**
     * The registry file.
     */
    private static final String REGISTRY_FILE = "registry.json";

    /**
     * The file locked while the registry is read or written.
     */
    private static final String LOCK_FILE = "registry.lock";

    /**
     * Longest wait for another process to release the registry file lock. Every holder only reads or rewrites one
     * small file, so a longer wait means a stuck process, and failing tells the user instead of hanging the command.
     */
    static final Duration LOCK_TIMEOUT = Duration.ofSeconds(10);

    /**
     * One lock per registry lock file for the threads of this process. A file lock belongs to the
     * whole process: a second thread asking for it is refused outright instead of made to wait, so
     * threads queue here first and only one of them ever asks for the file lock.
     */
    private static final java.util.concurrent.ConcurrentHashMap<Path, java.util.concurrent.locks.ReentrantLock> PROCESS_LOCKS = new java.util.concurrent.ConcurrentHashMap<>();

    // endregion

    // region Fields

    /**
     * The registry file this instance reads and writes.
     */
    private final Path registryFile;

    /**
     * The lock file beside it.
     */
    private final Path lockFile;

    /**
     * Validates the projects the registry names.
     */
    private final ProjectApplicationService projectService;

    // endregion

    // region Constructors

    /**
     * Creates a registry at the existing host-level Synesis state location.
     */
    public KnownProjectRegistry() {
        this(defaultFile(), new ProjectApplicationService());
    }

    /**
     * Creates a registry at an explicit file, primarily for isolated tests.
     *
     * @param registryFile registry JSON file
     */
    public KnownProjectRegistry(Path registryFile) {
        this(registryFile, new ProjectApplicationService());
    }

    /**
     * Creates a registry with explicit storage and identity validation services.
     *
     * @param registryFile   registry JSON file
     * @param projectService existing project identity authority
     */
    public KnownProjectRegistry(Path registryFile, ProjectApplicationService projectService) {
        this.registryFile = normalize(Objects.requireNonNull(registryFile, "registry file"));
        this.lockFile = this.registryFile.resolveSibling(LOCK_FILE);
        this.projectService = Objects.requireNonNull(projectService, "project service");
    }

    // endregion

    // region Public methods

    /**
     * Returns the files recording a project in the default registry writes: the registry and the lock file it takes beside it.
     * {@code synesis init} names them among the files it wrote.
     *
     * @return the registry file and its lock file
     */
    public static java.util.List<Path> defaultWrittenFiles() {
        return java.util.List.of(defaultFile(), defaultFile().resolveSibling(LOCK_FILE));
    }

    /**
     * Records one already validated project observation.
     *
     * <p>Observation is idempotent for the same project identity and normalized
     * path. Multiple paths may represent one logical project. A path already
     * belonging to another identity is rejected rather than silently merged.</p>
     *
     * @param location validated Synesis project location
     * @throws RegistryException if identity validation or durable persistence fails
     */
    public void observe(ProjectLocation location) throws RegistryException {
        Objects.requireNonNull(location, "location");
        if (InstallationHome.is(location.root())) {
            return; // the installation's own workspace is not a project the user knows
        }
        ProjectLocation validated = validate(location.root());
        if (!validated.identity().matches(location.identity())) {
            throw new RegistryException("IDENTITY_MISMATCH", "observed project identity does not match the supplied location");
        }
        Path root = normalize(validated.root());
        Instant observedAt = Instant.now();
        locked(() -> {
            List<Entry> entries = readEntries();
            Entry byIdentityAndPath = entries.stream().filter(entry -> entry.projectId().equals(validated.projectId()) && entry.path().equals(root)).findFirst().orElse(null);
            Entry byPath = entries.stream().filter(entry -> entry.path().equals(root)).findFirst().orElse(null);
            boolean conflictingIdentity = entries.stream().anyMatch(entry -> entry.projectId().equals(validated.projectId()) && !entry.identity().matches(validated.identity()));
            if (conflictingIdentity) {
                throw new RegistryException("IDENTITY_MISMATCH", "remembered project identity conflicts with the canonical identity");
            }
            if (byPath != null && !byPath.projectId().equals(validated.projectId())) {
                throw new RegistryException("IDENTITY_MISMATCH", "remembered path belongs to another project identity");
            }
            if (byIdentityAndPath == null) {
                if (entries.size() >= MAX_PROJECTS) {
                    // The bound exists to cap the document, not to remember deleted
                    // projects forever: a full registry of vanished directories must
                    // not refuse a live one. Entries are only reclaimed under pressure
                    // so a briefly unmounted project is not forgotten casually.
                    entries.removeIf(entry -> !Files.isDirectory(entry.path()));
                }
                if (entries.size() >= MAX_PROJECTS) {
                    throw new RegistryException("REGISTRY_FULL", "known project limit reached");
                }
                entries.add(new Entry(validated.projectId(), root, validated.createdAt(), observedAt, observedAt));
            } else {
                int index = entries.indexOf(byIdentityAndPath);
                entries.set(index, new Entry(byIdentityAndPath.projectId(), byIdentityAndPath.path(), byIdentityAndPath.createdAt(), byIdentityAndPath.firstObservedAt(), observedAt));
            }
            writeEntries(entries);
            return null;
        });
    }

    /**
     * Validates and remembers an existing Synesis project directory.
     *
     * @param root project directory to register
     * @return the durable discovery view after registration
     * @throws RegistryException if the directory is not an initialized Synesis
     *                           project or the registry cannot be updated
     */
    public ProjectView register(Path root) throws RegistryException {
        ProjectLocation location = validate(Objects.requireNonNull(root, "project root"));
        observe(location);
        return projects().stream().filter(project -> project.projectId().equals(location.projectId()) && project.path().equals(location.root())).findFirst()
                .orElseThrow(() -> new RegistryException("REGISTRY_PERSISTENCE_FAILED", "registered project is missing from the registry"));
    }

    /**
     * Removes one project from this installation's discovery registry.
     *
     * <p>This operation never touches the project directory or its local
     * Synesis state.</p>
     *
     * @param projectId stable project identity to remove
     * @return {@code true} when an entry was removed, otherwise {@code false}
     * @throws RegistryException if the registry cannot be read or persisted
     */
    public boolean remove(UUID projectId) throws RegistryException {
        return !removeAll(Set.of(Objects.requireNonNull(projectId, "project ID"))).isEmpty();
    }

    /**
     * Removes several projects from this installation's discovery registry in one durable write:
     * either every named project that was present is gone, or the registry is unchanged.
     *
     * <p>This operation never touches a project directory or its local Synesis state.</p>
     *
     * @param projectIds stable project identities to remove
     * @return the identities that were present and are now removed
     * @throws RegistryException if the registry cannot be read or persisted
     */
    public Set<UUID> removeAll(Set<UUID> projectIds) throws RegistryException {
        Set<UUID> requested = Set.copyOf(Objects.requireNonNull(projectIds, "project IDs"));
        return locked(() -> {
            List<Entry> entries = readEntries();
            Set<UUID> removed = new LinkedHashSet<>();
            for (Entry entry : entries) {
                if (requested.contains(entry.projectId())) {
                    removed.add(entry.projectId());
                }
            }
            entries.removeIf(entry -> removed.contains(entry.projectId()));
            if (!removed.isEmpty()) {
                writeEntries(entries);
            }
            return Set.copyOf(removed);
        });
    }

    /**
     * Reads known projects without claiming any runtime is live.
     *
     * @return immutable discovery views
     * @throws RegistryException if the registry cannot be read or validated
     */
    public List<ProjectView> projects() throws RegistryException {
        return projects(Set.of());
    }

    /**
     * Reads known projects and marks only the explicitly owned live identities
     * as live for this response.
     *
     * @param liveProjectIds project identities served by the current process
     * @return immutable discovery views with process-local status
     * @throws RegistryException if the registry cannot be read or validated
     */
    public List<ProjectView> projects(Set<UUID> liveProjectIds) throws RegistryException {
        Objects.requireNonNull(liveProjectIds, "live project IDs");
        if (liveProjectIds.stream().anyMatch(Objects::isNull)) {
            throw new NullPointerException("live project IDs contains null");
        }
        return locked(() -> readEntries().stream().sorted(Comparator.comparing(Entry::projectId).thenComparing(Entry::path)).map(entry -> view(entry, liveProjectIds, Set.of())).toList());
    }

    /**
     * Reads known projects and marks only the explicitly owned replica paths as live.
     *
     * <p>This path-aware form prevents two local replicas of one logical project
     * from both being reported as live merely because they share a ProjectId.</p>
     *
     * @param liveReplicaPaths normalized local replica roots owned by the current process
     * @return immutable discovery views with path-local status
     * @throws RegistryException if the registry cannot be read or validated
     */
    public List<ProjectView> projectsForReplicas(Set<Path> liveReplicaPaths) throws RegistryException {
        Objects.requireNonNull(liveReplicaPaths, "live replica paths");
        Set<Path> normalizedPaths = liveReplicaPaths.stream().map(path -> normalize(Objects.requireNonNull(path, "live replica path"))).collect(java.util.stream.Collectors.toUnmodifiableSet());
        return locked(() -> readEntries().stream().sorted(Comparator.comparing(Entry::projectId).thenComparing(Entry::path)).map(entry -> view(entry, Set.of(), normalizedPaths)).toList());
    }

    // endregion

    // region Package methods

    /**
     * Returns the default installation-local registry file.
     *
     * @return registry file below the existing Synesis application state root
     */
    static Path defaultFile() {
        return AdministrativeStateLocator.applicationStateRoot().resolve(PROJECTS_DIRECTORY).resolve(REGISTRY_FILE).toAbsolutePath().normalize();
    }

    /**
     * Returns the registry file used by this instance.
     *
     * @return normalized registry file
     */
    Path registryFile() {
        return registryFile;
    }

    // endregion

    // region Helpers

    /**
     * Builds the view of one entry, with its status.
     *
     * @param entry            the entry
     * @param liveProjectIds   the projects with a live copy
     * @param liveReplicaPaths the folders of live copies
     * @return the view
     */
    private ProjectView view(Entry entry, Set<UUID> liveProjectIds, Set<Path> liveReplicaPaths) {
        Status status;
        if (!Files.isDirectory(entry.path())) {
            status = Status.UNAVAILABLE;
        } else {
            try {
                ProjectLocation current = projectService.require(entry.path());
                if (!entry.identity().matches(current.identity())) {
                    status = Status.IDENTITY_MISMATCH;
                } else {
                    status = liveReplicaPaths.contains(entry.path()) || (liveReplicaPaths.isEmpty() && liveProjectIds.contains(entry.projectId())) ? Status.LIVE : Status.INACTIVE;
                }
            } catch (ProjectApplicationService.ProjectApplicationException unavailable) {
                status = unavailable.code().equals("MALFORMED") ? Status.IDENTITY_MISMATCH : Status.UNAVAILABLE;
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
        return new ProjectView(entry.projectId(), entry.path(), entry.createdAt(), entry.firstObservedAt(), entry.lastObservedAt(), status);
    }

    /**
     * Opens a folder as a project.
     *
     * @param root the folder
     * @return the project
     * @throws RegistryException when it is not an initialized project
     */
    private ProjectLocation validate(Path root) throws RegistryException {
        try {
            return projectService.require(root);
        } catch (ProjectApplicationService.ProjectApplicationException failure) {
            throw new RegistryException(failure.code(), failure.getMessage(), failure);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Reads the registry, bounded in size; a missing file reads as empty.
     *
     * @return the entries
     * @throws RegistryException when the file is malformed or unreadable
     */
    private List<Entry> readEntries() throws RegistryException {
        if (Files.notExists(registryFile)) {
            return new ArrayList<>();
        }
        try {
            byte[] bytes = Files.readAllBytes(registryFile);
            if (bytes.length == 0 || bytes.length > MAX_BYTES) {
                throw new IOException("registry exceeds size bound");
            }
            Object parsed = ProviderJson.parse(new String(bytes, StandardCharsets.UTF_8));
            if (!(parsed instanceof Map<?, ?> raw)) {
                throw new IOException("registry root must be an object");
            }
            Map<String, Object> document = ProviderJson.stringKeyedObject(raw);
            if (integer(document.get("schemaVersion")) != SCHEMA_VERSION) {
                throw new IOException("unsupported registry schema");
            }
            Object rawProjects = document.get("projects");
            if (!(rawProjects instanceof List<?> list) || list.size() > MAX_PROJECTS) {
                throw new IOException("invalid project list");
            }
            List<Entry> entries = new ArrayList<>();
            Set<String> identityPaths = new LinkedHashSet<>();
            Set<Path> paths = new LinkedHashSet<>();
            Map<UUID, Instant> projectCreationTimes = new LinkedHashMap<>();
            for (Object rawEntry : list) {
                if (!(rawEntry instanceof Map<?, ?> map)) {
                    throw new IOException("project entry must be an object");
                }
                Map<String, Object> value = ProviderJson.stringKeyedObject(map);
                if (!value.keySet().equals(Set.of("projectId", "path", "createdAt", "firstObservedAt", "lastObservedAt"))) {
                    throw new IOException("unsupported project registry field");
                }
                var entry = new Entry(UUID.fromString(text(value, "projectId")),
                        normalize(Path.of(text(value, "path"))),
                        Instant.parse(text(value, "createdAt")),
                        Instant.parse(text(value, "firstObservedAt")),
                        Instant.parse(text(value, "lastObservedAt")));
                Instant priorCreatedAt = projectCreationTimes.putIfAbsent(entry.projectId(), entry.createdAt());
                if (priorCreatedAt != null && !priorCreatedAt.equals(entry.createdAt())) {
                    throw new IOException("conflicting project identity material");
                }
                String identityPath = entry.projectId() + "\n" + entry.path();
                if (!identityPaths.add(identityPath) || !paths.add(entry.path()) || entry.firstObservedAt().isAfter(entry.lastObservedAt())) {
                    throw new IOException("duplicate or invalid project registry entry");
                }
                entries.add(entry);
            }
            return entries;
        } catch (Exception failure) {
            throw new RegistryException("REGISTRY_MALFORMED", "known project registry is malformed", failure);
        }
    }

    /**
     * Writes the registry atomically, sorted, within its size bound.
     *
     * @param entries the entries
     * @throws RegistryException when it is too large or cannot be written
     */
    private void writeEntries(List<Entry> entries) throws RegistryException {
        List<Map<String, Object>> projects = entries.stream().sorted(Comparator.comparing(Entry::projectId).thenComparing(Entry::path)).map(entry -> {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("projectId", entry.projectId().toString());
            value.put("path", entry.path().toString());
            value.put("createdAt", entry.createdAt().toString());
            value.put("firstObservedAt", entry.firstObservedAt().toString());
            value.put("lastObservedAt", entry.lastObservedAt().toString());
            return value;
        }).toList();
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("schemaVersion", SCHEMA_VERSION);
        document.put("projects", projects);
        byte[] bytes = (ProviderJson.write(document) + System.lineSeparator()).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) {
            throw new RegistryException("REGISTRY_FULL", "known project registry exceeds size bound");
        }
        Path parent = registryFile.getParent();
        try {
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path temporary = registryFile.resolveSibling(REGISTRY_FILE + ".tmp-" + UUID.randomUUID());
            try {
                Files.write(temporary, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                AtomicFiles.replaceFromTemporary(temporary, registryFile);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException failure) {
            throw new RegistryException("REGISTRY_PERSISTENCE_FAILED", "could not persist known project registry", failure);
        }
    }

    /**
     * Runs an operation under this process's lock for the registry and then the file lock shared with other processes.
     *
     * @param operation the operation
     * @param <T>       the result type
     * @return the operation's result
     * @throws RegistryException when a lock cannot be taken or the operation fails
     */
    private <T> T locked(IoOperation<T> operation) throws RegistryException {
        java.util.concurrent.locks.ReentrantLock processLock = PROCESS_LOCKS.computeIfAbsent(lockFile, ignored -> new java.util.concurrent.locks.ReentrantLock());
        processLock.lock();
        try {
            return lockedAcrossProcesses(operation);
        } finally {
            processLock.unlock();
        }
    }

    /**
     * Runs an operation under the registry's file lock.
     *
     * @param operation the operation
     * @param <T>       the result type
     * @return the operation's result
     * @throws RegistryException when the lock cannot be taken or the operation fails
     */
    private <T> T lockedAcrossProcesses(IoOperation<T> operation) throws RegistryException {
        BoundedFileLock lock;
        try {
            lock = BoundedFileLock.acquire(lockFile, LOCK_TIMEOUT);
        } catch (IOException failure) {
            throw new RegistryException("REGISTRY_LOCK_FAILED", "could not lock known project registry " + lockFile + " within " + LOCK_TIMEOUT.toSeconds() + " seconds", failure);
        }

        try (lock) {
            return operation.run();
        } catch (IOException failure) {
            throw new RegistryException("REGISTRY_LOCK_FAILED", "could not access known project registry", failure);
        }
    }

    /**
     * Reads the schema version, which must be the current one.
     *
     * @param value the raw value
     * @return the version
     * @throws IOException when it is missing or another version
     */
    private static int integer(Object value) throws IOException {
        if (!(value instanceof Number number) || number.doubleValue() != SCHEMA_VERSION) {
            throw new IOException("invalid schemaVersion");
        }
        return number.intValue();
    }

    /**
     * Reads a required text field.
     *
     * @param value the object
     * @param name  the field
     * @return the text
     * @throws IOException when it is missing or blank
     */
    private static String text(Map<String, Object> value, String name) throws IOException {
        return JsonFields.requiredText(value, name, IOException::new);
    }

    /**
     * Normalizes a path to an absolute one.
     *
     * @param path the path
     * @return the absolute, normalized path
     */
    private static Path normalize(Path path) {
        return path.toAbsolutePath().normalize();
    }

    // endregion

    // region Types

    /**
     * One known copy of a project.
     *
     * @param projectId       the project
     * @param path            its folder
     * @param createdAt       when the project was created
     * @param firstObservedAt when this copy was first seen
     * @param lastObservedAt  when it was last seen
     */
    private record Entry(UUID projectId, Path path, Instant createdAt, Instant firstObservedAt, Instant lastObservedAt) {

        /**
         * Returns the project's identity.
         *
         * @return the identity
         */
        private ProjectIdentity identity() {
            return new ProjectIdentity(projectId, createdAt);
        }
    }

    /**
     * Runtime reachability derived for one registry response.
     */
    public enum Status {
        /**
         * The current process owns a reachable runtime for the project.
         */
        LIVE,
        /**
         * The project is known, but no runtime is reachable through this process.
         */
        INACTIVE,
        /**
         * The remembered path is unavailable or no longer a valid Synesis project.
         */
        UNAVAILABLE,
        /**
         * The remembered path resolves to a different or malformed identity.
         */
        IDENTITY_MISMATCH
    }

    /**
     * Safe discovery metadata and read-time reachability status for one project.
     *
     * @param projectId       stable project identity
     * @param path            remembered local project path
     * @param createdAt       project creation time from project metadata
     * @param firstObservedAt first valid observation time
     * @param lastObservedAt  most recent valid observation time
     * @param status          read-time status, never persisted
     */
    public record ProjectView(UUID projectId, Path path, Instant createdAt, Instant firstObservedAt, Instant lastObservedAt, Status status) {

        /**
         * Validates immutable, non-secret discovery values.
         */
        public ProjectView {
            Objects.requireNonNull(projectId, "project ID");
            path = normalize(Objects.requireNonNull(path, "path"));
            Objects.requireNonNull(createdAt, "created at");
            Objects.requireNonNull(firstObservedAt, "first observed at");
            Objects.requireNonNull(lastObservedAt, "last observed at");
            Objects.requireNonNull(status, "status");
        }
    }

    /**
     * Bounded failure from identity validation or registry persistence.
     */
    public static final class RegistryException extends Exception {

        /**
         * Serialization version.
         */
        @java.io.Serial
        private static final long serialVersionUID = 1L;
        /**
         * Stable diagnostic code for this failure.
         */
        private final String code;

        /**
         * Creates a registry failure.
         *
         * @param code    stable failure code
         * @param message safe diagnostic message
         */
        public RegistryException(String code, String message) {
            super(message);
            this.code = Objects.requireNonNull(code, "code");
        }

        /**
         * Creates a registry failure with its cause.
         *
         * @param code    stable failure code
         * @param message safe diagnostic message
         * @param cause   the underlying failure
         */
        private RegistryException(String code, String message, Throwable cause) {
            super(message, cause);
            this.code = Objects.requireNonNull(code, "code");
        }

        /**
         * Returns the stable failure code.
         *
         * @return failure code
         */
        public String code() {
            return code;
        }
    }

    /**
     * An operation run under the registry lock.
     *
     * @param <T> the result type
     */
    @FunctionalInterface
    private interface IoOperation<T> {

        /**
         * Runs the operation.
         *
         * @return its result
         * @throws RegistryException when it fails
         */
        T run() throws RegistryException;
    }

    // endregion
}
