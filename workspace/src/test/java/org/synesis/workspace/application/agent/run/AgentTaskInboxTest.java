package org.synesis.workspace.application.agent.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A task is text left for the agents of one project, outside the project and outside the coordination log.
 */
final class AgentTaskInboxTest {

    // region Fields

    /**
     * The temporary state directory the inbox writes into.
     */
    @TempDir
    Path state;

    /**
     * The project identifier whose tasks directory the inbox uses.
     */
    private final UUID project = UUID.randomUUID();

    // endregion

    // region Tests

    /**
     * An empty inbox has no newest task.
     */
    @Test
    void anInboxWithNothingInItHasNoNewestTask() throws Exception {
        assertFalse(new AgentTaskInbox(state, project).newest().isPresent());
    }

    /**
     * The newest task is the last one sent, its text is trimmed, and a later task has the greater identifier.
     */
    @Test
    void theNewestTaskIsTheLastOneSentAndKeepsItsTextWithoutSurroundingSpace() throws Exception {
        var inbox = new AgentTaskInbox(state, project);
        String first = inbox.send("first task");
        String second = inbox.send("  second task\n");

        AgentRunController.Task newest = inbox.newest().orElseThrow();
        assertEquals(second, newest.id());
        assertEquals("second task", newest.text());
        assertTrue(second.compareTo(first) > 0, "a later task has the greater identifier: " + first + " " + second);
    }

    /**
     * Sending a task deletes the older ones, because only the newest is ever read.
     */
    @Test
    void sendingATaskPrunesTheOlderOnesBecauseOnlyTheNewestIsRead() throws Exception {
        var inbox = new AgentTaskInbox(state, project);
        inbox.send("first task");
        inbox.send("second task");
        String third = inbox.send("third task");

        try (Stream<Path> kept = Files.list(state.resolve("agent-runs").resolve(project.toString()).resolve("tasks"))) {
            assertEquals(java.util.List.of(third + ".txt"), kept.map(file -> file.getFileName().toString()).toList());
        }
    }

    /**
     * A blank, null or over-long task is refused and stores nothing, while one at the limit is accepted.
     */
    @Test
    void aBlankOrTooLongTaskIsRefusedAndLeavesNothingBehind() throws Exception {
        var inbox = new AgentTaskInbox(state, project);

        assertThrows(IllegalArgumentException.class, () -> inbox.send(null));
        assertThrows(IllegalArgumentException.class, () -> inbox.send("  \n "));
        assertThrows(IllegalArgumentException.class, () -> inbox.send("x".repeat(AgentTaskInbox.MAX_TASK_CHARS + 1)));
        assertFalse(inbox.newest().isPresent());
        inbox.send("x".repeat(AgentTaskInbox.MAX_TASK_CHARS));
        assertTrue(inbox.newest().isPresent());
    }

    /**
     * A task is only a file in its own project's tasks directory, a half-written temporary file is never read, and
     * another project sees nothing.
     */
    @Test
    void aTaskIsOnlyAFileOfThatProjectsTasksDirectoryAndAHalfWrittenOneIsNotSeen() throws Exception {
        var inbox = new AgentTaskInbox(state, project);
        inbox.send("the task");
        Path tasks = state.resolve("agent-runs").resolve(project.toString()).resolve("tasks");
        Files.writeString(tasks.resolve("99999999999999999999-half.tmp"), "half written");

        assertEquals("the task", inbox.newest().orElseThrow().text());
        try (Stream<Path> everything = Files.walk(state)) {
            assertTrue(everything.filter(Files::isRegularFile).allMatch(file -> file.startsWith(tasks)), "nothing is written outside the project's tasks directory");
        }
        assertFalse(new AgentTaskInbox(state, UUID.randomUUID()).newest().isPresent(), "another project does not see it");
    }

    // endregion
}
