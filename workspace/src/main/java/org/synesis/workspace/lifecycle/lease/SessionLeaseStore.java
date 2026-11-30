package org.synesis.workspace.lifecycle.lease;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.lifecycle.ProjectAdministrativeLayout;

/**
 * Persists and loads provider session lease records outside the control checkout under the external project
 * administration directory {@code admin/session-leases/}.
 *
 * <p>One {@code <connectionInstanceId>.json} file holds one lease, and its keys are persisted format. Each write goes
 * through its own temporary file and a move, so a reader sees a whole lease and two writers of the same lease, such as
 * a heartbeat and a close, never write into one temporary file.</p>
 *
 * @since 1.0
 */
public final class SessionLeaseStore {

    // region Constants

    /**
     * File name suffix of a lease.
     */
    private static final String LEASE_SUFFIX = ".json";

    /**
     * File name suffix of a keeper reservation, which {@link #listAll} does not read.
     */
    private static final String KEEPER_SUFFIX = ".keeper";

    /**
     * Per-file monitors that serialize this process's replacements of one lease or reservation.
     */
    private static final Map<Path, Object> REPLACE_LOCKS = new ConcurrentHashMap<>();

    // region Constructors

    /**
     * Creates a lease store.
     */
    public SessionLeaseStore() {
    }

    // region Public methods

    /**
     * Resolves the directory path for storing session leases.
     *
     * @param controlRoot control project root path
     * @return normalized lease directory path
     */
    public static Path resolveLeasesDirectory(Path controlRoot) {
        return ProjectAdministrativeLayout.sessionLeases(controlRoot);
    }

    /**
     * Atomically saves or updates a session lease record.
     *
     * @param controlRoot control project root path
     * @param record      lease record to save
     * @throws IOException if saving fails
     */
    public void save(Path controlRoot, SessionLeaseRecord record) throws IOException {
        Objects.requireNonNull(controlRoot, "controlRoot");
        Objects.requireNonNull(record, "record");

        var leasesDir = resolveLeasesDirectory(controlRoot.toAbsolutePath().normalize());
        Files.createDirectories(leasesDir);
        replace(leasesDir.resolve(record.connectionInstanceId() + LEASE_SUFFIX), ProviderJson.write(toSerializableMap(record)));
    }

    /**
     * Loads a session lease record by connection instance ID.
     *
     * @param controlRoot          control project root path
     * @param connectionInstanceId connection instance identifier
     * @return optional containing record if found
     */
    public Optional<SessionLeaseRecord> load(Path controlRoot, String connectionInstanceId) {
        Objects.requireNonNull(controlRoot, "controlRoot");
        Objects.requireNonNull(connectionInstanceId, "connectionInstanceId");

        var targetFile = resolveLeasesDirectory(controlRoot.toAbsolutePath().normalize()).resolve(connectionInstanceId + LEASE_SUFFIX);
        if (!Files.exists(targetFile)) {
            return Optional.empty();
        }

        try {
            return Optional.of(fromSerializableMap(Files.readString(targetFile, StandardCharsets.UTF_8)));
        } catch (Exception unreadable) {
            return Optional.empty();
        }
    }

    /**
     * Lists all persisted session lease records for the specified project, skipping unreadable ones.
     *
     * @param controlRoot control project root path
     * @return list of session lease records
     */
    public List<SessionLeaseRecord> listAll(Path controlRoot) {
        Objects.requireNonNull(controlRoot, "controlRoot");
        var leasesDir = resolveLeasesDirectory(controlRoot.toAbsolutePath().normalize());
        if (!Files.isDirectory(leasesDir)) {
            return List.of();
        }

        var records = new ArrayList<SessionLeaseRecord>();
        try (var stream = Files.list(leasesDir)) {
            for (var file : stream.filter(SessionLeaseStore::isLeaseFile).toList()) {
                try {
                    records.add(fromSerializableMap(Files.readString(file, StandardCharsets.UTF_8)));
                } catch (Exception unreadable) {
                    // listAllComplete is the variant for callers that must not miss one
                }
            }
        } catch (IOException unlistable) {
            // An unlistable folder lists as no leases, as listAllComplete documents
        }

        return Collections.unmodifiableList(records);
    }

    /**
     * Lists every lease, or nothing when the list may be incomplete: the leases folder is missing, cannot be listed, or
     * holds a lease file that cannot be read. {@link #listAll} skips such files; a caller that concludes something from
     * a session's absence needs to know it did not miss one.
     *
     * @param controlRoot control project root path
     * @return every session lease record, or empty when any may be missing
     */
    public Optional<List<SessionLeaseRecord>> listAllComplete(Path controlRoot) {
        Objects.requireNonNull(controlRoot, "controlRoot");
        var leasesDir = resolveLeasesDirectory(controlRoot.toAbsolutePath().normalize());
        if (!Files.isDirectory(leasesDir)) {
            return Optional.empty();
        }

        var records = new ArrayList<SessionLeaseRecord>();
        try (var stream = Files.list(leasesDir)) {
            for (var file : stream.filter(SessionLeaseStore::isLeaseFile).toList()) {
                records.add(fromSerializableMap(Files.readString(file, StandardCharsets.UTF_8)));
            }
        } catch (Exception unreadable) {
            return Optional.empty();
        }

        return Optional.of(Collections.unmodifiableList(records));
    }

    // region Keeper reservations

    /**
     * Writes the keeper reserved for a connection.
     *
     * @param controlRoot          control project root path
     * @param connectionInstanceId connection identity
     * @param pid                  keeper process ID
     * @param processStartTime     keeper start time in epoch milliseconds
     * @throws IOException if the reservation cannot be written
     */
    void saveKeeper(Path controlRoot, String connectionInstanceId, long pid, long processStartTime) throws IOException {
        var file = keeperFile(controlRoot, connectionInstanceId);
        Files.createDirectories(file.getParent());
        replace(file, ProviderJson.write(Map.of("pid", pid, "processStartTime", processStartTime)));
    }

    /**
     * Reads the keeper reserved for a connection.
     *
     * @param controlRoot          control project root path
     * @param connectionInstanceId connection identity
     * @return the reservation, or empty when it is missing or unreadable
     */
    Optional<KeeperReservation> loadKeeper(Path controlRoot, String connectionInstanceId) {
        try {
            var map = (Map<?, ?>) ProviderJson.parse(Files.readString(keeperFile(controlRoot, connectionInstanceId), StandardCharsets.UTF_8));
            return Optional.of(new KeeperReservation(((Number) map.get("pid")).longValue(), ((Number) map.get("processStartTime")).longValue()));
        } catch (Exception missingOrUnreadable) {
            return Optional.empty();
        }
    }

    /**
     * Removes the keeper reserved for a connection.
     *
     * @param controlRoot          control project root path
     * @param connectionInstanceId connection identity
     * @throws IOException if the file cannot be removed
     */
    void deleteKeeper(Path controlRoot, String connectionInstanceId) throws IOException {
        Files.deleteIfExists(keeperFile(controlRoot, connectionInstanceId));
    }

    // region File helpers

    /**
     * Replaces a file through a temporary sibling of its own, falling back to a plain move where the atomic one fails.
     *
     * @param target  file to replace
     * @param content new content
     * @throws IOException if the file cannot be written
     */
    private static void replace(Path target, String content) throws IOException {
        // A fixed temporary name let a heartbeat and a close of the same lease write into, and move, one file
        var temporary = target.resolveSibling(target.getFileName() + ".tmp-" + UUID.randomUUID());
        Files.writeString(temporary, content, StandardCharsets.UTF_8);
        // On Windows two replacements of one file at the same moment can fail, so this process makes them take turns
        synchronized (REPLACE_LOCKS.computeIfAbsent(target.toAbsolutePath().normalize(), ignored -> new Object())) {
            try {
                try {
                    Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (Exception atomicFailed) {
                    Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
    }

    /**
     * Tells whether a directory entry is a lease file.
     *
     * @param file directory entry
     * @return whether its name ends in the lease suffix
     */
    private static boolean isLeaseFile(Path file) {
        return file.getFileName().toString().endsWith(LEASE_SUFFIX);
    }

    /**
     * Locates a connection's keeper reservation beside its lease.
     *
     * @param controlRoot          control project root path
     * @param connectionInstanceId connection identity
     * @return the reservation file
     */
    private static Path keeperFile(Path controlRoot, String connectionInstanceId) {
        return resolveLeasesDirectory(controlRoot.toAbsolutePath().normalize()).resolve(connectionInstanceId + KEEPER_SUFFIX);
    }

    // region Mapping

    /**
     * Writes a lease in its persisted key order.
     *
     * @param r lease
     * @return persisted map
     */
    private static Map<String, Object> toSerializableMap(SessionLeaseRecord r) {
        var map = new LinkedHashMap<String, Object>();
        map.put("schemaVersion", r.schemaVersion());
        map.put("projectId", r.projectId());
        map.put("provider", r.provider());
        map.put("connectionInstanceId", r.connectionInstanceId());
        map.put("workerNodeId", r.workerNodeId());
        map.put("sessionId", r.sessionId());
        map.put("synesisVersion", r.synesisVersion());
        map.put("createdAtEpochMillis", r.createdAtEpochMillis());
        map.put("lastHeartbeatEpochMillis", r.lastHeartbeatEpochMillis());
        map.put("leaseState", r.leaseState().name());

        var pi = new LinkedHashMap<String, Object>();
        pi.put("pid", r.processIdentity().pid());
        pi.put("executableIdentity", r.processIdentity().executableIdentity());
        pi.put("commandLine", r.processIdentity().commandLine());
        pi.put("processStartTime", r.processIdentity().processStartTime());
        pi.put("connectionNonce", r.processIdentity().connectionNonce());
        map.put("processIdentity", pi);
        return map;
    }

    /**
     * Reads a lease from its persisted JSON.
     *
     * @param rawJson persisted JSON
     * @return the lease
     * @throws RuntimeException for JSON that is not a lease
     */
    @SuppressWarnings("unchecked")
    private static SessionLeaseRecord fromSerializableMap(String rawJson) {
        var map = (Map<String, Object>) ProviderJson.parse(rawJson);
        var piMap = (Map<String, Object>) map.get("processIdentity");
        var pi = new SessionProcessIdentity(((Number) piMap.get("pid")).longValue(),
                (String) piMap.get("executableIdentity"),
                (String) piMap.get("commandLine"),
                ((Number) piMap.get("processStartTime")).longValue(),
                (String) piMap.get("connectionNonce"));
        return new SessionLeaseRecord(((Number) map.get("schemaVersion")).intValue(),
                (String) map.get("projectId"),
                (String) map.get("provider"),
                (String) map.get("connectionInstanceId"),
                (String) map.get("workerNodeId"),
                (String) map.get("sessionId"),
                pi,
                (String) map.get("synesisVersion"),
                ((Number) map.get("createdAtEpochMillis")).longValue(),
                ((Number) map.get("lastHeartbeatEpochMillis")).longValue(),
                SessionLeaseState.valueOf((String) map.get("leaseState")));
    }

    // region Nested types

    /**
     * The process reserved to keep a connection's lease before any process opened it, as written by
     * {@link SessionLeaseService#reserveKeeper}. Local, never authority: the process that opens the lease checks it.
     *
     * @param pid              process ID of the keeper
     * @param processStartTime its start time in epoch milliseconds
     */
    record KeeperReservation(long pid, long processStartTime) {
    }
}
