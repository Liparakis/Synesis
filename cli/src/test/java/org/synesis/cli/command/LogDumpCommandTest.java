package org.synesis.cli.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.cli.command.CliHarness.Result;
import org.synesis.coordination.domain.conversation.ConversationMessage;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.project.ProjectLocation;

/**
 * {@code synesis log dump} on a project whose runtime is not running: it reads the files and prints one
 * {@code LOG_ENTRY=} line per entry, then the summary.
 */
class LogDumpCommandTest {

    // region Constants

    /**
     * The CLI profile directory name, relative to the temporary directory.
     */
    private static final String PROFILE = "cli-profile";

    // endregion

    // region Fields

    /**
     * The directory that holds the project and the profile.
     */
    @TempDir
    Path tmp;

    /**
     * The location of the initialized project.
     */
    private ProjectLocation location;

    /**
     * The project root, as the path string the commands take.
     */
    private String project;

    // endregion

    // region Setup

    /**
     * Initializes a project in a fresh directory before each test.
     */
    @BeforeEach
    void initProject() throws Exception {
        var root = Files.createDirectories(tmp.resolve("project"));
        location = new ProjectApplicationService().init(root).location();
        project = root.toString();
    }

    // endregion

    // region Helpers

    /**
     * Appends a conversation message to the project's coordination log, as an agent would send it.
     */
    private void agentSays(String text) throws Exception {
        var sender = UUID.randomUUID();
        var identity = location.loadOrCreateIdentity();
        location.openCoordinationStore().append(UUID.randomUUID(), PredictionEventType.CONVERSATION_MESSAGE_SENT,
                identity.nodeId(), ConversationMessage.encodeSent(UUID.randomUUID(), sender,
                        List.of(sender, UUID.randomUUID()), text), identity);
    }

    // endregion

    // region Tests

    /**
     * Proves that the dump prints one entry per log record in applied order, then the counts, and never the message
     * text.
     */
    @Test
    void printsEachEntryInAppliedOrderThenTheSummaryAndNeverTheMessageText() throws Exception {
        agentSays("hello there SECRET-WORDS");
        agentSays("second");

        var dump = CliHarness.run(tmp.resolve(PROFILE), "log", "dump", "--project", project);

        assertEquals(0, dump.exit(), dump.toString());
        var entries = dump.stdout().stream().filter(line -> line.startsWith("LOG_ENTRY=")).toList();
        assertEquals(2, entries.size(), dump.toString());
        assertTrue(entries.get(0).startsWith("LOG_ENTRY=pos=1 log=self "), entries.get(0));
        assertTrue(entries.get(1).startsWith("LOG_ENTRY=pos=2 log=self "), entries.get(1));
        assertTrue(entries.get(0).contains("type=CONVERSATION_MESSAGE_SENT"), entries.get(0));
        assertTrue(dump.stdout().contains("LOG_ENTRIES=2"), dump.toString());
        assertTrue(dump.stdout().contains("SUMMARY_LANES=0"), dump.toString());
        assertTrue(dump.stdout().stream().noneMatch(line -> line.contains("SECRET-WORDS")), dump.toString());
    }

    /**
     * Proves that filtering by a type other than the logged one prints no entries and leaves the lane summary
     * unchanged.
     */
    @Test
    void theTypeOptionFiltersEntriesOnly() throws Exception {
        agentSays("one");

        var none = CliHarness.run(tmp.resolve(PROFILE), "log", "dump", "--project", project, "--type",
                "work_intent_announced");

        assertEquals(0, none.exit(), none.toString());
        assertTrue(none.stdout().contains("LOG_ENTRIES=0"), none.toString());
        assertTrue(none.stdout().contains("SUMMARY_LANES=0"), none.toString());
    }

    /**
     * Proves that a project with no log entries dumps zero entries and still succeeds.
     */
    @Test
    void aProjectWithNoEntriesPrintsAnEmptyDump() {
        var dump = CliHarness.run(tmp.resolve(PROFILE), "log", "dump", "--project", project);

        assertEquals(0, dump.exit(), dump.toString());
        assertTrue(dump.stdout().contains("LOG_ENTRIES=0"), dump.toString());
    }

    // endregion
}
