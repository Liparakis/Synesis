package org.synesis.workspace.lifecycle.cleanup.execution;

import org.synesis.workspace.lifecycle.cleanup.inventory.LifecycleResourceType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.workspace.application.ProjectApplicationService;

/**
 * Exercises cleanup journal replay and restart recovery.
 */
class JournalAndRestartTest {

    // region Constants

    /**
     * Directory name of the initialised control checkout under the temporary directory.
     */
    private static final String CONTROL_REPO = "control-repo";

    // endregion

    // region Tests

    /**
     * Proves a completed entry appended to the journal is returned as a completed resource id when the journal is read again.
     */
    @Test
    void recordsJournalAndLoadsCompletedEntriesOnRestart(@TempDir Path tempDir) throws Exception {
        var controlRoot = tempDir.resolve(CONTROL_REPO);
        Files.createDirectories(controlRoot);
        new ProjectApplicationService().init(controlRoot);

        var journal = new CleanupExecutionJournal(controlRoot, "exec-run-1");
        journal.append(new CleanupExecutionRecord(
                "exec-run-1", "plan-100", "res-1", LifecycleResourceType.TEMPORARY_FILE,
                CleanupEntryExecutionState.COMPLETED, "file_deleted", System.currentTimeMillis(),
                500L, "Deleted"
        ));

        Set<String> completed = CleanupExecutionJournal.loadCompletedResourceIds(controlRoot,
                "plan-100");
        assertEquals(1, completed.size());
        assertTrue(completed.contains("res-1"));
    }

    // endregion
}
