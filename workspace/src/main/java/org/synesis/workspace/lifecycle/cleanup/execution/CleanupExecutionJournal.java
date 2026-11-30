package org.synesis.workspace.lifecycle.cleanup.execution;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.synesis.workspace.lifecycle.AdministrativeJournal;
import org.synesis.workspace.lifecycle.ProjectAdministrativeLayout;

/**
 * Append-only execution journal tracking cleanup execution steps for crash safety and idempotency.
 *
 * <p>Journals are stored under
 * {@code
 * %LOCALAPPDATA%\Synesis\workspaces\<project-id>\admin\cleanup-executions\<execution-id>.jsonl}.
 *
 * @since 1.0
 */
public final class CleanupExecutionJournal {

    // region Fields

    /**
     * The shared append-only journal file of this execution.
     */
    private final AdministrativeJournal journal;

    // region Constructors

    /**
     * Creates and opens an append-only cleanup execution journal.
     *
     * @param controlRoot control project root path
     * @param executionId execution run identifier
     * @throws IOException if directory creation fails
     */
    public CleanupExecutionJournal(Path controlRoot, String executionId) throws IOException {
        Objects.requireNonNull(controlRoot, "controlRoot");
        Objects.requireNonNull(executionId, "executionId");

        this.journal = new AdministrativeJournal(ProjectAdministrativeLayout.cleanupExecutions(controlRoot.toAbsolutePath().normalize()), executionId);
    }

    // region Public methods

    /**
     * Reads all historical execution journals under the project's administration directory to find
     * resource IDs that were previously completed for a plan.
     *
     * @param controlRoot control project root path
     * @param planId      target plan identifier
     * @return set of resource IDs that have reached COMPLETED state for this plan
     */
    public static Set<String> loadCompletedResourceIds(Path controlRoot, String planId) {
        return AdministrativeJournal.completedIds(controlRoot, ProjectAdministrativeLayout::cleanupExecutions, planId, "entryResourceId", CleanupEntryExecutionState.COMPLETED.name());
    }

    /**
     * Appends an execution record to the journal file.
     *
     * @param record execution record to append
     * @throws IOException if writing fails
     */
    public void append(CleanupExecutionRecord record) throws IOException {
        Objects.requireNonNull(record, "record");

        var map = new LinkedHashMap<String, Object>();
        map.put("executionId", record.executionId());
        map.put("planId", record.planId());
        map.put("entryResourceId", record.entryResourceId());
        map.put("resourceType", record.resourceType().name());
        map.put("state", record.state().name());
        map.put("preconditionReason", record.preconditionReason());
        map.put("timestampEpochMillis", record.timestampEpochMillis());
        map.put("bytesReclaimed", record.bytesReclaimed());
        map.put("diagnosticDetails", record.diagnosticDetails());

        journal.append(map);
    }
}
