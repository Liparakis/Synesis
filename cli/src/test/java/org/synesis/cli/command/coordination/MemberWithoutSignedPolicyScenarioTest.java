package org.synesis.cli.command.coordination;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.workspace.lifecycle.process.GitProcessRunner;

/**
 * The real runs sbx-run4 and s5-run31 (VM, 2026-10-27): the owner never signed a policy, because {@code init} cannot ask
 * for a passphrase, and the member's every {@code ensure_session} with a task failed with {@code internal_failure}. A
 * member admitted by the owner applies the same rule as the owner: with no baseline in the log, the committed file is the
 * policy.
 */
@Timeout(240)
final class MemberWithoutSignedPolicyScenarioTest {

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
     * Opens a lab of linked computers whose owner never signed a policy before each test.
     */
    @BeforeEach
    void linkedComputersWithNoSignedPolicy() throws Exception {
        lab = ScenarioLab.open(temp, false);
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
     * Proves that a member of a project with no signed policy claims and finishes a task without an internal failure,
     * and its file reaches the main branch of both computers.
     */
    @Test
    void aMemberOfAProjectWithNoSignedPolicyClaimsAndFinishesATask() throws Exception {
        var agent = lab.agent(lab.friend, "member-agent");

        agent.claim("Write member.txt", "member.txt");
        agent.create("member.txt", "from the member\n");
        var finished = agent.finish();

        assertTrue(!"internal_failure".equals(String.valueOf(finished.get("reason"))), "the member's finish is not an internal failure: " + finished);
        lab.await("the member's file is on both computers' main", () -> {
            try {
                return "from the member".equals(GitProcessRunner.run(lab.owner.location.root(), "show", lab.branch + ":member.txt").strip())
                        && "from the member".equals(GitProcessRunner.run(lab.friend.location.root(), "show", lab.branch + ":member.txt").strip());
            } catch (Exception notYet) {
                return false;
            }
        });
        assertEquals("from the member", GitProcessRunner.run(lab.owner.location.root(), "show", lab.branch + ":member.txt").strip());
    }

    // endregion
}
