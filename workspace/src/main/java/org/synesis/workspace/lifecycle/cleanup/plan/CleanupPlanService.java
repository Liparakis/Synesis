package org.synesis.workspace.lifecycle.cleanup.plan;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Objects;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.lifecycle.cleanup.inventory.LifecycleInventoryService;

/**
 * Application service that coordinates lifecycle resource inventory discovery, path safety verification, and
 * eligibility evaluation to generate immutable {@link CleanupPlan} instances.
 *
 * <p>This service is strictly read-only and performs zero filesystem, Git, or process mutations.
 *
 * @since 1.0
 */
public final class CleanupPlanService {

    // region Fields

    /**
     * Locates the project.
     */
    private final ProjectApplicationService projectService;

    /**
     * Discovers the project's lifecycle resources.
     */
    private final LifecycleInventoryService inventoryService;

    /**
     * Classifies each discovered resource.
     */
    private final CleanupEligibilityService eligibilityService;

    /**
     * Retention windows, the clock and the storage warning threshold.
     */
    private final RetentionPolicy retentionPolicy;

    // region Constructors

    /**
     * Creates a cleanup plan service with default application services and retention policy.
     */
    public CleanupPlanService() {
        this(new ProjectApplicationService(), new LifecycleInventoryService(), new CleanupEligibilityService(), new RetentionPolicy());
    }

    /**
     * Creates a cleanup plan service with explicit services and retention policy.
     *
     * @param projectService     project application service
     * @param inventoryService   lifecycle inventory discovery service
     * @param eligibilityService cleanup eligibility evaluation service
     * @param retentionPolicy    retention policy configuration
     */
    public CleanupPlanService(ProjectApplicationService projectService, LifecycleInventoryService inventoryService, CleanupEligibilityService eligibilityService, RetentionPolicy retentionPolicy) {
        this.projectService = Objects.requireNonNull(projectService, "projectService");
        this.inventoryService = Objects.requireNonNull(inventoryService, "inventoryService");
        this.eligibilityService = Objects.requireNonNull(eligibilityService, "eligibilityService");
        this.retentionPolicy = Objects.requireNonNull(retentionPolicy, "retentionPolicy");
    }

    // region Public methods

    /**
     * Generates a read-only cleanup plan for the specified control project directory.
     *
     * @param controlRoot control project root path
     * @return generated immutable cleanup plan
     * @throws ProjectApplicationService.ProjectApplicationException if project location fails
     * @throws IOException                                           if inventory discovery fails
     */
    public CleanupPlan generatePlan(Path controlRoot) throws ProjectApplicationService.ProjectApplicationException, IOException {
        Objects.requireNonNull(controlRoot, "controlRoot");
        var root = controlRoot.toAbsolutePath().normalize();
        var projectId = projectService.locate(root).projectId().toString();
        var discovered = inventoryService.discoverResources(root);
        var entries = new ArrayList<CleanupPlanEntry>();
        var counts = new EnumMap<CleanupClassification, Integer>(CleanupClassification.class);
        var reclaimableBytes = 0L;
        var totalWorkspaceBytes = 0L;
        for (var resource : discovered) {
            var entry = eligibilityService.evaluateResource(root, resource);
            entries.add(entry);
            totalWorkspaceBytes += entry.estimatedBytes();
            counts.merge(entry.classification(), 1, Integer::sum);
            if (entry.classification() == CleanupClassification.CLEANUP_ELIGIBLE) {
                reclaimableBytes += entry.estimatedBytes();
            }
        }

        return new CleanupPlan(projectId,
                retentionPolicy.now().toEpochMilli(),
                discovered.size(),
                counts.getOrDefault(CleanupClassification.PROTECTED, 0),
                counts.getOrDefault(CleanupClassification.ACTIVE, 0),
                counts.getOrDefault(CleanupClassification.RECOVERABLE, 0),
                counts.getOrDefault(CleanupClassification.DIAGNOSTIC_RETAINED, 0),
                counts.getOrDefault(CleanupClassification.CLEANUP_ELIGIBLE, 0),
                counts.getOrDefault(CleanupClassification.ORPHANED, 0),
                reclaimableBytes,
                totalWorkspaceBytes > retentionPolicy.storageWarningThresholdBytes(),
                Collections.unmodifiableList(entries));
    }
}
