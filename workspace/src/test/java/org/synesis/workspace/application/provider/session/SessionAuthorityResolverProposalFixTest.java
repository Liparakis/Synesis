package org.synesis.workspace.application.provider.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.test.TestGit;

/**
 * Proves that a session ID is not a connection credential: only the connection evidence itself resolves a binding.
 */
class SessionAuthorityResolverProposalFixTest {

    // region Constants

    /**
     * The provider every binding in these tests belongs to.
     */
    private static final String PROVIDER = "codex";

    /**
     * The connection evidence the binding is created from.
     */
    private static final String CONNECTION = "conn-instance-proposal-fix";

    // endregion

    // region Fields

    /**
     * The repository each test initializes as a project.
     */
    @TempDir
    private Path repository;

    /**
     * The initialized project.
     */
    private ProjectLocation location;

    /**
     * The binding created from {@link #CONNECTION}.
     */
    private ProviderSessionBindingService.Binding binding;

    /**
     * The resolver under test.
     */
    private SessionAuthorityResolver resolver;

    // endregion

    // region Setup

    /**
     * Creates a one-commit repository, initializes it, and binds one connection.
     *
     * @throws Exception when the fixture cannot be created
     */
    @BeforeEach
    void setUp() throws Exception {
        TestGit.run(repository, "init");
        TestGit.run(repository, "config", "user.name", "Test User");
        TestGit.run(repository, "config", "user.email", "test@example.com");
        Files.writeString(repository.resolve("README.md"), "# Test\n");
        TestGit.run(repository, "add", "README.md");
        TestGit.run(repository, "commit", "-m", "initial commit");
        location = new ProjectApplicationService().init(repository).location();
        var bindings = new ProviderSessionBindingService();
        binding = bindings.ensure(location, PROVIDER, CONNECTION).binding();
        resolver = new SessionAuthorityResolver(bindings);
    }

    // endregion

    // region Tests

    /**
     * A session ID read from a worktree marker no longer passes as the connection that owns it, on any resolution.
     */
    @Test
    void aSessionIdIsRefusedAsAConnectionIdentity() {
        var sessionId = binding.sessionId();

        assertEquals("SESSION_NOT_FOUND", assertThrows(IllegalStateException.class, () -> resolver.resolve(location, PROVIDER, sessionId)).getMessage());
        assertEquals("SESSION_NOT_FOUND", assertThrows(IllegalStateException.class, () -> resolver.resolveReview(location, PROVIDER, sessionId)).getMessage());
        assertEquals("SESSION_NOT_FOUND", assertThrows(IllegalStateException.class, () -> resolver.resolveCompleted(location, PROVIDER, sessionId)).getMessage());
    }

    /**
     * The real connection evidence still resolves, and an in-process caller can reload the authenticated session by ID.
     *
     * @throws Exception when state cannot be read
     */
    @Test
    void theConnectionEvidenceAndAnAuthenticatedSessionStillResolve() throws Exception {
        assertEquals(binding.sessionId(), resolver.resolve(location, PROVIDER, CONNECTION).sessionId());
        assertEquals(binding.sessionId(), resolver.resolveAuthenticatedSession(location, PROVIDER, binding.sessionId()).sessionId());
    }

    // endregion
}
