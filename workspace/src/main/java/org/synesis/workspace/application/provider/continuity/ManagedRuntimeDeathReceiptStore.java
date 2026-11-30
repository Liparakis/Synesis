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

import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.infrastructure.json.ProviderJson;

/**
 * Atomic project-local store for trusted managed runtime death receipts.
 *
 * <p>Each receipt is immutable and scoped to one binding generation. A
 * conflicting second receipt for the same generation is rejected, preventing a later caller from
 * replacing trusted evidence with a different assertion.</p>
 *
 * @param root durable receipt-store directory
 */
public record ManagedRuntimeDeathReceiptStore(Path root) {

    // region Constants

    /**
     * The receipt folder, relative to the project's runtime folder.
     */
    private static final String DIRECTORY = "managed-continuity/death-receipts";

    // endregion

    // region Constructors

    /**
     * Creates a receipt store rooted at the supplied directory.
     *
     * @param root receipt directory
     */
    public ManagedRuntimeDeathReceiptStore(Path root) {
        this.root = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
    }

    // endregion

    // region Public methods

    /**
     * Returns the conventional project-local receipt store.
     *
     * @param location initialized project location
     * @return receipt store
     */
    public static ManagedRuntimeDeathReceiptStore storeFor(ProjectLocation location) {
        Objects.requireNonNull(location, "location");
        return new ManagedRuntimeDeathReceiptStore(location.synesisDirectory().resolve("local/runtime").resolve(DIRECTORY));
    }

    /**
     * Reads the receipt for one exact binding generation.
     *
     * @param bindingSessionId exact binding
     * @param generation       exact attachment generation
     * @return receipt when trusted evidence exists
     * @throws IOException when the receipt is malformed
     */
    public synchronized Optional<ManagedRuntimeDeathReceipt> read(String bindingSessionId, long generation) throws IOException {
        Path file = file(bindingSessionId, generation);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }

        try {
            Object parsed = ProviderJson.parse(Files.readString(file, StandardCharsets.UTF_8));
            if (!(parsed instanceof Map<?, ?> raw)) {
                throw new IOException("managed death receipt must be an object");
            }

            return Optional.of(receipt(ProviderJson.stringKeyedObject(raw), bindingSessionId, generation));
        } catch (RuntimeException failure) {
            throw new IOException("malformed managed death receipt", failure);
        }
    }

    /**
     * Records trusted evidence exactly once for one binding generation.
     *
     * @param receipt supervisor-produced death receipt
     * @throws IOException when a conflicting receipt or persistence failure occurs
     */
    public synchronized void write(ManagedRuntimeDeathReceipt receipt) throws IOException {
        Objects.requireNonNull(receipt, "receipt");
        Path file = file(receipt.bindingSessionId(), receipt.generation());
        withLock(file, () -> {
            Optional<ManagedRuntimeDeathReceipt> prior = read(receipt.bindingSessionId(), receipt.generation());
            if (prior.isPresent() && !prior.get().equals(receipt)) {
                throw new IOException("managed death receipt conflict");
            }

            if (prior.isPresent()) {
                return;
            }

            Files.createDirectories(file.getParent());
            Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(temporary, ProviderJson.write(receiptFields(receipt)) + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try {
                try {
                    Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        });
    }

    /**
     * Returns the receipt directory.
     *
     * @return receipt root
     */
    @Override
    public Path root() {
        return root;
    }

    // endregion

    // region Receipt codec

    /**
     * Reads a required text field.
     *
     * @param value the parsed receipt
     * @param key   the field
     * @return its non-blank text
     * @throws IllegalArgumentException when it is missing or blank
     */
    private static String text(Map<String, Object> value, String key) {
        Object item = value.get(key);
        if (!(item instanceof String text) || text.isBlank()) {
            throw new IllegalArgumentException("missing " + key);
        }

        return text;
    }

    /**
     * Reads a required number field.
     *
     * @param value the parsed receipt
     * @param key   the field
     * @return its number
     * @throws IllegalArgumentException when it is missing
     */
    private static Number number(Map<String, Object> value, String key) {
        Object item = value.get(key);
        if (!(item instanceof Number number)) {
            throw new IllegalArgumentException("missing " + key);
        }

        return number;
    }

    /**
     * Reads a receipt from its parsed fields and checks it is the one its file name says.
     *
     * @param value            the parsed receipt
     * @param bindingSessionId the session the file is named after
     * @param generation       the generation the file is named after
     * @return the receipt
     * @throws IOException when the receipt names another session or generation
     */
    private static ManagedRuntimeDeathReceipt receipt(Map<String, Object> value, String bindingSessionId, long generation) throws IOException {
        var receipt = new ManagedRuntimeDeathReceipt(number(value, "schemaVersion").intValue(),
                text(value, "projectId"),
                text(value, "provider"),
                text(value, "bindingSessionId"),
                number(value, "generation").longValue(),
                number(value, "rootPid").longValue(),
                number(value, "rootStartEpochMillis").longValue(),
                text(value, "rootExecutable"),
                text(value, "rootCommandIdentity"),
                text(value, "supervisorProvenance"),
                number(value, "supervisorRevision").longValue(),
                number(value, "observedAtEpochMillis").longValue());
        if (!bindingSessionId.equals(receipt.bindingSessionId()) || generation != receipt.generation()) {
            throw new IOException("managed death receipt identity mismatch");
        }

        return receipt;
    }

    /** Serializes one trusted death receipt into its durable JSON fields. */
    private static Map<String, Object> receiptFields(ManagedRuntimeDeathReceipt receipt) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("schemaVersion", receipt.schemaVersion());
        fields.put("projectId", receipt.projectId());
        fields.put("provider", receipt.provider());
        fields.put("bindingSessionId", receipt.bindingSessionId());
        fields.put("generation", receipt.generation());
        fields.put("rootPid", receipt.rootPid());
        fields.put("rootStartEpochMillis", receipt.rootStartEpochMillis());
        fields.put("rootExecutable", receipt.rootExecutable());
        fields.put("rootCommandIdentity", receipt.rootCommandIdentity());
        fields.put("supervisorProvenance", receipt.supervisorProvenance());
        fields.put("supervisorRevision", receipt.supervisorRevision());
        fields.put("observedAtEpochMillis", receipt.observedAtEpochMillis());
        return fields;
    }

    // endregion

    // region Storage

    /**
     * The file of one session generation's receipt.
     *
     * @param bindingSessionId the session, a plain file-name component
     * @param generation       the generation, from one
     * @return the receipt file
     * @throws IllegalArgumentException when the key is blank, not positive, or could leave the folder
     */
    private Path file(String bindingSessionId, long generation) {
        if (bindingSessionId == null || bindingSessionId.isBlank() || generation < 1 || !ManagedAttachmentService.isFileNameSafe(bindingSessionId)) {
            throw new IllegalArgumentException("invalid death receipt key");
        }

        return root.resolve(bindingSessionId + ".generation-" + generation + ".death.json");
    }

    /**
     * Runs an operation under one receipt's cross-process file lock.
     *
     * @param file      the receipt file
     * @param operation what to run
     * @throws IOException when the lock is held by this process already, or the operation fails
     */
    private static void withLock(Path file, LockedOperation operation) throws IOException {
        Path lock = file.resolveSibling(file.getFileName() + ".lock");
        Files.createDirectories(lock.getParent());
        try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            FileLock held;
            try {
                held = channel.lock();
            } catch (OverlappingFileLockException failure) {
                throw new IOException("managed death receipt update already active", failure);
            }
            try (held) {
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
