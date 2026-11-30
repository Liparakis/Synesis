package org.synesis.workspace.lifecycle.cleanup.execution;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.UUID;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.lifecycle.ProjectAdministrativeLayout;
import org.synesis.workspace.lifecycle.cleanup.inventory.CleanupReason;
import org.synesis.workspace.lifecycle.cleanup.inventory.LifecyclePathVerifier;
import org.synesis.workspace.lifecycle.cleanup.plan.PersistedCleanupPlanEntry;

/**
 * Service for safely quarantining narrowly defined unregistered orphan resources under external project workspace
 * administration directory using atomic same-volume moves.
 *
 * <p>Nothing is deleted here: a resource is moved, whole and atomically, into its own quarantine directory with a
 * manifest naming where it came from. A path that fails {@link LifecyclePathVerifier}, lies in the control checkout,
 * or is a Git worktree is refused, and a move that cannot be atomic is refused rather than copied.</p>
 *
 * @since 1.0
 */
final class LifecycleQuarantineService {

    // region Constants

    /**
     * File name of a quarantine's manifest.
     */
    private static final String MANIFEST = "quarantine-manifest.json";

    // region Fields

    /**
     * Verifies the path before anything is moved.
     */
    private final LifecyclePathVerifier pathVerifier;

    // region Constructors

    /**
     * Creates a quarantine service with default path verifier.
     */
    LifecycleQuarantineService() {
        this(new LifecyclePathVerifier());
    }

    /**
     * Creates a quarantine service with explicit path verifier.
     *
     * @param pathVerifier path safety verifier
     */
    LifecycleQuarantineService(LifecyclePathVerifier pathVerifier) {
        this.pathVerifier = Objects.requireNonNull(pathVerifier, "pathVerifier");
    }

    // region Quarantine

    /**
     * Quarantines an unregistered orphan resource using an atomic filesystem move.
     *
     * @param controlRoot control project root path
     * @param entry       plan entry to quarantine
     * @return generated quarantine ID
     * @throws IOException if quarantine is unavailable or atomic move fails
     */
    String quarantineResource(Path controlRoot, PersistedCleanupPlanEntry entry) throws IOException {
        Objects.requireNonNull(controlRoot, "controlRoot");
        Objects.requireNonNull(entry, "entry");
        if (entry.resourcePath().isBlank()) {
            throw new IOException(CleanupReason.CLEANUP_QUARANTINE_NOT_SUPPORTED.code() + ": virtual resource path");
        }

        var candidatePath = Path.of(entry.resourcePath()).toAbsolutePath().normalize();
        if (!pathVerifier.verifyPath(controlRoot, candidatePath).safe()) {
            throw new IOException(CleanupReason.PATH_IDENTITY_UNVERIFIED.code() + ": path failed verification");
        }

        if (candidatePath.startsWith(controlRoot)) {
            throw new IOException(CleanupReason.CONTROL_CHECKOUT_PROTECTED.code() + ": cannot quarantine control checkout");
        }

        if (Files.isDirectory(candidatePath) && Files.exists(candidatePath.resolve(".git"))) {
            throw new IOException(CleanupReason.CLEANUP_QUARANTINE_NOT_SUPPORTED.code() + ": registered git worktrees cannot be quarantined");
        }

        var root = controlRoot.toAbsolutePath().normalize();
        var quarantineId = "quarantine-" + UUID.randomUUID().toString().replace("-", "");
        var quarantineTargetDir = ProjectAdministrativeLayout.quarantine(root).resolve(quarantineId);
        Files.createDirectories(quarantineTargetDir);
        try {
            Files.move(candidatePath, quarantineTargetDir.resolve(candidatePath.getFileName().toString()), StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            throw new IOException(CleanupReason.CLEANUP_ATOMIC_MOVE_UNAVAILABLE.code() + ": atomic filesystem move not supported across volumes", ex);
        } catch (Exception ex) {
            throw new IOException(CleanupReason.CLEANUP_ATOMIC_MOVE_UNAVAILABLE.code() + ": atomic move failed: " + ex.getMessage(), ex);
        }

        var manifest = new LinkedHashMap<String, Object>();
        manifest.put("quarantineId", quarantineId);
        manifest.put("originalPath", candidatePath.toString());
        manifest.put("quarantinedAtEpochMillis", System.currentTimeMillis());
        manifest.put("resourceId", entry.resourceId());
        manifest.put("resourceType", entry.resourceType().name());
        manifest.put("estimatedBytes", entry.estimatedBytes());
        manifest.put("fingerprintHash", entry.fingerprint().metadataHash());
        Files.writeString(quarantineTargetDir.resolve(MANIFEST), ProviderJson.write(manifest), StandardCharsets.UTF_8);
        return quarantineId;
    }
}
