package org.synesis.cli.command.coordination;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.application.WorkIntentService;

/**
 * Scenario S7 of ADR-0102 item 1, from the real run s5-run15 (PC and VM, 2026-10-19): a Codex agent whose lane held finished
 * but unpublished work was resumed after its publication was refused as stale, asked for its next action, and was told to
 * wait for the review of another lane's snapshot. It stopped, its lane was held, and {@code NOTES.md} never landed. The wait was
 * the integration pass's answer for its computer's own snapshots, shown to a caller who had a step of its own.
 *
 * <p>Here one computer holds two lanes. One agent has published and its session has ended (so nobody can be admitted to review
 * its snapshot). The other has written its file and has not published: its next action must be its own, and it must publish.</p>
 */
@Timeout(240)
final class LaneWithWorkWaitsForNoOtherLaneScenarioTest {

    // region Fields

    /**
     * The temporary directory under which the lab builds the computers of the scenario.
     */
    @TempDir
    Path temp;

    /**
     * The lab of linked computers that the scenario drives.
     */
    private ScenarioLab lab;

    // endregion

    // region Setup

    /**
     * Opens a lab of linked computers before each test.
     */
    @BeforeEach
    void linkedComputers() throws Exception {
        lab = ScenarioLab.open(temp);
    }

    /**
     * Closes the lab, so no computer outlives its test.
     */
    @AfterEach
    void stop() {
        lab.close();
    }

    // endregion

    // region Tests

    /**
     * Proves that a lane holding unpublished work is offered its own next step rather than a wait for another lane's
     * review, and that it can then publish.
     */
    @Test
    void aLaneWithUnpublishedWorkIsNotToldToWaitForAnotherLanesReview() throws Exception {
        var published = lab.agent(lab.owner, "published");
        var writing = lab.agent(lab.owner, "writing");

        published.claim("Write a.txt", "a.txt");
        writing.claim("Write b.txt", "b.txt");
        published.create("a.txt", "a\n");
        writing.create("b.txt", "b\n");
        published.publish();

        // Its author's session ended and the lane is held: nobody is offered its snapshot to review (the author cannot answer), so
        // the integration pass's wait for review is all that was left to show.
        new WorkIntentService(lab.owner.store(), lab.owner.node).suspend(published.participant());

        var next = writing.next();
        assertNotEquals("wait", next.get("nextAction"), "a lane that has not published is not told to wait for another lane's review: " + next);
        assertNotEquals(Boolean.TRUE, ScenarioAgent.inner(next).get("reviewPending"), "what is pending is another lane's: " + next);

        assertEquals("REVIEW_PENDING", ScenarioAgent.inner(writing.finish()).get("snapshotState"), "it can publish: its own step was shown");
    }

    // endregion
}
