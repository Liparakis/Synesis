package org.synesis.workspace.application.agent.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.junit.jupiter.api.Test;

import org.synesis.workspace.application.provider.ProviderApplicationService;

/**
 * What the runner refuses before it starts anything: it is the one place both {@code agents run} and the page start agents.
 */
final class AgentRunnerTest {

    // region Fields

    /**
     * The runner under test, kept in a temporary directory so no real state is touched.
     */
    private final AgentRunner runner = new AgentRunner(new ProviderApplicationService(), java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "synesis-agent-runner-test"));

    // endregion

    // region Tests

    /**
     * An agent specification is the provider followed by an optional model and an optional effort.
     */
    @Test
    void agentSpecificationNamesProviderThenOptionalModelAndEffort() {
        assertEquals("codex", AgentRunner.parse("codex").provider());
        assertEquals("sonnet", AgentRunner.parse("claude:sonnet:low").options().model());
        assertEquals("low", AgentRunner.parse("claude:sonnet:low").options().effort());
        assertEquals("medium", AgentRunner.parse("codex::medium").options().effort());
    }

    /**
     * An unknown provider, an empty, null or over-long specification is refused with its own code.
     */
    @Test
    void malformedOrUnknownSpecificationsAreRefusedWithTheirCodes() {
        assertEquals("UNKNOWN_PROVIDER", assertThrows(AgentRunner.Refusal.class, () -> AgentRunner.parse("gemini")).code());
        assertEquals("AGENT_INVALID", assertThrows(AgentRunner.Refusal.class, () -> AgentRunner.parse("")).code());
        assertEquals("AGENT_INVALID", assertThrows(AgentRunner.Refusal.class, () -> AgentRunner.parse("claude:sonnet:low:extra")).code());
        assertEquals("AGENT_INVALID", assertThrows(AgentRunner.Refusal.class, () -> AgentRunner.parse(null)).code());
    }

    /**
     * A start needs between one and the maximum number of agents and a task that is not blank, and a refused start
     * launches nothing.
     */
    @Test
    void aStartNeedsBetweenOneAndTheMostAgentsAndANonBlankTaskOrNone() {
        assertEquals("AGENT_INVALID", assertThrows(AgentRunner.Refusal.class, () -> runner.start(location(), List.of(), "task")).code());
        assertEquals("AGENT_INVALID", assertThrows(AgentRunner.Refusal.class, () -> runner.start(location(), java.util.Collections.nCopies(AgentRunner.MAX_AGENTS + 1, "codex"), "task")).code());
        assertEquals("TASK_REQUIRED", assertThrows(AgentRunner.Refusal.class, () -> runner.start(location(), List.of("codex"), "  ")).code());
        assertEquals(List.of(), runner.runs(), "nothing was started");
    }

    /**
     * Stopping a run identifier this runner never started reports that nothing was stopped.
     */
    @Test
    void aRunThisRunnerDidNotStartCannotBeStopped() {
        assertFalse(runner.stop("run-" + java.util.UUID.randomUUID()));
    }

    // endregion

    // region Helpers

    /**
     * Builds a project location under the working directory without touching the disk.
     */
    private static org.synesis.workspace.application.project.ProjectLocation location() {
        java.nio.file.Path root = java.nio.file.Path.of("project").toAbsolutePath();
        return new org.synesis.workspace.application.project.ProjectLocation(root, root.resolve(".synesis"), root.resolve("project.json"), root.resolve(".synesis/local/profile"), java.util.UUID.randomUUID(),
                java.time.Instant.now());
    }

    // endregion
}
