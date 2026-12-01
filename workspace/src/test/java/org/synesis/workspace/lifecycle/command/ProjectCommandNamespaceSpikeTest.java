package org.synesis.workspace.lifecycle.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.workspace.lifecycle.lease.SessionProcessIdentity;

/**
 * Tests the first bounded durable-command namespace implementation spike.
 */
class ProjectCommandNamespaceSpikeTest {

    // region Constants

    /**
     * Directory name of the command namespace root under the temporary directory.
     */
    private static final String COMMANDS_DIRECTORY = "commands";

    /**
     * Directory name of the physical worktree under the temporary directory.
     */
    private static final String WORKTREE_DIRECTORY = "worktree";

    // endregion

    // region Tests

    /**
     * Proves the namespace and worktree lock files exist, the index is replaced in place, and the lock file keeps its file identity.
     */
    @Test
    void publishesPermanentLocksAndAtomicallyReplacesMetadata(@TempDir Path temp) throws Exception {
        ProjectCommandNamespace namespace = ProjectCommandNamespace.open(temp.resolve(COMMANDS_DIRECTORY));

        Path namespaceLock = namespace.namespaceLockPath();
        assertTrue(Files.isRegularFile(namespaceLock));
        assertTrue(Files.isRegularFile(namespace.worktreeLockPath("worktree-a")));
        Object namespaceFileKey = Files.readAttributes(namespaceLock, "basic:fileKey")
                .get("fileKey");

        namespace.writeIndex(Map.of("scopeCount", 1L));
        namespace.writeIndex(Map.of("scopeCount", 2L));

        assertEquals(2L,
                ((Number) namespace.readIndex()
                        .get("scopeCount")).longValue());
        assertEquals(namespaceFileKey,
                Files.readAttributes(namespaceLock, "basic:fileKey")
                        .get("fileKey"));
        namespace.close();
    }

    /**
     * Proves a namespace file with a newer schema version is refused when its index is read.
     */
    @Test
    void rejectsUnsupportedNewerFormat(@TempDir Path temp) throws Exception {
        ProjectCommandNamespace namespace = ProjectCommandNamespace.open(temp.resolve(COMMANDS_DIRECTORY));
        Map<String, Object> newer = new java.util.LinkedHashMap<>();
        newer.put("schemaVersion", 99L);
        newer.put("scopeCount", 0L);
        Files.writeString(namespace.root()
                        .resolve("namespace.json"),
                org.synesis.workspace.infrastructure.json.ProviderJson.write(
                        CommandDurableFormat.withIntegrity(newer)));

        assertThrows(CommandFormatException.class, namespace::readIndex);
        namespace.close();
    }

    /**
     * Proves a string and a number request id never collide and a boolean request id is refused.
     */
    @Test
    void canonicalizesTypedRequestIdsWithoutCollisions() {
        assertNotEquals(ProjectCommandCanonicalizer.requestId("1"),
                ProjectCommandCanonicalizer.requestId(1L));
        assertEquals("s:request", ProjectCommandCanonicalizer.requestId("request"));
        assertEquals("n:1", ProjectCommandCanonicalizer.requestId(1L));
        assertThrows(IllegalArgumentException.class,
                () -> ProjectCommandCanonicalizer.requestId(true));
    }

    /**
     * Proves anchors captured for different connection nonces get different ids while sharing the scope and creation time.
     */
    @Test
    void freshProcessAnchorsDoNotReuseConnectionIdentity() {
        ProjectCommandProcessAnchor first = ProjectCommandProcessAnchor.capture(
                "scope-a", new SessionProcessIdentity(1L, "java", "java", 2L, "nonce-a"), 10L);
        ProjectCommandProcessAnchor second = ProjectCommandProcessAnchor.capture(
                "scope-a", new SessionProcessIdentity(1L, "java", "java", 2L, "nonce-b"), 10L);

        assertNotEquals(first.anchorId(), second.anchorId());
        assertEquals(first.scopeLocator(), second.scopeLocator());
        assertEquals(10L, first.createdAtEpochMillis());
    }

    /**
     * Proves a published scope and a written anchor read back equal and the scope has its file and records directory.
     */
    @Test
    void persistsAndVerifiesProcessAnchorAndScope(@TempDir Path temp) throws Exception {
        ProjectCommandNamespace namespace = ProjectCommandNamespace.open(temp.resolve(COMMANDS_DIRECTORY));
        PhysicalWorktreeIdentity worktree = PhysicalWorktreeIdentity.capture(
                Files.createDirectories(temp.resolve(WORKTREE_DIRECTORY)));
        namespace.publishScope(worktree);
        ProjectCommandProcessAnchor anchor = ProjectCommandProcessAnchor.capture(
                worktree.locator(), new SessionProcessIdentity(1L, "java", "java", 2L, "nonce"), 10L);

        namespace.writeAnchor(anchor);

        assertEquals(anchor, namespace.readAnchor(anchor.anchorId()));
        assertTrue(Files.isRegularFile(namespace.scopesPath()
                .resolve(worktree.locator())
                .resolve("scope.json")));
        assertTrue(Files.isDirectory(namespace.scopesPath()
                .resolve(worktree.locator())
                .resolve("records")));
        namespace.close();
    }

    /**
     * Proves two spellings of one path capture the same version-1 locator and real path.
     */
    @Test
    void sameRealPathHasStableVersionedLocator(@TempDir Path temp) throws Exception {
        var worktree = Files.createDirectories(temp.resolve(WORKTREE_DIRECTORY));
        PhysicalWorktreeIdentity first = PhysicalWorktreeIdentity.capture(worktree);
        PhysicalWorktreeIdentity second = PhysicalWorktreeIdentity.capture(worktree.resolve("."));

        assertEquals(first.locator(), second.locator());
        assertEquals(first.realPath(), second.realPath());
        assertTrue(first.locator()
                .startsWith("v1-"));
    }

    /**
     * Proves a saved command record is found equal and a record file edited afterwards is refused as a bad format.
     */
    @Test
    void storesTypedRequestRecordAndRejectsTampering(@TempDir Path temp) throws Exception {
        ProjectCommandNamespace namespace = ProjectCommandNamespace.open(temp.resolve(COMMANDS_DIRECTORY));
        PhysicalWorktreeIdentity worktree = PhysicalWorktreeIdentity.capture(
                Files.createDirectories(temp.resolve(WORKTREE_DIRECTORY)));
        namespace.publishScope(worktree);
        ProjectCommandProcessAnchor anchor = ProjectCommandProcessAnchor.capture(
                worktree.locator(), new SessionProcessIdentity(1L, "java", "java", 2L, "nonce-record"),
                10L);
        namespace.writeAnchor(anchor);
        namespace.close();

        String requestId = ProjectCommandCanonicalizer.requestId(7L);
        String requestDigest = ProjectCommandCanonicalizer.requestDigest(
                java.util.List.of("echo", "ok"), ".", 10);
        var record = new ProjectCommandRecord(
                anchor.anchorId(), worktree.locator(), requestId, requestDigest,
                ProjectCommandCanonicalizer.semanticDigest(requestDigest, "codex", "connection",
                        worktree.locator()),
                ProjectCommandPhase.STARTING, null,
                false, null, false, false, null, 1L, 10L, 11L,
                Map.of("status", "starting"), Map.of());

        var store = new ProjectCommandStore(temp.resolve(COMMANDS_DIRECTORY));
        store.save(record);
        assertEquals(record,
                store.find(worktree.locator(), anchor.anchorId(), requestId)
                        .orElseThrow());

        Path recordFile;
        try (java.util.stream.Stream<Path> paths = Files.walk(temp.resolve(COMMANDS_DIRECTORY)
                .resolve("scopes"))) {
            recordFile = paths.filter(path -> path.getFileName()
                            .toString()
                            .endsWith(".json"))
                    .filter(path -> path.toString()
                            .contains("records"))
                    .findFirst()
                    .orElseThrow();
        }
        Files.writeString(recordFile,
                Files.readString(recordFile)
                        .replace("starting", "tampered"));
        assertThrows(CommandFormatException.class,
                () -> store.find(worktree.locator(), anchor.anchorId(), requestId));
    }

    /**
     * Proves a second thread can acquire the worktree protection permit once the first has released it.
     */
    @Test
    void processLocalAdmissionSerializesProtection(@TempDir Path temp) throws Exception {
        PhysicalWorktreeIdentity worktree = PhysicalWorktreeIdentity.capture(
                Files.createDirectories(temp.resolve(WORKTREE_DIRECTORY)));
        var service = new ProjectCommandProtectionService(
                temp.resolve(COMMANDS_DIRECTORY));
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Thread owner = Thread.ofPlatform()
                .start(() -> {
                    try (ProjectCommandProtectionService.ProtectionPermit permit = service.acquire(
                            worktree)) {
                        assertTrue(permit.isHeld());
                        held.countDown();
                        release.await();
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                });
        held.await();
        Thread contender = Thread.ofPlatform()
                .start(() -> {
                    try (ProjectCommandProtectionService.ProtectionPermit permit = service.acquire(
                            worktree)) {
                        assertTrue(permit.isHeld());
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                });
        Thread.sleep(50L);
        release.countDown();
        owner.join();
        contender.join();
    }

    /**
     * Proves a second JVM cannot take the permanent lock while another JVM holds it.
     */
    @Test
    void forkedProcessesCannotSharePermanentLock(@TempDir Path temp) throws Exception {
        var lockPath = temp.resolve("namespace.lock");
        String javaExecutable = Path.of(System.getProperty("java.home"), "bin",
                        System.getProperty("os.name")
                                .toLowerCase()
                                .contains("win") ? "java.exe" : "java")
                .toString();
        Process holder = startLockProbe(javaExecutable, "hold", lockPath);
        try {
            assertEquals("ready",
                    new String(holder.getInputStream()
                            .readNBytes(6), java.nio.charset.StandardCharsets.UTF_8)
                            .trim());
            Process contender = startLockProbe(javaExecutable, "try", lockPath);
            assertTrue(contender.waitFor(5, TimeUnit.SECONDS));
            assertNotEquals(0, contender.exitValue());
        } finally {
            holder.getOutputStream()
                    .close();
            assertTrue(holder.waitFor(5, TimeUnit.SECONDS));
        }
    }

    /**
     * Proves opening a namespace whose lock path is a directory fails.
     */
    @Test
    void rejectsNonRegularPermanentLockObject(@TempDir Path temp) throws Exception {
        var root = temp.resolve(COMMANDS_DIRECTORY);
        Files.createDirectories(root);
        Files.createDirectory(root.resolve("namespace.lock"));
        assertThrows(java.io.IOException.class, () -> {
            try (ProjectCommandNamespace ignored = ProjectCommandNamespace.open(root)) {
                java.util.Objects.requireNonNull(ignored);
            }
        });
    }

    /**
     * Proves the store counts every record of an anchor past the live-anchor capacity.
     */
    @Test
    void enforcesLiveAnchorCapacityAt8192And8193(@TempDir Path temp) throws Exception {
        var namespaceRoot = temp.resolve(COMMANDS_DIRECTORY);
        ProjectCommandNamespace namespace = ProjectCommandNamespace.open(namespaceRoot);
        PhysicalWorktreeIdentity worktree = PhysicalWorktreeIdentity.capture(
                Files.createDirectories(temp.resolve(WORKTREE_DIRECTORY)));
        Path records = namespace.publishScope(worktree)
                .resolve("records");
        namespace.close();

        Map<String, Object> minimal = new LinkedHashMap<>();
        minimal.put("anchorId", "anchor-capacity");
        String json = org.synesis.workspace.infrastructure.json.ProviderJson.write(
                CommandDurableFormat.withIntegrity(minimal));
        for (int index = 0; index < ProjectCommandNamespace.MAX_REQUEST_IDS_PER_LIVE_ANCHOR + 1;
                index++) {
            Files.writeString(records.resolve(index + ".json"), json, StandardCharsets.UTF_8);
        }

        var store = new ProjectCommandStore(namespaceRoot);
        assertEquals(ProjectCommandNamespace.MAX_REQUEST_IDS_PER_LIVE_ANCHOR + 1,
                store.countForAnchor(worktree.locator(), "anchor-capacity"));
    }

    /**
     * Proves cleaning up an expired dead anchor writes its history, removes its process scope, and keeps the permanent lock file with the same identity.
     */
    @Test
    void compactsExpiredDeadAnchorAndRetainsPermanentLock(@TempDir Path temp) throws Exception {
        var namespaceRoot = temp.resolve(COMMANDS_DIRECTORY);
        var worktreePath = Files.createDirectories(temp.resolve(WORKTREE_DIRECTORY));
        PhysicalWorktreeIdentity worktree = PhysicalWorktreeIdentity.capture(worktreePath);
        long now = System.currentTimeMillis();
        ProjectCommandProcessAnchor anchor = ProjectCommandProcessAnchor.capture(worktree.locator(),
                new SessionProcessIdentity(Long.MAX_VALUE, "missing", "missing", 1L, "cleanup"),
                now - 10_000L);
        Path lockPath;
        try (ProjectCommandNamespace namespace = ProjectCommandNamespace.open(namespaceRoot)) {
            namespace.publishScope(worktree);
            lockPath = namespace.worktreeLockPath(worktree.locator());
            namespace.writeAnchor(anchor);
        }
        Object lockKey = Files.readAttributes(lockPath, "basic:fileKey")
                .get("fileKey");
        var store = new ProjectCommandStore(namespaceRoot);
        var requestId = "n:1";
        String digest = ProjectCommandCanonicalizer.requestDigest(java.util.List.of("echo", "ok"), ".",
                10);
        String semantic = ProjectCommandCanonicalizer.semanticDigest(digest, "codex", "cleanup",
                worktree.locator());
        store.save(
                new ProjectCommandRecord(anchor.anchorId(), worktree.locator(), requestId, digest, semantic,
                        ProjectCommandPhase.STARTING, null, false, null, false, false, null, 1L,
                        now - 9_000L, now - 9_000L, Map.of(), Map.of()));
        store.save(
                new ProjectCommandRecord(anchor.anchorId(), worktree.locator(), requestId, digest, semantic,
                        ProjectCommandPhase.RUNNING, null, false, null, false, false, null, 2L,
                        now - 9_000L, now - 8_000L, Map.of(), Map.of("pid", 2L)));
        store.save(
                new ProjectCommandRecord(anchor.anchorId(), worktree.locator(), requestId, digest, semantic,
                        ProjectCommandPhase.TERMINAL,
                        ProjectCommandTerminalResolution.OBSERVED_COMMAND_TERMINAL,
                        true, 0, true, true, null, 3L, now - 9_000L, now - 8_000L,
                        Map.of("status", "completed", "result", Map.of("outcome", "completed")), Map.of()));

        ProjectCommandMaintenanceService.CleanupResult result =
                new ProjectCommandMaintenanceService().cleanupDeadAnchor(namespaceRoot, anchor.anchorId(),
                        Instant.ofEpochMilli(now), Duration.ofSeconds(1));

        assertTrue(result.lockRetained());
        assertTrue(Files.isRegularFile(result.historyPath()));
        assertTrue(Files.isRegularFile(lockPath));
        assertEquals(lockKey,
                Files.readAttributes(lockPath, "basic:fileKey")
                        .get("fileKey"));
        assertTrue(Files.notExists(namespaceRoot.resolve("process-scopes")
                .resolve(anchor.anchorId())));
    }

    // endregion

    // region Helpers

    /**
     * Starts the lock probe in a fresh JVM in the given mode, with the JVM option variables removed from its environment.
     */
    private static Process startLockProbe(String javaExecutable, String mode, Path lockPath)
            throws IOException {
        var builder = new ProcessBuilder(javaExecutable, "-cp",
                System.getProperty("java.class.path"),
                CommandLockProbe.class.getName(), mode, lockPath.toString())
                .redirectErrorStream(true);
        builder.environment()
                .remove("JAVA_TOOL_OPTIONS");
        builder.environment()
                .remove("JDK_JAVA_OPTIONS");
        builder.environment()
                .remove("_JAVA_OPTIONS");
        return builder.start();
    }

    // endregion
}
