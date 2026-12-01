package org.synesis.cli.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.SynesisCli;
import org.synesis.cli.terminal.ConsoleTerminal;
import org.synesis.cli.terminal.StatusRenderer;

import org.synesis.link.onboarding.Onboarding;

import org.synesis.projectrecord.domain.ProjectConfig;

import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;

/**
 * Exercises workspace CLI parsing, readiness, and project-state behavior.
 */
class WorkspaceCliTest {

    // region Fields

    /**
     * The temporary Git repository that serves as the project.
     */
    private Path tempDir;

    /**
     * The location of the initialized project.
     */
    private ProjectLocation location;

    /**
     * The service that binds provider sessions to lane worktrees.
     */
    private ProviderSessionBindingService bindingService;

    // endregion

    // region Helpers

    /**
     * Builds a runtime that writes to isolated buffers, with its onboarding profile in the given directory.
     */
    private static Invocation createInvocation(Path profile) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var terminal = new ConsoleTerminal(stream(out), stream(err));
        var renderer = new StatusRenderer(terminal);
        var runtime = new CliRuntime(new Onboarding(profile, renderer), terminal);
        return new Invocation(runtime, out, err);
    }

    /**
     * Wraps a byte buffer in a UTF-8 print stream that flushes on every line.
     */
    private static PrintStream stream(ByteArrayOutputStream target) {
        return new PrintStream(target, true, StandardCharsets.UTF_8);
    }

    /**
     * Runs Git in a directory and waits for it to end.
     */
    private static void runGit(Path root, String... args) throws Exception {
        String[] cmd = new String[args.length + 3];
        cmd[0] = "git";
        cmd[1] = "-C";
        cmd[2] = root.toString();
        System.arraycopy(args, 0, cmd, 3, args.length);
        var p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        p.waitFor();
    }

    // endregion

    // region Setup

    /**
     * Creates a Git repository with one commit, initializes a project in it and binds a Codex session before each test.
     */
    @BeforeEach
    void setUp() throws Exception {
        tempDir = Files.createTempDirectory("synesis-cli-broker-test-");
        runGit(tempDir, "init");
        runGit(tempDir, "config", "user.name", "Test User");
        runGit(tempDir, "config", "user.email", "test@example.com");
        Files.writeString(tempDir.resolve("README.md"), "# Test\n");
        runGit(tempDir, "add", "README.md");
        runGit(tempDir, "commit", "-m", "initial commit");

        var projectService = new ProjectApplicationService();
        location = projectService.init(tempDir).location();
        var projectId = location.projectId();
        new ProjectConfig(projectId, java.util.Set.of("sl1-" + "0".repeat(64))).save(location.profile().resolve("project.conf"));

        bindingService = new ProviderSessionBindingService();
        bindingService.ensure(location, "codex", null);
    }

    /**
     * Deletes the temporary repository, ignoring files that cannot be removed.
     */
    @AfterEach
    void tearDown() throws Exception {
        if (tempDir != null && Files.exists(tempDir)) {
            try (var paths = Files.walk(tempDir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                    }
                });
            }
        }
    }

    // endregion

    // region Tests

    /**
     * Proves that the installed CLI offers the workspace mutate operation with its target option.
     */
    @Test
    void test12InstalledCliContainsBrokerOperation() {
        var invocation = createInvocation(location.profile());

        var exit = SynesisCli.execute(new String[]{"workspace", "mutate", "--help"}, invocation.runtime());

        assertEquals(0, exit);
        assertTrue(invocation.output().contains("mutate"));
        assertTrue(invocation.output().contains("--target"));
    }

    /**
     * Proves that repeating a mutate request with the same idempotency key succeeds and returns the identical output.
     */
    @Test
    void test14RepeatedBrokerRequestWithSameIdempotencyKeyDoesNotDuplicateMutation() throws Exception {
        var binding = bindingService.list(location, "codex").getLast();
        var worktreePath = Path.of(binding.worktreePath());
        bindingService.verifyWorkspaceTrust(location, "codex", binding.sessionId(), worktreePath);

        var key = "idempotent-key-" + UUID.randomUUID();

        var inv1 = createInvocation(location.profile());
        var exit1 = SynesisCli.execute(new String[]{"workspace", "mutate", "--project", location.root().toString(), "--provider", "codex", "--target", "src/idempotent.txt", "--content", "first write", "--session",
                binding.sessionId(), "--idempotency-key", key}, inv1.runtime());

        assertEquals(0, exit1);
        var output1 = inv1.output();
        assertTrue(output1.contains("\"RESULT\":\"SUCCESS\""));

        var inv2 = createInvocation(location.profile());
        var exit2 = SynesisCli.execute(new String[]{"workspace", "mutate", "--project", location.root().toString(), "--provider", "codex", "--target", "src/idempotent.txt", "--content", "first write", "--session",
                binding.sessionId(), "--idempotency-key", key}, inv2.runtime());

        assertEquals(0, exit2);
        var output2 = inv2.output();
        assertEquals(output1, output2);
    }

    /**
     * Proves that a mutate request without a session is a usage error and writes nothing.
     */
    @Test
    void requiresAnExactSessionInsteadOfSelectingTheNewestBinding() {
        var invocation = createInvocation(location.profile());
        var exit = SynesisCli.execute(new String[]{"workspace", "mutate", "--project", location.root().toString(), "--target", "src/session-required.txt", "--content", "content"}, invocation.runtime());

        assertEquals(2, exit);
        assertFalse(Files.exists(location.root().resolve("src/session-required.txt")));
    }

    /**
     * Proves that a provider name that only prefixes another provider's name cannot use that provider's session.
     */
    @Test
    void aProviderNameThatOnlyPrefixesAnotherProviderDoesNotUseItsSession() throws Exception {
        var binding = bindingService.list(location, "codex").getLast();
        var worktree = Path.of(binding.worktreePath());
        bindingService.verifyWorkspaceTrust(location, "codex", binding.sessionId(), worktree);

        var invocation = createInvocation(location.profile());
        var exit = SynesisCli.execute(new String[]{"workspace", "mutate", "--project", location.root().toString(), "--provider", "co", "--session", binding.sessionId(), "--target", "src/prefix-provider.txt",
                "--content", "content"}, invocation.runtime());

        assertEquals(2, exit);
        assertTrue(invocation.output().contains("SESSION_UNBOUND"), invocation.output());
        assertFalse(Files.exists(worktree.resolve("src/prefix-provider.txt")), "codex's session must not write for a provider named co");
    }

    /**
     * Proves that one idempotency key cannot be reused for different content and leaves the first write in place.
     */
    @Test
    void rejectsReusingOneIdempotencyKeyForDifferentMutationContent() throws Exception {
        var binding = bindingService.list(location, "codex").getLast();
        var worktree = Path.of(binding.worktreePath());
        bindingService.verifyWorkspaceTrust(location, "codex", binding.sessionId(), worktree);
        var key = "reused-key-" + UUID.randomUUID();

        var first = createInvocation(location.profile());
        var firstExit = SynesisCli.execute(new String[]{"workspace", "mutate", "--project", location.root().toString(), "--provider", "codex", "--session", binding.sessionId(), "--target", "src/idempotency-conflict.txt",
                "--content", "first", "--idempotency-key", key}, first.runtime());
        assertEquals(0, firstExit);

        var second = createInvocation(location.profile());
        var secondExit = SynesisCli.execute(new String[]{"workspace", "mutate", "--project", location.root().toString(), "--provider", "codex", "--session", binding.sessionId(), "--target",
                "src/idempotency-conflict.txt", "--content", "different", "--idempotency-key", key}, second.runtime());

        assertEquals(2, secondExit);
        assertTrue(second.output().contains("IDEMPOTENCY_KEY_REUSED"));
        assertEquals("first", Files.readString(worktree.resolve("src/idempotency-conflict.txt")));
    }

    /**
     * Proves that two simultaneous requests with one key and different content apply exactly one of them and report the
     * reuse for the other.
     */
    @Test
    void concurrentRequestsWithOneKeyApplyAtMostOneDistinctMutation() throws Exception {
        var binding = bindingService.list(location, "codex").getLast();
        var worktree = Path.of(binding.worktreePath());
        bindingService.verifyWorkspaceTrust(location, "codex", binding.sessionId(), worktree);
        var key = "concurrent-key-" + UUID.randomUUID();
        var first = createInvocation(location.profile());
        var second = createInvocation(location.profile());
        var start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var firstRun = workers.submit(() -> {
                start.await();
                return SynesisCli.execute(new String[]{"workspace", "mutate", "--project", location.root().toString(), "--provider", "codex", "--session", binding.sessionId(), "--target",
                        "src/concurrent-idempotency.txt", "--content", "first", "--idempotency-key", key}, first.runtime());
            });
            var secondRun = workers.submit(() -> {
                start.await();
                return SynesisCli.execute(new String[]{"workspace", "mutate", "--project", location.root().toString(), "--provider", "codex", "--session", binding.sessionId(), "--target",
                        "src/concurrent-idempotency.txt", "--content", "second", "--idempotency-key", key}, second.runtime());
            });
            start.countDown();
            int firstExit = firstRun.get(30, TimeUnit.SECONDS);
            int secondExit = secondRun.get(30, TimeUnit.SECONDS);
            assertEquals(1, (firstExit == 0 ? 1 : 0) + (secondExit == 0 ? 1 : 0));
            assertTrue(first.output().contains("IDEMPOTENCY_KEY_REUSED") || second.output().contains("IDEMPOTENCY_KEY_REUSED"));
            var persisted = Files.readString(worktree.resolve("src/concurrent-idempotency.txt"));
            assertTrue("first".equals(persisted) || "second".equals(persisted));
        } finally {
            workers.shutdownNow();
        }
    }

    /**
     * Proves that a target outside the worktree is rejected as a path traversal before the create-only precondition is
     * evaluated, and the outside file is untouched.
     */
    @Test
    void traversalPreconditionsAreEvaluatedOnlyAfterBrokerPathValidation() throws Exception {
        var binding = bindingService.list(location, "codex").getLast();
        var worktree = Path.of(binding.worktreePath());
        bindingService.verifyWorkspaceTrust(location, "codex", binding.sessionId(), worktree);
        var outsideFile = location.root().resolve("outside-worktree.json");
        Files.writeString(outsideFile, "private marker");
        var target = worktree.relativize(outsideFile).toString();
        var invocation = createInvocation(location.profile());

        var exit = SynesisCli.execute(new String[]{"workspace", "mutate", "--project", location.root().toString(), "--provider", "codex", "--session", binding.sessionId(), "--target", target, "--create-only"},
                invocation.runtime());

        assertEquals(2, exit);
        assertTrue(invocation.output().contains("PATH_TRAVERSAL_REJECTED"));
        assertFalse(invocation.output().contains("FILE_ALREADY_EXISTS"));
        assertEquals("private marker", Files.readString(outsideFile));
    }

    /**
     * Proves that an idempotency key that would resolve to another JSON file neither reads nor overwrites it.
     */
    @Test
    void idempotencyKeyCannotTraverseIntoAnotherJsonFile() throws Exception {
        var evidenceDirectory = location.synesisDirectory().resolve("local/evidence/codex").toAbsolutePath().normalize();
        var sentinel = location.root().resolve("cache-sentinel.json").toAbsolutePath().normalize();
        var sentinelContents = "{\"PRIVATE_CACHE_MARKER\":true}";
        Files.writeString(sentinel, sentinelContents);
        var relative = evidenceDirectory.relativize(sentinel);
        var parents = java.util.stream.StreamSupport.stream(relative.spliterator(), false).filter(part -> "..".equals(part.toString())).count();
        var separator = evidenceDirectory.getFileSystem().getSeparator();
        var traversalKey = String.join(separator, java.util.Collections.nCopies(Math.toIntExact(parents + 2), "..")) + separator + "cache-sentinel";
        var oldCacheResolution = evidenceDirectory.resolve("idempotency-" + traversalKey + ".json").normalize();
        assertEquals(sentinel, oldCacheResolution);

        var binding = bindingService.list(location, "codex").getLast();
        var invocation = createInvocation(location.profile());
        var exit = SynesisCli.execute(new String[]{"workspace", "mutate", "--project", location.root().toString(), "--provider", "codex", "--session", binding.sessionId(), "--target", "src/cache-probe.txt", "--content",
                "probe", "--idempotency-key", traversalKey}, invocation.runtime());

        assertFalse(invocation.output().contains(sentinelContents));
        assertEquals(sentinelContents, Files.readString(sentinel));
        assertTrue(exit != 0);
    }

    // endregion

    // region Types

    /**
     * Holds isolated streams and runtime for one workspace CLI invocation.
     */
    private record Invocation(CliRuntime runtime, ByteArrayOutputStream out, ByteArrayOutputStream err) {

        /**
         * Returns what the command printed on standard output.
         */
        private String output() {
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    // endregion
}
