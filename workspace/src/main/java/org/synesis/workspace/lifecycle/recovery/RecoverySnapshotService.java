package org.synesis.workspace.lifecycle.recovery;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.infrastructure.digest.Sha256;
import org.synesis.workspace.infrastructure.json.ProviderJson;

/**
 * Materializes a suspended lane into an immutable Synesis-owned recovery snapshot.
 *
 * <p>A snapshot holds the lane's regular files, never its {@code .git} or {@code .synesis}, and never what a symbolic
 * link in the lane points at: the lane is an agent's to shape, so a link could otherwise pull any file the person can
 * read into a snapshot that a later lane is restored from. A snapshot is staged beside its final place and moved there
 * in one step, so it is either complete or absent, and it is verified against its content hash before a restore.</p>
 */
public final class RecoverySnapshotService {

    // region Constants

    /**
     * File name of a snapshot's manifest.
     */
    private static final String MANIFEST = "manifest.json";

    // region Constructors

    /**
     * Creates a recovery snapshot materializer.
     */
    public RecoverySnapshotService() {
    }

    // region Public methods

    /**
     * Materializes a complete immutable snapshot for a suspended session.
     *
     * @param location  project location
     * @param sessionId exact session identifier
     * @return immutable snapshot metadata
     * @throws IOException when the binding or snapshot cannot be read
     */
    public Snapshot materialize(ProjectLocation location, String sessionId) throws IOException {
        Objects.requireNonNull(location, "location");
        Objects.requireNonNull(sessionId, "sessionId");
        ProviderSessionBindingService.Binding binding;
        try {
            binding = new ProviderSessionBindingService().list(location, "codex").stream().filter(candidate -> sessionId.equals(candidate.sessionId())).findFirst().orElse(null);
            if (binding == null) {
                binding = new ProviderSessionBindingService().list(location, "claude").stream().filter(candidate -> sessionId.equals(candidate.sessionId())).findFirst().orElse(null);
            }
        } catch (ProviderSessionBindingService.BindingException failure) {
            throw new IOException("RECOVERY_BINDING_UNAVAILABLE", failure);
        }
        if (binding == null || binding.worktreePath() == null) {
            throw new IOException("RECOVERY_WORKTREE_NOT_FOUND");
        }
        var source = Path.of(binding.worktreePath()).toAbsolutePath().normalize();
        if (!Files.isDirectory(source)) {
            throw new IOException("RECOVERY_WORKTREE_NOT_FOUND");
        }
        var root = location.synesisDirectory().resolve("local/recovery-snapshots").resolve(sessionId);
        if (Files.exists(root)) {
            return readExisting(root);
        }
        var staging = root.resolveSibling(root.getFileName() + ".staging-" + Long.toUnsignedString(System.nanoTime()));
        Files.createDirectories(staging);
        var paths = new ArrayList<String>();
        try (var stream = Files.walk(source)) {
            // A link was followed here, so a link in the lane copied the file it named, from anywhere, into the snapshot
            for (var path : stream.filter(candidate -> Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)).toList()) {
                var relative = source.relativize(path);
                if (isProtectedPath(relative)) {
                    continue;
                }
                var target = staging.resolve(relative).normalize();
                if (!target.startsWith(staging)) {
                    throw new IOException("RECOVERY_PATH_INVALID");
                }
                Files.createDirectories(target.getParent());
                Files.copy(path, target, StandardCopyOption.COPY_ATTRIBUTES);
                paths.add(relative.toString().replace('\\', '/'));
            }
        }
        paths.sort(String::compareTo);
        var hash = hash(staging, paths);
        Files.writeString(staging.resolve(MANIFEST),
                ProviderJson.write(Map.of("snapshotId", sessionId, "contentHash", hash, "paths", paths)) + System.lineSeparator(),
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE);
        Files.move(staging, root, StandardCopyOption.ATOMIC_MOVE);
        return new Snapshot(sessionId, root, hash, paths);
    }

    /**
     * Restores a verified immutable snapshot into a new isolated lane.
     *
     * @param snapshotReference snapshot root followed by {@code #contentHash}
     * @param targetWorktree    new lane worktree
     * @return restored snapshot metadata
     * @throws IOException invalid reference, hash mismatch, or unsafe target
     */
    public Snapshot restoreToLane(String snapshotReference, Path targetWorktree) throws IOException {
        Objects.requireNonNull(snapshotReference, "snapshotReference");
        Objects.requireNonNull(targetWorktree, "targetWorktree");
        int separator = snapshotReference.lastIndexOf('#');
        if (separator <= 0 || separator == snapshotReference.length() - 1) {
            throw new IOException("RECOVERY_REFERENCE_INVALID");
        }
        Path root = Path.of(snapshotReference.substring(0, separator)).toAbsolutePath().normalize();
        String expectedHash = snapshotReference.substring(separator + 1);
        Snapshot snapshot = readExisting(root);
        if (!expectedHash.equals(snapshot.contentHash()) || !expectedHash.equals(hash(root, snapshot.paths()))) {
            throw new IOException("RECOVERY_SNAPSHOT_HASH_MISMATCH");
        }
        Path target = targetWorktree.toAbsolutePath().normalize();
        if (!Files.isDirectory(target)) {
            throw new IOException("RECOVERY_TARGET_NOT_FOUND");
        }
        for (String relative : snapshot.paths()) {
            if (relative.equals(MANIFEST)) {
                continue;
            }
            Path relativePath = safeRelativePath(relative);
            Path source = root.resolve(relativePath).normalize();
            Path destination = target.resolve(relativePath).normalize();
            if (!destination.startsWith(target)) {
                throw new IOException("RECOVERY_PATH_INVALID");
            }
            if (!Files.isRegularFile(source)) {
                throw new IOException("RECOVERY_SOURCE_MISSING");
            }
            Files.createDirectories(destination.getParent());
            Files.copy(source, destination, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
        }
        return snapshot;
    }

    // region Snapshot helpers

    /**
     * Reads a materialized snapshot's manifest.
     *
     * @param root snapshot root
     * @return snapshot metadata
     * @throws IOException {@code RECOVERY_MANIFEST_INVALID}, or a read failure
     */
    private static Snapshot readExisting(Path root) throws IOException {
        if (!(ProviderJson.parse(Files.readString(root.resolve(MANIFEST))) instanceof Map<?, ?> map)) {
            throw new IOException("RECOVERY_MANIFEST_INVALID");
        }

        List<String> paths = map.get("paths") instanceof List<?> values ? values.stream().map(String::valueOf).toList() : List.of();
        return new Snapshot(String.valueOf(map.get("snapshotId")), root, String.valueOf(map.get("contentHash")), paths);
    }

    /**
     * Digests each path and its content, in the given order.
     *
     * @param root  snapshot root
     * @param paths relative paths
     * @return hex digest
     * @throws IOException {@code RECOVERY_SNAPSHOT_HASH_FAILED}
     */
    private static String hash(Path root, List<String> paths) throws IOException {
        try {
            var digest = Sha256.newDigest();
            for (var relative : paths) {
                var relativePath = safeRelativePath(relative);
                digest.update(relativePath.toString().replace('\\', '/').getBytes(StandardCharsets.UTF_8));
                digest.update(Files.readAllBytes(root.resolve(relativePath)));
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (Exception failure) {
            throw new IOException("RECOVERY_SNAPSHOT_HASH_FAILED", failure);
        }
    }

    /**
     * Parses a manifest path, refusing one that is absolute, empty, leaves the root, or names protected state.
     *
     * @param value relative path text
     * @return normalized relative path
     * @throws IOException {@code RECOVERY_PATH_INVALID}
     */
    private static Path safeRelativePath(String value) throws IOException {
        var relative = Path.of(value).normalize();
        if (relative.isAbsolute() || relative.getNameCount() == 0 || relative.startsWith(Path.of("..")) || isProtectedPath(relative)) {
            throw new IOException("RECOVERY_PATH_INVALID");
        }
        return relative;
    }

    /**
     * Tells whether a path lies in {@code .git} or {@code .synesis}.
     *
     * @param relative relative path
     * @return whether a segment is protected
     */
    private static boolean isProtectedPath(Path relative) {
        for (var segment : relative) {
            var name = segment.toString();
            if (name.equals(".git") || name.equals(".synesis")) {
                return true;
            }
        }

        return false;
    }

    // region Nested types

    /**
     * Immutable recovery snapshot result.
     *
     * @param snapshotId  snapshot identifier
     * @param root        snapshot root
     * @param contentHash snapshot content hash
     * @param paths       repository-relative paths included
     */
    public record Snapshot(String snapshotId, Path root, String contentHash, List<String> paths) {

        /**
         * Validates and freezes snapshot metadata.
         */
        public Snapshot {
            Objects.requireNonNull(snapshotId, "snapshotId");
            Objects.requireNonNull(root, "root");
            Objects.requireNonNull(contentHash, "contentHash");
            paths = List.copyOf(Objects.requireNonNull(paths, "paths"));
        }
    }
}
