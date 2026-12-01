package org.synesis.workspace.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies that replay of a journal survives a line torn by an interrupted append.
 */
class AdministrativeJournalTest {

    // region Tests

    /**
     * Proves a half-written trailing line is skipped while every complete entry before it is still replayed.
     */
    @Test
    void tornLineCostsOnlyThatLine(@TempDir Path temp) throws Exception {
        var directory = temp.resolve("executions");
        var journal = new AdministrativeJournal(directory, "exec-1");
        journal.append(completed("a"));
        journal.append(completed("b"));
        Files.writeString(directory.resolve("exec-1.jsonl"), "{\"planId\":\"p", StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        Set<String> ids = AdministrativeJournal.completedIds(temp, root -> directory, "plan-1", "entryId", "COMPLETED");

        assertEquals(Set.of("a", "b"), ids);
    }

    // endregion

    // region Helpers

    /**
     * Builds a completed journal entry of plan-1 with the given entry id.
     */
    private static LinkedHashMap<String, Object> completed(String id) {
        var entry = new LinkedHashMap<String, Object>();
        entry.put("planId", "plan-1");
        entry.put("state", "COMPLETED");
        entry.put("entryId", id);
        return entry;
    }

    // endregion
}
