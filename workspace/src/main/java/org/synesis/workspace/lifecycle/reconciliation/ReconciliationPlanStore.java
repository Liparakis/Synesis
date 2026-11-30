package org.synesis.workspace.lifecycle.reconciliation;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.lifecycle.AdministrativePlanFiles;
import org.synesis.workspace.lifecycle.ProjectAdministrativeLayout;

/**
 * Storage service for persisting and loading immutable reconciliation plans outside the control
 * checkout.
 *
 * <p>Plans are stored under
 * {@code
 * %LOCALAPPDATA%\Synesis\workspaces\<project-id>\admin\reconciliation-plans\<plan-id>.json}.
 *
 * @since 1.0
 */
@SuppressWarnings("DuplicatedCode")
public final class ReconciliationPlanStore {

    /**
     * Creates a reconciliation plan store.
     */
    public ReconciliationPlanStore() {
    }

    // region Public methods

    /**
     * Saves a reconciliation plan to disk with canonical content hashing.
     *
     * @param controlRoot         control project root path
     * @param projectId           project ID
     * @param totalInspectedCount count of total inspected resources
     * @param entries             list of plan entries
     * @return saved persisted reconciliation plan instance
     * @throws IOException if saving fails
     */
    public ReconciliationPlan createAndSave(Path controlRoot, String projectId, int totalInspectedCount, List<ReconciliationPlanEntry> entries) throws IOException {
        Objects.requireNonNull(controlRoot, "controlRoot");
        Objects.requireNonNull(projectId, "projectId");
        Objects.requireNonNull(entries, "entries");

        var root = controlRoot.toAbsolutePath().normalize();
        Path workspaceRoot = ProjectAdministrativeLayout.workspaceRoot(root);
        String planId = "recplan-" + UUID.randomUUID().toString().replace("-", "");

        int executableCount = (int) entries.stream().filter(ReconciliationPlanEntry::executable).count();

        ReconciliationPlan unsignedPlan = new ReconciliationPlan(1, planId, projectId, root.toString(), workspaceRoot.toString(), System.currentTimeMillis(), totalInspectedCount, executableCount, "UNSIGNED", entries);

        ReconciliationPlan finalPlan = unsignedPlan.withContentHash(AdministrativePlanFiles.contentHash(toSerializableMap(unsignedPlan)));
        AdministrativePlanFiles.write(ProjectAdministrativeLayout.reconciliationPlans(root), planId, toSerializableMap(finalPlan));

        return finalPlan;
    }

    /**
     * Loads and verifies a persisted reconciliation plan by plan ID.
     *
     * @param controlRoot control project root path
     * @param planId      opaque plan ID
     * @return loaded and verified persisted reconciliation plan
     * @throws IOException if plan is missing, tampered, or invalid
     */
    public ReconciliationPlan load(Path controlRoot, String planId) throws IOException {
        Objects.requireNonNull(controlRoot, "controlRoot");
        Objects.requireNonNull(planId, "planId");

        var root = controlRoot.toAbsolutePath().normalize();
        return AdministrativePlanFiles.load(root, ProjectAdministrativeLayout.reconciliationPlans(root), "Reconciliation", planId, ReconciliationPlanStore::fromSerializableMap, ReconciliationPlanStore::toSerializableMap);
    }

    // region Mapping

    /**
     * Writes a plan in its persisted key order, which is part of the content hash input.
     *
     * @param plan plan
     * @return persisted map
     */
    private static Map<String, Object> toSerializableMap(ReconciliationPlan plan) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("schemaVersion", plan.schemaVersion());
        map.put("planId", plan.planId());
        map.put("projectId", plan.projectId());
        map.put("controlRepositoryPath", plan.controlRepositoryPath());
        map.put("externalWorkspaceRoot", plan.externalWorkspaceRoot());
        map.put("createdAtEpochMillis", plan.createdAtEpochMillis());
        map.put("totalInspectedCount", plan.totalInspectedCount());
        map.put("executableCount", plan.executableCount());
        map.put("contentHash", plan.contentHash());

        List<Map<String, Object>> entriesList = new ArrayList<>();
        for (ReconciliationPlanEntry e : plan.entries()) {
            Map<String, Object> em = new LinkedHashMap<>();
            em.put("schemaVersion", e.schemaVersion());
            em.put("actionId", e.actionId());
            em.put("action", e.action().name());
            em.put("targetResourceId", e.targetResourceId());
            em.put("executable", e.executable());
            em.put("reasons", e.reasons());
            em.put("preconditionSummary", e.preconditionSummary());
            entriesList.add(em);
        }
        map.put("entries", entriesList);

        return map;
    }

    /**
     * Reads a plan from its persisted JSON.
     *
     * @param rawJson persisted JSON
     * @return the plan
     * @throws IOException for JSON that is not a reconciliation plan
     */
    @SuppressWarnings("unchecked")
    private static ReconciliationPlan fromSerializableMap(String rawJson) throws IOException {
        try {
            Map<String, Object> map = (Map<String, Object>) ProviderJson.parse(rawJson);
            int schemaVersion = ((Number) map.get("schemaVersion")).intValue();
            String planId = (String) map.get("planId");
            String projectId = (String) map.get("projectId");
            String controlRepo = (String) map.get("controlRepositoryPath");
            String workspaceRoot = (String) map.get("externalWorkspaceRoot");
            long createdAt = ((Number) map.get("createdAtEpochMillis")).longValue();
            int totalInspected = ((Number) map.get("totalInspectedCount")).intValue();
            int executableCount = ((Number) map.get("executableCount")).intValue();
            String contentHash = (String) map.get("contentHash");

            List<Map<String, Object>> entriesRaw = (List<Map<String, Object>>) map.get("entries");
            List<ReconciliationPlanEntry> entries = new ArrayList<>();
            if (entriesRaw != null) {
                for (Map<String, Object> em : entriesRaw) {
                    entries.add(new ReconciliationPlanEntry(((Number) em.get("schemaVersion")).intValue(),
                            (String) em.get("actionId"),
                            ReconciliationAction.valueOf((String) em.get("action")),
                            (String) em.get("targetResourceId"),
                            (Boolean) em.get("executable"),
                            (List<String>) em.get("reasons"),
                            (String) em.get("preconditionSummary")));
                }
            }

            return new ReconciliationPlan(schemaVersion, planId, projectId, controlRepo, workspaceRoot, createdAt, totalInspected, executableCount, contentHash, entries);
        } catch (Exception ex) {
            throw new IOException("Failed to parse reconciliation plan JSON", ex);
        }
    }
}
