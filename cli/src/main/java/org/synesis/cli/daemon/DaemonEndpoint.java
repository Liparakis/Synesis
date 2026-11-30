package org.synesis.cli.daemon;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.lifecycle.AdministrativeStateLocator;

/**
 * Reads and writes the daemon's non-authoritative local endpoint document: its port, its process and the token a client
 * presents.
 *
 * <p>The token is the daemon's only authentication, so the document is readable by its owner alone where the file
 * system has POSIX permissions; elsewhere the per-user state folder's own access control keeps it private.</p>
 */
final class DaemonEndpoint {

    // region Constants

    /**
     * The document's format version, which a reader requires exactly.
     */
    static final int PROTOCOL_VERSION = 1;

    /**
     * The folder in the application state root that holds the daemon's files.
     */
    private static final String DIRECTORY = "daemon";

    /**
     * The endpoint document's file name.
     */
    private static final String ENDPOINT_FILE = "endpoint.json";

    /**
     * The singleton lock's file name.
     */
    private static final String LOCK_FILE = "daemon.lock";

    /**
     * The highest TCP port number.
     */
    private static final int MAX_PORT = 65_535;

    /**
     * The permissions of the document where POSIX permissions exist: read and write for its owner only.
     */
    private static final Set<PosixFilePermission> OWNER_ONLY = Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);

    // endregion

    // region Constructors

    /**
     * Not instantiable.
     */
    private DaemonEndpoint() {
    }

    // endregion

    // region Locations

    /**
     * Returns this user's daemon folder.
     *
     * @return the absolute daemon folder
     */
    static Path directory() {
        return AdministrativeStateLocator.applicationStateRoot().resolve(DIRECTORY).toAbsolutePath().normalize();
    }

    /**
     * Returns the endpoint document in a daemon folder.
     *
     * @param directory the daemon folder
     * @return the endpoint document's path
     */
    static Path endpointFile(Path directory) {
        return Objects.requireNonNull(directory, "directory").toAbsolutePath().normalize().resolve(ENDPOINT_FILE);
    }

    /**
     * Returns the singleton lock file in a daemon folder.
     *
     * @param directory the daemon folder
     * @return the lock file's path
     */
    static Path lockFile(Path directory) {
        return Objects.requireNonNull(directory, "directory").toAbsolutePath().normalize().resolve(LOCK_FILE);
    }

    // endregion

    // region Document

    /**
     * Replaces the endpoint document atomically where the file system allows it, so a reader never sees half of it.
     *
     * @param endpointFile the document's path
     * @param port         the daemon's loopback port
     * @param token        the token a client presents
     * @param pid          the daemon's process ID
     * @throws IOException when the document cannot be written
     */
    static void write(Path endpointFile, int port, String token, long pid) throws IOException {
        Objects.requireNonNull(token, "token");
        var target = Objects.requireNonNull(endpointFile, "endpoint file").toAbsolutePath().normalize();
        Files.createDirectories(target.getParent());
        var temporary = target.resolveSibling(ENDPOINT_FILE + ".tmp-" + pid);
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("protocolVersion", PROTOCOL_VERSION);
        value.put("port", port);
        value.put("token", token);
        value.put("pid", pid);
        try {
            // The file is restricted while still empty, so the token is never readable by another user
            Files.deleteIfExists(temporary);
            Files.createFile(temporary);
            restrictToOwner(temporary);
            Files.writeString(temporary, ProviderJson.write(value) + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException failure) {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    /**
     * Reads and validates this user's endpoint document.
     *
     * @return the endpoint
     * @throws IOException when the document is missing, malformed or invalid
     */
    static Record read() throws IOException {
        return read(endpointFile(directory()));
    }

    /**
     * Reads and validates an endpoint document.
     *
     * @param endpointFile the document's path
     * @return the endpoint
     * @throws IOException when the document is missing, malformed or invalid
     */
    static Record read(Path endpointFile) throws IOException {
        var raw = Files.readString(Objects.requireNonNull(endpointFile, "endpoint file").toAbsolutePath().normalize(), StandardCharsets.UTF_8);
        Object parsed;
        try {
            parsed = ProviderJson.parse(raw);
        } catch (RuntimeException failure) {
            throw new IOException("daemon endpoint is malformed", failure);
        }

        if (!(parsed instanceof Map<?, ?> map)) {
            throw new IOException("daemon endpoint is not an object");
        }

        var version = number(map.get("protocolVersion"), "protocolVersion");
        var port = number(map.get("port"), "port");
        var pid = number(map.get("pid"), "pid");
        if (version != PROTOCOL_VERSION || port < 1 || port > MAX_PORT || pid < 1 || !(map.get("token") instanceof String token) || token.isBlank() || token.length() > DaemonProtocol.MAX_TOKEN_CHARS) {
            throw new IOException("daemon endpoint is invalid");
        }

        return new Record((int) port, token, pid);
    }

    /**
     * Deletes the endpoint document if it still names {@code token}, so a daemon never removes its successor's. Best
     * effort: the daemon is already stopping.
     *
     * @param endpointFile the document's path
     * @param token        the stopping daemon's token
     */
    static void clearIfOwned(Path endpointFile, String token) {
        try {
            if (read(endpointFile).token().equals(token)) {
                Files.deleteIfExists(endpointFile);
            }
        } catch (IOException ignored) {
            // Cleanup is best effort after the lock is already being released
        }
    }

    // endregion

    // region Helpers

    /**
     * Restricts a file to its owner where the file system has POSIX permissions.
     */
    private static void restrictToOwner(Path file) throws IOException {
        try {
            Files.setPosixFilePermissions(file, OWNER_ONLY);
        } catch (UnsupportedOperationException notPosix) {
            // Windows keeps the per-user state folder private by its access control list
        }
    }

    /**
     * Reads one numeric field of the document.
     */
    private static long number(Object value, String name) throws IOException {
        if (!(value instanceof Number number)) {
            throw new IOException("daemon endpoint " + name + " is invalid");
        }

        return number.longValue();
    }

    // endregion

    /**
     * An endpoint as the document states it.
     *
     * @param port  the daemon's loopback port
     * @param token the token a client presents
     * @param pid   the daemon's process ID
     */
    record Record(int port, String token, long pid) {

    }
}
