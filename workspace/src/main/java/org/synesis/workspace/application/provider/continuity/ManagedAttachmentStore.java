package org.synesis.workspace.application.provider.continuity;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.synesis.workspace.application.provider.continuity.ManagedAttachmentRecord.Status;
import org.synesis.workspace.infrastructure.json.ProviderJson;

/**
 * Atomic durable store for one managed attachment record.
 *
 * <p>Unknown or removed formats are rejected loudly. The store never accepts
 * raw attachment proof as durable input.</p>
 *
 * @param file durable record file location
 */
public record ManagedAttachmentStore(Path file) {

    // region Constructors

    /**
     * Creates a store at the supplied adapter-private path.
     *
     * @param file record file
     */
    public ManagedAttachmentStore(Path file) {
        this.file = Objects.requireNonNull(file, "file").toAbsolutePath().normalize();
    }

    // endregion

    // region Public methods

    /**
     * Reads the record, or returns empty when it has not been issued.
     *
     * @return optional durable record
     * @throws IOException when the format is invalid or unreadable
     */
    public synchronized Optional<ManagedAttachmentRecord> read() throws IOException {
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }

        try {
            var parsed = ProviderJson.parse(Files.readString(file, StandardCharsets.UTF_8));
            if (!(parsed instanceof Map<?, ?> raw)) {
                throw new IOException("managed attachment record must be an object");
            }

            return Optional.of(record(ProviderJson.stringKeyedObject(raw)));
        } catch (RuntimeException failure) {
            throw new IOException("malformed managed attachment record", failure);
        }
    }

    /**
     * Atomically writes a non-regressing record.
     *
     * @param record record to persist
     * @throws IOException when persistence fails or revision regresses
     */
    public synchronized void write(ManagedAttachmentRecord record) throws IOException {
        Objects.requireNonNull(record, "record");
        withLock(() -> writeUnlocked(record));
    }

    /**
     * Returns the adapter-private record path.
     *
     * @return record path
     */
    @Override
    public Path file() {
        return file;
    }

    // endregion

    // region Package methods

    /**
     * Replaces the record only if its generation and proof hash still match. This is the
     * cross-process one-winner fence for reattachment races.
     *
     * @param expectedGeneration current generation
     * @param expectedProofHash  current proof hash
     * @param replacement        replacement record
     * @return false when another replacement won the race
     * @throws IOException when persistence fails
     */
    @SuppressWarnings("BooleanMethodIsAlwaysInverted")
    synchronized boolean compareAndReplace(long expectedGeneration, String expectedProofHash, ManagedAttachmentRecord replacement) throws IOException {
        Objects.requireNonNull(expectedProofHash, "expectedProofHash");
        Objects.requireNonNull(replacement, "replacement");
        final boolean[] replaced = {false};
        withLock(() -> {
            var current = read().orElse(null);
            if (current == null || current.generation() != expectedGeneration || !current.proofHash().equals(expectedProofHash)) {
                return;
            }

            writeUnlocked(replacement);
            replaced[0] = true;
        });
        return replaced[0];
    }

    // endregion

    // region Record codec

    /**
     * Reads a required text field.
     *
     * @param value the parsed record
     * @param key   the field
     * @return its non-blank text
     * @throws IllegalArgumentException when it is missing or blank
     */
    private static String text(Map<String, Object> value, String key) {
        var item = value.get(key);
        if (!(item instanceof String text) || text.isBlank()) {
            throw new IllegalArgumentException("missing " + key);
        }

        return text;
    }

    /**
     * Reads a required number field.
     *
     * @param value the parsed record
     * @param key   the field
     * @return its number
     * @throws IllegalArgumentException when it is missing
     */
    private static Number number(Map<String, Object> value, String key) {
        var item = value.get(key);
        if (!(item instanceof Number number)) {
            throw new IllegalArgumentException("missing " + key);
        }

        return number;
    }

    /**
     * Reads the thread ID, which a record pending activation does not have yet.
     *
     * @param value the parsed record
     * @return the thread ID, or {@code null}
     * @throws IllegalArgumentException when it is present but not text
     */
    private static String optionalThreadId(Map<String, Object> value) {
        var item = value.get("threadId");
        if (item == null) {
            return null;
        }

        if (!(item instanceof String text) || text.isBlank()) {
            throw new IllegalArgumentException("invalid threadId");
        }

        return text;
    }

    /**
     * Reads a record from its parsed fields.
     *
     * @param value the parsed record
     * @return the record
     * @throws IllegalArgumentException when a field is missing or an enum value is unknown
     */
    private static ManagedAttachmentRecord record(Map<String, Object> value) {
        return new ManagedAttachmentRecord(number(value, "schemaVersion").intValue(),
                text(value, "projectId"),
                text(value, "provider"),
                ProviderContinuityMode.valueOf(text(value, "mode")),
                text(value, "bindingSessionId"),
                optionalThreadId(value),
                number(value, "generation").longValue(),
                text(value, "proofHash"),
                text(value, "runtimeHomeId"),
                Status.valueOf(text(value, "status")),
                number(value, "revision").longValue(),
                number(value, "updatedAtEpochMillis").longValue());
    }

    /**
     * Serializes one typed attachment record into its durable JSON fields.
     *
     * @param record the record
     * @return its fields in on-disk order
     */
    private static Map<String, Object> recordFields(ManagedAttachmentRecord record) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("schemaVersion", record.schemaVersion());
        fields.put("projectId", record.projectId());
        fields.put("provider", record.provider());
        fields.put("mode", record.mode().name());
        fields.put("bindingSessionId", record.bindingSessionId());
        fields.put("threadId", record.threadId());
        fields.put("generation", record.generation());
        fields.put("proofHash", record.proofHash());
        fields.put("runtimeHomeId", record.runtimeHomeId());
        fields.put("status", record.status().name());
        fields.put("revision", record.revision());
        fields.put("updatedAtEpochMillis", record.updatedAtEpochMillis());
        return fields;
    }

    // endregion

    // region Storage

    /**
     * Writes a record through a temporary file, refusing one for another project or session or one that goes back in
     * revision or generation. The caller holds the file lock.
     *
     * @param record the record
     * @throws IOException when the record regresses or cannot be written
     */
    private void writeUnlocked(ManagedAttachmentRecord record) throws IOException {
        var prior = read().orElse(null);
        if (prior != null && (!prior.projectId().equals(record.projectId()) || !prior.bindingSessionId().equals(record.bindingSessionId()) || record.revision() <= prior.revision()
                || record.generation() < prior.generation())) {
            throw new IOException("managed attachment revision or identity regression");
        }
        Files.createDirectories(file.getParent());
        var temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temporary, ProviderJson.write(recordFields(record)) + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        try {
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * Runs an operation under the record's cross-process file lock.
     *
     * @param operation what to run
     * @throws IOException when the lock is held by this process already, or the operation fails
     */
    private void withLock(LockedOperation operation) throws IOException {
        var lockPath = file.resolveSibling(file.getFileName() + ".lock");
        Files.createDirectories(lockPath.getParent());
        try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            FileLock lock;
            try {
                lock = channel.lock();
            } catch (OverlappingFileLockException failure) {
                throw new IOException("managed attachment update already active", failure);
            }
            try (lock) {
                operation.run();
            }
        }
    }

    // endregion

    // region Types

    /**
     * An operation run under the file lock.
     */
    @FunctionalInterface
    private interface LockedOperation {

        /**
         * Runs the operation.
         *
         * @throws IOException when it fails
         */
        void run() throws IOException;
    }

    // endregion
}
