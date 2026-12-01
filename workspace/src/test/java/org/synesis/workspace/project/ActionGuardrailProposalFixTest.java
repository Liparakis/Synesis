package org.synesis.workspace.project;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.projectrecord.domain.ProjectConfig;
import org.synesis.projectrecord.domain.ProjectConstraint;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.constraint.ConstraintApplicationService;
import org.synesis.workspace.test.TestGit;

/**
 * Proves that judging several paths against one reading of the constraints answers each path as judging it alone does.
 */
class ActionGuardrailProposalFixTest {

    // region Tests

    /**
     * A blocked, a warned, an allowed and a blank path get the same answers and messages together as one by one.
     *
     * @param repository the test's repository
     * @throws Exception when the fixture cannot be created
     */
    @Test
    void severalPathsAreAnsweredAsEachAloneIs(@TempDir Path repository) throws Exception {
        TestGit.run(repository, "init");
        TestGit.run(repository, "config", "user.name", "Test User");
        TestGit.run(repository, "config", "user.email", "test@example.com");
        Files.writeString(repository.resolve("README.md"), "# Test\n");
        TestGit.run(repository, "add", "README.md");
        TestGit.run(repository, "commit", "-m", "initial commit");
        var location = new ProjectApplicationService().init(repository).location();
        new ProjectConfig(location.projectId(), Set.of("sl1-" + "0".repeat(64))).save(location.profile().resolve("project.conf"));
        var constraints = new ConstraintApplicationService();
        constraints.create(location, "Block secrets", "No edits", "src/secret.txt", ProjectConstraint.Effect.BLOCK);
        constraints.create(location, "Warn docs", "Careful", "docs/guide.md", ProjectConstraint.Effect.WARN);
        var requests = List.of("src/secret.txt", "docs/guide.md", "src/free.txt", " ").stream()
                .map(path -> new ActionGuardrail.Request(repository, path, "Write", null)).toList();

        var together = ActionGuardrail.evaluate(location.profile(), requests, null, null);

        assertEquals(requests.stream().map(request -> summary(ActionGuardrail.evaluate(location.profile(), request))).toList(), together.stream().map(ActionGuardrailProposalFixTest::summary).toList());
        assertEquals(List.of(ActionGuardrail.Outcome.BLOCKED, ActionGuardrail.Outcome.WARNING, ActionGuardrail.Outcome.ALLOWED, ActionGuardrail.Outcome.INVALID_INPUT),
                together.stream().map(ActionGuardrail.Response::outcome).toList());
    }

    // endregion

    // region Helpers

    /**
     * Describes a response by what a hook shows: its outcome, message and the titles of its constraints, since a
     * constraint read twice is two objects.
     *
     * @param response the response
     * @return its description
     */
    private static String summary(ActionGuardrail.Response response) {
        return response.outcome() + "|" + response.message() + "|" + (response.blockingConstraint() == null ? null : response.blockingConstraint().title()) + "|"
                + (response.warningConstraint() == null ? null : response.warningConstraint().title());
    }

    // endregion
}
