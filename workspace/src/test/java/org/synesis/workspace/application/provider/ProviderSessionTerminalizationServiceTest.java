package org.synesis.workspace.application.provider;

import org.synesis.workspace.application.provider.ProviderSessionBindingService;

import org.synesis.workspace.application.provider.session.SessionAuthorityResolver;

import org.synesis.workspace.application.provider.session.ProviderSessionTerminalizationService;


import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;

import org.synesis.coordination.application.WorkIntentService;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.persistence.PredictionEventStore;

import org.synesis.link.identity.IdentityBootstrap;

import org.synesis.workspace.agent.AgentStatus;
import org.synesis.workspace.application.agent.session.AgentSessionService;
import org.synesis.workspace.application.agent.session.SessionResolutionRequest;
import org.synesis.workspace.application.agent.workflow.AgentNextActionService;
import org.synesis.workspace.application.agent.workflow.NextActionRequest;
import org.synesis.workspace.application.collaboration.WorkspaceCollaborationService;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.lifecycle.lease.SessionLeasePolicy;
import org.synesis.workspace.lifecycle.lease.SessionLeaseService;
import org.synesis.workspace.lifecycle.lease.SessionLeaseState;
import org.synesis.workspace.lifecycle.lease.SessionLeaseStore;
import org.synesis.workspace.test.ProviderTestSupport;
import org.synesis.workspace.test.TestGit;

/**
 * Verifies exact-session terminal sealing and its fail-closed blockers.
 */
class ProviderSessionTerminalizationServiceTest {

    // region Tests

    /**
     * A session that holds no authority is sealed, sealing again changes nothing, and a sealed session is told so,
     * refused authority and its lease still closes cleanly.
     */
    @Test
    void sealsAnAuthorityFreeSessionAndIsReplaySafe(@TempDir Path tempDir) throws Exception {
        ProjectLocation location = project(tempDir.resolve("terminal"));
        var bindingService = new ProviderSessionBindingService();
        ProviderSessionBindingService.Binding binding = bindingService.ensure(location, "codex", "terminal-chat").binding();
        var identity = new IdentityBootstrap(location.profile().resolve("link")).loadOrCreate().identity();
        var leaseService = new SessionLeaseService();
        leaseService.createOrRenewLease(location.root(), location.projectId().toString(), "codex", "terminal-chat", identity.nodeId(), binding.sessionId(), new SessionLeasePolicy());

        var service = new ProviderSessionTerminalizationService();
        var first = service.seal(location, binding, "terminal-chat", identity, "explicit_terminal");
        var second = service.seal(location, binding, "terminal-chat", identity, "explicit_terminal");

        assertEquals(ProviderSessionTerminalizationService.Outcome.SESSION_TERMINATED, first.outcome());
        assertEquals(first, second);
        assertTrue(new PredictionEventStore(location.root().resolve(".synesis/coordination"), location.projectId()).collaborationProjection().isSessionTerminal(binding.sessionId()));
        assertEquals(SessionLeaseState.TERMINAL_AUTHORITY_CONFIRMED, new SessionLeaseStore().load(location.root(), "terminal-chat").orElseThrow().leaseState());
        assertEquals("TERMINAL", bindingService.list(location, "codex").stream().filter(candidate -> candidate.sessionId().equals(binding.sessionId())).findFirst().orElseThrow().status());

        var ensure = new AgentSessionService().ensureSession(new SessionResolutionRequest(location.root(), "codex", "terminal-chat", null, false));
        assertEquals(AgentStatus.COMPLETED, ensure.status());
        assertEquals("SESSION_TERMINAL", ((java.util.Map<?, ?>) ensure.result()).get("state"));
        assertThrows(IllegalStateException.class, () -> new SessionAuthorityResolver(bindingService).resolve(location, "codex", "terminal-chat"));
        var next = new AgentNextActionService().getNextAction(new NextActionRequest(location.root(), "codex", "terminal-chat"));
        assertEquals(AgentStatus.COMPLETED, next.status());
        assertThrows(java.io.IOException.class,
                () -> new WorkIntentService(new PredictionEventStore(location.root().resolve(".synesis/coordination"), location.projectId()),
                        identity).heartbeat(WorkspaceCollaborationService.participantHandle(binding.sessionId())));

        new SessionLeaseService().markClosedCleanly(location.root(), "terminal-chat");
        assertEquals(SessionLeaseState.CLOSED_CLEANLY, new SessionLeaseStore().load(location.root(), "terminal-chat").orElseThrow().leaseState());
    }

    /**
     * An active lane and claim block the sealing of exactly that session.
     */
    @Test
    void activeIntentAndClaimBlockTheExactSession(@TempDir Path tempDir) throws Exception {
        ProjectLocation location = project(tempDir.resolve("blocked"));
        ProviderSessionBindingService.Binding binding = new ProviderSessionBindingService().ensure(location, "codex", "blocked-chat").binding();
        var identity = new IdentityBootstrap(location.profile().resolve("link")).loadOrCreate().identity();
        var store = new PredictionEventStore(location.root().resolve(".synesis/coordination"), location.projectId());
        new WorkIntentService(store, identity).announce(new WorkIntent(UUID.randomUUID(),
                location.projectId(),
                WorkspaceCollaborationService.participantHandle(binding.sessionId()),
                "codex",
                UUID.randomUUID(),
                "implement",
                "verify",
                binding.baseCommit(),
                List.of(ResourceSelector.pathExact("src/a.txt")),
                1,
                WorkIntent.Status.ANNOUNCED));

        var result = new ProviderSessionTerminalizationService().seal(location, binding, "blocked-chat", identity, "explicit_terminal");

        assertEquals(ProviderSessionTerminalizationService.Outcome.SESSION_TERMINATION_BLOCKED, result.outcome());
        assertTrue(result.blockers().contains("ACTIVE_INTENT"));
        assertTrue(result.blockers().contains("ACTIVE_CLAIM"));
    }

    // endregion

    // region Helpers

    /**
     * Creates a Git project with a committed README and returns its location.
     */
    private static ProjectLocation project(Path root) throws Exception {
        Files.createDirectories(root);
        org.synesis.workspace.test.TestGit.run(root, "init");
        Files.writeString(root.resolve("README.md"), "baseline\n");
        TestGit.run(root, "add", "README.md");
        TestGit.run(root, "config", "user.email", "synesis-test@example.invalid");
        TestGit.run(root, "config", "user.name", "Synesis Test");
        TestGit.run(root, "commit", "-m", "baseline");
        ProjectLocation location = new ProjectApplicationService().init(root).location();
        ProviderTestSupport.install(location, "codex");
        return location;
    }

    // endregion
}
