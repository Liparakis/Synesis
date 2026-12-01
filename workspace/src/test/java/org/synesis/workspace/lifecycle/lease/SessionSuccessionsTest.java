package org.synesis.workspace.lifecycle.lease;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.workspace.application.ProjectApplicationService;
/**
 * Verifies the durable record of which earlier connection of the same agent a connection continues.
 */
class SessionSuccessionsTest {

    // region Constants

    /**
     * Directory name of the initialised control checkout under the temporary directory.
     */
    private static final String CONTROL_REPO = "control-repo";

    // endregion

    // region Tests

    /**
     * Proves a recorded continuation is read back per connection, the first connection continues nothing, and no succession is reported until the binding service has a session for it.
     */
    @Test
    void aConnectionRemembersWhichEarlierConnectionOfTheSameAgentItContinues(@TempDir Path temp) throws Exception {
        var root = temp.resolve(CONTROL_REPO);
        Files.createDirectories(root);
        new ProjectApplicationService().init(root);

        assertEquals(Optional.empty(), SessionSuccessions.continuedFrom(root, "conn-2"), "nothing is recorded before a controller resumes an agent");
        SessionSuccessions.continueConnection(root, "conn-2", "conn-1");
        SessionSuccessions.continueConnection(root, "conn-4", "conn-3");

        assertEquals(Optional.of("conn-1"), SessionSuccessions.continuedFrom(root, "conn-2"));
        assertEquals(Optional.of("conn-3"), SessionSuccessions.continuedFrom(root, "conn-4"));
        assertEquals(Optional.empty(), SessionSuccessions.continuedFrom(root, "conn-1"), "the first connection continues nothing");
        assertEquals(Optional.of(Map.of()), SessionSuccessions.predecessors(root), "a continuation is not a succession until the binding service has a session for it");
    }

    /**
     * Proves a torn final line is ignored, the next record starts on its own line, and a fragment that is not a pair makes the whole succession map absent.
     */
    @Test
    void aFinalLineCutOffByACrashIsAbsentAndTheNextRecordStartsOnItsOwnLine(@TempDir Path temp) throws Exception {
        var root = temp.resolve(CONTROL_REPO);
        Files.createDirectories(root);
        new ProjectApplicationService().init(root);
        SessionSuccessions.record(root, "old-1", "new-1");
        Path file = SessionLeaseStore.resolveLeasesDirectory(root.toAbsolutePath().normalize()).resolve("successions.txt");

        Files.writeString(file, "abc", StandardOpenOption.APPEND);
        assertEquals(Optional.of(Map.of("new-1", "old-1")), SessionSuccessions.predecessors(root));

        SessionSuccessions.record(root, "old-2", "new-2");
        assertEquals(List.of("new-1 old-1", "abc", "new-2 old-2"), Files.readAllLines(file));
        assertEquals(Optional.empty(), SessionSuccessions.predecessors(root), "the fragment is now a complete line that is not a pair");
    }

    // endregion
}
