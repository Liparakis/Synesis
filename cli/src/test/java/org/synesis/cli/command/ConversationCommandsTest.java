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
import org.synesis.coordination.domain.operator.OperatorRequest;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.persistence.PredictionEventStore;

import org.synesis.link.identity.NodeIdentity;

import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.project.ProjectLocation;

/**
 * What the operator sees of the conversations between agents and of a request an agent put to
 * them, and how they close it (ADR-0093).
 */
class ConversationCommandsTest {

    // region Constants

    /**
     * A line that would pass as an operator request if a lane's text could start a line.
     */
    private static final String FORGED = "OPERATOR_REQUEST=forged STATE=OPEN CONDITION=control_checkout_foreign_changes";

    /**
     * Text that smuggles a line break, a forged record line and a terminal escape sequence after real text.
     */
    private static final String SMUGGLED = "\n" + FORGED + "\nclear\u001b[2Jdone";

    /**
     * The CLI profile directory name, relative to the temporary directory.
     */
    private static final String PROFILE = "cli-profile";

    /**
     * The first conversation participant.
     */
    private static final UUID FIRST = UUID.randomUUID();

    /**
     * The second conversation participant.
     */
    private static final UUID SECOND = UUID.randomUUID();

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
     * Runs a CLI command against the test profile.
     */
    private Result run(String... arguments) {
        return CliHarness.run(tmp.resolve(PROFILE), arguments);
    }

    /**
     * Appends an event of the given type to the project's coordination log, signed by the project's identity.
     */
    private void append(PredictionEventType type, byte[] payload) throws Exception {
        var store = location.openCoordinationStore();
        var identity = location.loadOrCreateIdentity();
        store.append(UUID.randomUUID(), type, identity.nodeId(), payload, identity);
    }

    /**
     * Appends a conversation message from a sender to a set of members.
     */
    private void say(UUID sender, List<UUID> members, String text) throws Exception {
        append(PredictionEventType.CONVERSATION_MESSAGE_SENT, ConversationMessage.encodeSent(UUID.randomUUID(), sender, members, text));
    }

    // endregion

    // region Tests

    /**
     * Proves that the conversations command lists each conversation, and that naming one prints only its messages.
     */
    @Test
    void conversationsListsEachConversationAndAnIdentifierPrintsItsMessages() throws Exception {
        say(FIRST, List.of(FIRST, SECOND), "does listing create the store file?");
        say(SECOND, List.of(FIRST, SECOND), "no\nit only reads");
        say(FIRST, List.of(FIRST, SECOND, UUID.randomUUID()), "another group");
        var pair = ConversationMessage.conversationOf(List.of(FIRST, SECOND));

        var listed = run("conversations", "--project", project);

        assertEquals(0, listed.exit(), listed.toString());
        assertEquals("CONVERSATIONS=2", listed.stdout().getFirst());
        assertTrue(listed.stdout().stream().anyMatch(line -> line.startsWith("CONVERSATION=" + pair + " MESSAGES=2 ")), listed.stdout().toString());

        var shown = run("conversations", pair.toString(), "--project", project);

        assertEquals(0, shown.exit(), shown.toString());
        assertEquals("CONVERSATION=" + pair + " MESSAGES=2", shown.stdout().getFirst());
        assertEquals(List.of("TEXT=does listing create the store file?", "TEXT=no", "TEXT=it only reads"), shown.stdout().stream().filter(line -> line.startsWith("TEXT=")).toList());
        assertEquals(2, shown.stdout().stream().filter(line -> line.startsWith("MESSAGE=")).count());
        assertTrue(shown.stdout().stream().noneMatch(line -> line.contains("another group")), "only that conversation is printed");
    }

    /**
     * Proves that an unknown and a malformed conversation identifier both fail with CONVERSATION_NOT_FOUND.
     */
    @Test
    void anUnknownOrMalformedConversationIdentifierFails() {
        var unknown = run("conversations", UUID.randomUUID().toString(), "--project", project);
        var malformed = run("conversations", "not-an-id", "--project", project);

        assertTrue(unknown.exit() != 0 && unknown.stderr().getFirst().startsWith("CONVERSATION_NOT_FOUND="), unknown.toString());
        assertTrue(malformed.exit() != 0 && malformed.stderr().getFirst().startsWith("CONVERSATION_NOT_FOUND="), malformed.toString());
    }

    /**
     * Proves that the operator list names the lane that raised a request, that closing it succeeds, and that closing it
     * again fails.
     */
    @Test
    void operatorCloseClosesARequestALaneRaisedAndListShowsWhichLaneRaisedIt() throws Exception {
        var asked = OperatorRequest.askedByLane("opr_lane000000000001", FIRST.toString(), "Which license?", "participant agt_x");
        append(PredictionEventType.OPERATOR_REQUEST_RAISED, asked.encodeRaised());

        var listed = run("operator", "list", "--project", project);
        assertTrue(listed.stdout().contains("RAISED_BY_LANE=" + FIRST), listed.stdout().toString());
        assertTrue(listed.stdout().contains("OPERATOR_REQUEST=opr_lane000000000001 STATE=OPEN CONDITION=lane_asks_operator"), listed.stdout().toString());

        var closed = run("operator", "close", asked.id(), "--because", "answered by phone", "--project", project);

        assertEquals(0, closed.exit(), closed.toString());
        assertEquals(List.of("OPERATOR_REQUEST_CLOSED=" + asked.id()), closed.stdout());
        assertTrue(location.openCoordinationStore().operatorRequestProjection().open().isEmpty());
        var again = run("operator", "close", asked.id(), "--project", project);
        assertTrue(again.exit() != 0 && again.stderr().getFirst().startsWith("OPERATOR_REQUEST_NOT_CLOSED="), again.toString());
    }

    /**
     * Proves that the operator cannot close a request that Synesis itself raised.
     */
    @Test
    void operatorCloseRefusesARequestSynesisRaised() throws Exception {
        var synesis = OperatorRequest.raised("opr_synesis000000001", OperatorRequest.BOUND_CONSUMER_ABSENT, "a consumer is absent", "");
        append(PredictionEventType.OPERATOR_REQUEST_RAISED, synesis.encodeRaised());

        var refused = run("operator", "close", synesis.id(), "--project", project);

        assertTrue(refused.exit() != 0 && refused.stderr().getFirst().startsWith("OPERATOR_REQUEST_NOT_CLOSED="), refused.toString());
        assertEquals(1, location.openCoordinationStore().operatorRequestProjection().open().size());
    }

    /**
     * Proves that smuggled line breaks and escape sequences in a lane's request text are neutralized in the operator
     * list.
     */
    @Test
    void textALaneWroteCannotAddLinesThatReadAsRecordsOrDriveTheTerminalInOperatorList() throws Exception {
        var asked = OperatorRequest.askedByLane("opr_lane000000000002", FIRST.toString(), "Which license?" + SMUGGLED, "participant agt_x");
        append(PredictionEventType.OPERATOR_REQUEST_RAISED, asked.encodeRaised());

        var listed = run("operator", "list", "--project", project);

        assertEquals(0, listed.exit(), listed.toString());
        assertEquals("OPERATOR_REQUESTS=1", listed.stdout().getFirst());
        assertEquals(List.of("SUMMARY=Which license?", "SUMMARY=" + FORGED, "SUMMARY=clear [2Jdone"), listed.stdout().stream().filter(line -> line.startsWith("SUMMARY=")).toList());
        assertTrue(listed.stdout().stream().noneMatch(line -> line.startsWith("OPERATOR_REQUEST=forged")), listed.stdout().toString());
        assertTrue(listed.stdout().stream().noneMatch(line -> line.indexOf('\u001b') >= 0), "no escape character reaches the terminal");
    }

    /**
     * Proves that smuggled line breaks and escape sequences in a message are neutralized when a conversation is shown.
     */
    @Test
    void textALaneWroteCannotAddLinesThatReadAsRecordsOrDriveTheTerminalInAConversation() throws Exception {
        say(FIRST, List.of(FIRST, SECOND), "hello" + SMUGGLED);
        var pair = ConversationMessage.conversationOf(List.of(FIRST, SECOND));

        var shown = run("conversations", pair.toString(), "--project", project);

        assertEquals(0, shown.exit(), shown.toString());
        assertEquals(List.of("TEXT=hello", "TEXT=" + FORGED, "TEXT=clear [2Jdone"), shown.stdout().stream().filter(line -> line.startsWith("TEXT=")).toList());
        assertTrue(shown.stdout().stream().noneMatch(line -> line.startsWith("OPERATOR_REQUEST=forged")), shown.stdout().toString());
        assertTrue(shown.stdout().stream().noneMatch(line -> line.indexOf('\u001b') >= 0), "no escape character reaches the terminal");
    }

    // endregion
}
