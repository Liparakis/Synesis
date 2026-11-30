package org.synesis.projectrecord.domain;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.synesis.link.identity.NodeIdentity;

/**
 * Immutable local project namespace and explicit authenticated peer allowlist, persisted as {@code project.conf}.
 *
 * <p>The file is strict UTF-8 with one {@code projectId=} line and repeated {@code peer=} lines. Anything else,
 * including an unknown key, a duplicate, or a size or count over its bound, fails the load rather than being ignored,
 * because a misread allowlist would admit the wrong peers.</p>
 */
@SuppressWarnings("ClassCanBeRecord")
public final class ProjectConfig {

    // region Constants

    /**
     * Maximum UTF-8 configuration file size.
     */
    private static final int MAX_BYTES = 4_096;

    /**
     * Maximum configured peer count.
     */
    private static final int MAX_PEERS = 32;

    /**
     * Key of the project UUID line.
     */
    private static final String PROJECT_KEY = "projectId";

    /**
     * Key of a peer node ID line.
     */
    private static final String PEER_KEY = "peer";

    // endregion

    // region Fields

    /**
     * Immutable project namespace loaded from the configuration.
     */
    private final UUID projectId;

    /**
     * Explicit authenticated peer allowlist.
     */
    private final Set<String> peerNodeIds;

    // endregion

    // region Constructors

    /**
     * Creates a bounded immutable configuration.
     *
     * @param projectId   project namespace
     * @param peerNodeIds explicit allowed authenticated node IDs
     * @throws NullPointerException     if an argument or peer is null
     * @throws IllegalArgumentException if a peer ID or count is invalid
     */
    public ProjectConfig(UUID projectId, Set<String> peerNodeIds) {
        this.projectId = Objects.requireNonNull(projectId, "project ID");
        Objects.requireNonNull(peerNodeIds, "peer node IDs");
        if (peerNodeIds.size() > MAX_PEERS) {
            throw new IllegalArgumentException("too many configured peers");
        }
        for (var peer : peerNodeIds) {
            if (!NodeIdentity.isNodeId(peer)) {
                throw new IllegalArgumentException("invalid peer ID");
            }
        }
        this.peerNodeIds = Set.copyOf(peerNodeIds);
    }

    // endregion

    // region Public methods

    /**
     * Loads strict UTF-8 {@code projectId=} and repeated {@code peer=} lines.
     *
     * @param path configuration file
     * @return validated configuration
     * @throws IOException if bytes, keys, UUID, or bounds are invalid
     */
    public static ProjectConfig load(Path path) throws IOException {
        Objects.requireNonNull(path, "path");
        var bytes = Files.readAllBytes(path);
        if (bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw new IOException("project configuration exceeds bound");
        }

        UUID project = null;
        var peers = new LinkedHashSet<String>();
        for (var line : decodeStrict(bytes).split("\\n", -1)) {
            if (line.isEmpty()) {
                continue;
            }

            var separator = line.indexOf('=');
            if (separator <= 0 || separator != line.lastIndexOf('=')) {
                throw new IOException("malformed project configuration");
            }

            var key = line.substring(0, separator);
            var value = line.substring(separator + 1);
            try {
                if (PROJECT_KEY.equals(key)) {
                    if (project != null) {
                        throw new IOException("duplicate project ID");
                    }
                    project = UUID.fromString(value);
                } else if (PEER_KEY.equals(key)) {
                    if (!peers.add(value)) {
                        throw new IOException("duplicate peer ID");
                    }
                    if (peers.size() > MAX_PEERS) {
                        throw new IOException("too many peers");
                    }
                } else {
                    throw new IOException("unknown project configuration key");
                }
            } catch (IllegalArgumentException exception) {
                throw new IOException("invalid project configuration value", exception);
            }
        }

        if (project == null) {
            throw new IOException("project ID is missing");
        }

        try {
            return new ProjectConfig(project, peers);
        } catch (IllegalArgumentException exception) {
            throw new IOException("invalid project configuration", exception);
        }
    }

    /**
     * Returns the configured project UUID.
     *
     * @return configured project UUID
     */
    public UUID projectId() {
        return projectId;
    }

    /**
     * Returns the immutable explicit peer allowlist.
     *
     * @return immutable allowlist
     */
    public Set<String> peerNodeIds() {
        return peerNodeIds;
    }

    /**
     * Atomically writes the bounded configuration, peers sorted so the file is deterministic.
     *
     * @param path target configuration file
     * @throws IOException if writing or atomic replacement fails
     */
    public void save(Path path) throws IOException {
        Objects.requireNonNull(path, "path");
        var text = new StringBuilder(PROJECT_KEY).append('=').append(projectId).append('\n');
        peerNodeIds.stream().sorted().forEach(peer -> text.append(PEER_KEY).append('=').append(peer).append('\n'));
        var bytes = text.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) {
            throw new IOException("project configuration exceeds bound");
        }

        var parent = path.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        var temporary = path.resolveSibling(path.getFileName() + ".tmp-" + UUID.randomUUID());
        try {
            try (var channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                var buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    if (channel.write(buffer) == 0) {
                        throw new IOException("project configuration write made no progress");
                    }
                }
                channel.force(true);
            }

            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    // endregion

    // region Private helpers

    /**
     * Decodes the file as UTF-8, rejecting malformed bytes instead of replacing them.
     *
     * @param bytes file content
     * @return decoded text
     * @throws IOException if the bytes are not valid UTF-8
     */
    private static String decodeStrict(byte[] bytes) throws IOException {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException exception) {
            throw new IOException("invalid project configuration UTF-8", exception);
        }
    }

    // endregion
}
