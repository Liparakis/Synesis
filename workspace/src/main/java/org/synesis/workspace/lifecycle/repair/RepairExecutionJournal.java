package org.synesis.workspace.lifecycle.repair;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.synesis.workspace.lifecycle.AdministrativeJournal;
import org.synesis.workspace.lifecycle.ProjectAdministrativeLayout;

/**
 * Append-only execution journal logging repair execution events under
 * {@code
 * %LOCALAPPDATA%\Synesis\workspaces\<project-id>\admin\repair-executions\<execution-id>.jsonl}.
 *
 * @since 1.0
 */
public final class RepairExecutionJournal {

    // region Fields

    /**
     * The shared append-only journal file of this execution.
     */
    private final AdministrativeJournal journal;

    // region Constructors

    /**
     * Wraps an opened journal.
     *
     * @param journal journal file
     */
    private RepairExecutionJournal(AdministrativeJournal journal) {
        this.journal = journal;
    }

    // region Public methods

    /**
     * Creates or opens a repair execution journal.
     *
     * @param controlRoot control project root path
     * @param executionId opaque execution ID
     * @return open journal instance
     * @throws IOException if journal directory creation fails
     */
    public static RepairExecutionJournal open(Path controlRoot, String executionId) throws IOException {
        Objects.requireNonNull(controlRoot, "controlRoot");
        Objects.requireNonNull(executionId, "executionId");

        return new RepairExecutionJournal(new AdministrativeJournal(ProjectAdministrativeLayout.repairExecutions(controlRoot), executionId));
    }

    /**
     * Appends an execution record to the JSONL log file.
     *
     * @param record execution record to append
     * @throws IOException if appending fails
     */
    public void append(RepairExecutionRecord record) throws IOException {
        Objects.requireNonNull(record, "record");

        var map = new LinkedHashMap<String, Object>();
        map.put("executionId", record.executionId());
        map.put("planId", record.planId());
        map.put("entryId", record.entryId());
        map.put("action", record.action());
        map.put("targetPath", record.targetPath());
        map.put("status", record.status());
        map.put("timestampEpochMillis", record.timestampEpochMillis());
        map.put("details", record.details());

        journal.append(map);
    }

    // region Nested types

    /**
     * Immutable execution record.
     *
     * @param executionId          opaque execution ID
     * @param planId               repair plan ID
     * @param entryId              plan entry ID
     * @param action               repair action
     * @param targetPath           target path
     * @param status               execution status state
     * @param timestampEpochMillis timestamp
     * @param details              explanation message
     */
    public record RepairExecutionRecord(String executionId, String planId, String entryId, String action, String targetPath, String status, long timestampEpochMillis, String details) {

        /**
         * Status of an entry that ran to completion.
         */
        static final String COMPLETED = "COMPLETED";

        /**
         * Status of an entry whose target changed since the plan.
         */
        static final String SKIPPED_STALE = "SKIPPED_STALE";

        /**
         * Status of an entry with no automatic repair.
         */
        static final String SKIPPED_UNSUPPORTED = "SKIPPED_UNSUPPORTED";

        /**
         * Status of an entry that failed and needs review.
         */
        static final String FAILED_REQUIRES_REVIEW = "FAILED_REQUIRES_REVIEW";

        /**
         * Status recorded by a rollback.
         */
        static final String ROLLED_BACK = "ROLLED_BACK";

        /**
         * Validates non-null field invariants.
         */
        public RepairExecutionRecord {
            Objects.requireNonNull(executionId, "executionId");
            Objects.requireNonNull(planId, "planId");
            Objects.requireNonNull(entryId, "entryId");
            Objects.requireNonNull(action, "action");
            Objects.requireNonNull(targetPath, "targetPath");
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(details, "details");
        }
    }
}
