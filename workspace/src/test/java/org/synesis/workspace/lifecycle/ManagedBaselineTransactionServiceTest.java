package org.synesis.workspace.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.lifecycle.process.GitProcessRunner;

/**
 * Verifies journaled managed-baseline preparation and provenance fencing.
 */
class ManagedBaselineTransactionServiceTest {

    // region Constants

    /**
     * Content of a managed path that already belongs to the user and must survive a refused baseline.
     */
    private static final String USER_OWNED_CONTENT = "user-owned\n";

    /**
     * Content of the managed file the baseline transaction writes.
     */
    private static final String MANAGED_CONTENT = "managed\n";

    /**
     * Managed file the baseline transaction writes in most tests.
     */
    private static final String MANAGED_FILE = "AGENTS.md";

    /**
     * Directory name of the administrative state root under the temporary directory.
     */
    private static final String ADMIN_STATE_DIRECTORY = "admin-state";

    /**
     * Directory name of the control checkout under the temporary directory.
     */
    private static final String REPO_DIRECTORY = "repo";

    // endregion

    // region Tests

    /**
     * Proves a completed baseline writes the file, commits it, leaves the worktree clean, records the path as absent beforehand, and replays to the same phase on recovery.
     */
    @Test
    void createsAndReplaysACompleteBaselineWithoutDirtyControlState(@TempDir Path temp)
            throws Exception {
        Path root = init(temp.resolve(REPO_DIRECTORY));
        ManagedBaselineTransactionService service = service(temp);

        ManagedBaselineTransactionService.Result result = service.prepare(root,
                files(MANAGED_FILE, MANAGED_CONTENT));

        assertEquals(ManagedBaselineTransactionService.Phase.COMPLETE, result.phase());
        assertEquals(MANAGED_CONTENT, Files.readString(root.resolve(MANAGED_FILE)));
        assertTrue(git(root, "status", "--porcelain").isBlank());
        assertNotEquals(result.originalHead(), result.commit());
        ManagedBaselineTransactionService.Journal journal = service.journal(root,
                result.transactionId());
        assertEquals(result.commit(), journal.commit());
        assertEquals("ABSENT",
                journal.managedPathStates()
                        .get(MANAGED_FILE));
        assertEquals(result.phase(),
                service.recover(root, result.transactionId())
                        .phase());
    }

    /**
     * Proves an untracked managed file the user already owns refuses the baseline as a dirty control checkout and is left untouched.
     */
    @Test
    void rejectsPreExistingUntrackedManagedContent(@TempDir Path temp) throws Exception {
        Path root = init(temp.resolve(REPO_DIRECTORY));
        Files.writeString(root.resolve(MANAGED_FILE), USER_OWNED_CONTENT);

        ManagedBaselineTransactionService.BaselineFailure failure = assertThrows(
                ManagedBaselineTransactionService.BaselineFailure.class,
                () -> service(temp).prepare(root, files(MANAGED_FILE, MANAGED_CONTENT)));

        assertEquals("CONTROL_CHECKOUT_DIRTY", failure.code());
        assertEquals(USER_OWNED_CONTENT, Files.readString(root.resolve(MANAGED_FILE)));
        assertTrue(git(root, "status", "--porcelain").contains(MANAGED_FILE));
    }

    /**
     * Proves an ignored managed file no journal owns refuses the baseline and is left untouched.
     */
    @Test
    void rejectsPreExistingIgnoredManagedContentWithoutJournalOwnership(@TempDir Path temp)
            throws Exception {
        Path root = init(temp.resolve(REPO_DIRECTORY));
        Files.writeString(root.resolve(".gitignore"), ".synesis/\n");
        git(root, "add", ".gitignore");
        git(root, "commit", "-m", "ignore synesis state");
        Files.createDirectories(root.resolve(".synesis"));
        Files.writeString(root.resolve(".synesis/project.json"), USER_OWNED_CONTENT);

        ManagedBaselineTransactionService.BaselineFailure failure = assertThrows(
                ManagedBaselineTransactionService.BaselineFailure.class,
                () -> service(temp).prepare(root, files(".synesis/project.json", MANAGED_CONTENT)));

        assertEquals("CONTROL_CHECKOUT_DIRTY", failure.code());
        assertEquals(USER_OWNED_CONTENT, Files.readString(root.resolve(".synesis/project.json")));
    }

    /**
     * Proves a clean tracked managed file is updated by the baseline and the worktree ends clean.
     */
    @Test
    void allowsATrackedCleanManagedFileToBeUpdated(@TempDir Path temp) throws Exception {
        Path root = init(temp.resolve(REPO_DIRECTORY));
        Files.writeString(root.resolve(MANAGED_FILE), "old managed\n");
        git(root, "add", MANAGED_FILE);
        git(root, "commit", "-m", "tracked managed file");

        ManagedBaselineTransactionService.Result result = service(temp).prepare(root,
                files(MANAGED_FILE, "new managed\n"));

        assertEquals(ManagedBaselineTransactionService.Phase.COMPLETE, result.phase());
        assertEquals("new managed\n", Files.readString(root.resolve(MANAGED_FILE)));
        assertTrue(git(root, "status", "--porcelain").isBlank());
    }

    /**
     * Proves a crash after the files are written but before the ref advances is rolled back on recovery, removing the file and leaving the worktree clean.
     */
    @Test
    void crashBeforeRefAdvanceRollsBackTransactionOwnedFiles(@TempDir Path temp) throws Exception {
        Path root = init(temp.resolve(REPO_DIRECTORY));
        ManagedBaselineTransactionService service = crashingService(temp,
                ManagedBaselineTransactionService.Phase.FILES_WRITTEN);

        assertThrows(ManagedBaselineTransactionService.BaselineFailure.class,
                () -> service.prepare(root, files(MANAGED_FILE, MANAGED_CONTENT)));
        ManagedBaselineTransactionService.Journal journal = latestJournal(service, root);
        assertEquals(ManagedBaselineTransactionService.Phase.FILES_WRITTEN, journal.phase());

        ManagedBaselineTransactionService.Result recovered = service.recover(root,
                journal.transactionId());
        assertEquals(ManagedBaselineTransactionService.Phase.ROLLED_BACK, recovered.phase());
        assertFalse(Files.exists(root.resolve(MANAGED_FILE)));
        assertTrue(git(root, "status", "--porcelain").isBlank());
    }

    /**
     * Proves recovery after the ref advanced completes the transaction without creating a second commit.
     */
    @Test
    void crashAfterRefAdvanceRecoversWithoutDuplicateCommit(@TempDir Path temp) throws Exception {
        Path root = init(temp.resolve(REPO_DIRECTORY));
        ManagedBaselineTransactionService service = crashingService(temp,
                ManagedBaselineTransactionService.Phase.REF_ADVANCED);

        assertThrows(ManagedBaselineTransactionService.BaselineFailure.class,
                () -> service.prepare(root, files(MANAGED_FILE, MANAGED_CONTENT)));
        ManagedBaselineTransactionService.Journal journal = latestJournal(service, root);
        String headBeforeRecovery = git(root, "rev-parse", "HEAD");
        ManagedBaselineTransactionService.Result recovered = service.recover(root,
                journal.transactionId());

        assertEquals(ManagedBaselineTransactionService.Phase.COMPLETE, recovered.phase());
        assertEquals(headBeforeRecovery, git(root, "rev-parse", "HEAD"));
        assertTrue(git(root, "status", "--porcelain").isBlank());
    }

    /**
     * Proves recovery after the index was synchronised finishes the transaction from the already prepared commit.
     */
    @Test
    void crashAfterIndexSynchronizationFinalizesFromThePreparedCommit(@TempDir Path temp)
            throws Exception {
        Path root = init(temp.resolve(REPO_DIRECTORY));
        ManagedBaselineTransactionService service = crashingService(temp,
                ManagedBaselineTransactionService.Phase.CONTROL_INDEX_SYNCHRONIZED);

        assertThrows(ManagedBaselineTransactionService.BaselineFailure.class,
                () -> service.prepare(root, files(MANAGED_FILE, MANAGED_CONTENT)));
        ManagedBaselineTransactionService.Journal journal = latestJournal(service, root);
        assertEquals(ManagedBaselineTransactionService.Phase.CONTROL_INDEX_SYNCHRONIZED,
                journal.phase());
        assertEquals(ManagedBaselineTransactionService.Phase.COMPLETE,
                service.recover(root, journal.transactionId())
                        .phase());
        assertTrue(git(root, "status", "--porcelain").isBlank());
    }

    /**
     * Proves an unfinished journal still reserves its managed paths, so a second baseline for the same path is refused with a conflict.
     */
    @Test
    void activeJournalReservesItsManagedPathsAfterProcessLoss(@TempDir Path temp) throws Exception {
        Path root = init(temp.resolve(REPO_DIRECTORY));
        ManagedBaselineTransactionService crashed = crashingService(temp,
                ManagedBaselineTransactionService.Phase.PREPARED);
        assertThrows(ManagedBaselineTransactionService.BaselineFailure.class,
                () -> crashed.prepare(root, files(MANAGED_FILE, "first\n")));

        ManagedBaselineTransactionService.BaselineFailure failure = assertThrows(
                ManagedBaselineTransactionService.BaselineFailure.class,
                () -> service(temp).prepare(root, files(MANAGED_FILE, "second\n")));
        assertEquals("BASELINE_TRANSACTION_CONFLICT", failure.code());
        assertFalse(Files.exists(root.resolve(MANAGED_FILE)));
    }

    /**
     * Proves each phase is persisted in the single journal file before its hook runs, the phase list is fixed, and the journal carries exactly the documented fields.
     */
    @Test
    void persistsOneJournalFilePerTransactionWithItsPhaseDurableBeforeTheHookRuns(
            @TempDir Path temp) throws Exception {
        Path root = init(temp.resolve(REPO_DIRECTORY));
        var locator = new AdministrativeStateLocator(temp.resolve(ADMIN_STATE_DIRECTORY));
        var baselineRoot = locator.resolve(root)
                .baselineRoot();
        List<String> hookPhases = new ArrayList<>();
        List<String> journalPhasesAtHook = new ArrayList<>();
        var service = new ManagedBaselineTransactionService(locator,
                new ManagedPathPolicy(), phase -> {
            hookPhases.add(phase.name());
            try (var files = Files.list(baselineRoot)) {
                Path only = files.findFirst()
                        .orElseThrow();
                Map<?, ?> persisted = (Map<?, ?>) ProviderJson.parse(Files.readString(only));
                journalPhasesAtHook.add(String.valueOf(persisted.get("phase")));
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        });

        ManagedBaselineTransactionService.Result result = service.prepare(root,
                files(MANAGED_FILE, MANAGED_CONTENT));

        List<String> expectedPhases = List.of("PREPARED", "FILES_WRITTEN", "COMMIT_CREATED",
                "REF_ADVANCED", "CONTROL_INDEX_SYNCHRONIZED", "LOCAL_STATE_INITIALIZED",
                "PROVIDERS_REFRESHED", "COMPLETE");
        assertEquals(expectedPhases, hookPhases);
        assertEquals(expectedPhases, journalPhasesAtHook);
        assertEquals(
                List.of("PREPARED", "FILES_WRITTEN", "COMMIT_CREATED", "REF_ADVANCED",
                        "CONTROL_INDEX_SYNCHRONIZED", "LOCAL_STATE_INITIALIZED", "PROVIDERS_REFRESHED",
                        "COMPLETE", "CONTROL_INDEX_RECOVERY_REQUIRED", "ROLLED_BACK"),
                Arrays.stream(ManagedBaselineTransactionService.Phase.values())
                        .map(Enum::name)
                        .toList());

        List<Path> persisted;
        try (var files = Files.list(baselineRoot)) {
            persisted = files.toList();
        }
        assertEquals(List.of(baselineRoot.resolve(result.transactionId() + ".json")), persisted);
        String text = Files.readString(persisted.get(0));
        assertTrue(text.endsWith(System.lineSeparator()));
        Map<?, ?> journal = (Map<?, ?>) ProviderJson.parse(text);
        assertEquals(
                Set.of("transactionId", "repositoryIdentity", "originalHead", "refName", "phase",
                        "originalRealIndexDigest", "expectedRealIndexDigest", "realIndexSyncStatus",
                        "realIndexSyncFailure", "commit", "originalIndex", "managedPathStates",
                        "expectedManagedDigests", "createdAt"),
                journal.keySet());
        assertEquals(result.transactionId(), journal.get("transactionId"));
        assertEquals(result.commit(), journal.get("commit"));
        assertEquals(result.originalHead(), journal.get("originalHead"));
        assertEquals("COMPLETE", journal.get("phase"));
        assertEquals(Map.of(MANAGED_FILE, "ABSENT"), journal.get("managedPathStates"));
        assertEquals(Set.of(MANAGED_FILE), ((Map<?, ?>) journal.get("expectedManagedDigests")).keySet());
        assertEquals(
                Set.of("rawIndexDigest", "indexTreeId", "stagedEntryPaths", "stagedBlobIds", "entryModes",
                        "entryStages", "unmergedEntries", "intentToAddFlags", "skipWorktreeFlags",
                        "assumeUnchangedFlags", "sparseIndexMode", "splitIndexMode", "relevantExtensions"),
                ((Map<?, ?>) journal.get("originalIndex")).keySet());
    }

    /**
     * Proves editing a managed file after completion makes the managed-path policy block, while recovery of the finished transaction stays complete.
     */
    @Test
    void completedManagedContentMutationIsDetectedByThePolicy(@TempDir Path temp) throws Exception {
        Path root = init(temp.resolve(REPO_DIRECTORY));
        ManagedBaselineTransactionService service = service(temp);
        ManagedBaselineTransactionService.Result result = service.prepare(root,
                files(MANAGED_FILE, MANAGED_CONTENT));
        Files.writeString(root.resolve(MANAGED_FILE), "replacement\n");

        assertTrue(new ManagedPathPolicy().inspect(root)
                .blocked());
        assertEquals(ManagedBaselineTransactionService.Phase.COMPLETE,
                service.recover(root, result.transactionId())
                        .phase());
    }

    /**
     * Proves a transaction id that climbs out of the journal directory is refused as not found.
     */
    @Test
    void journalRefusesATransactionIdThatIsNotAFileName(@TempDir Path temp) throws Exception {
        Path root = init(temp.resolve(REPO_DIRECTORY));

        ManagedBaselineTransactionService.BaselineFailure failure = assertThrows(
                ManagedBaselineTransactionService.BaselineFailure.class,
                () -> service(temp).journal(root, "../x"));

        assertEquals("BASELINE_JOURNAL_NOT_FOUND", failure.code());
    }

    // endregion

    // region Helpers

    /**
     * Builds a baseline service over an administrative state root next to the checkout.
     */
    private static ManagedBaselineTransactionService service(Path temp) {
        return new ManagedBaselineTransactionService(
                new AdministrativeStateLocator(temp.resolve(ADMIN_STATE_DIRECTORY)), new ManagedPathPolicy());
    }

    /**
     * Builds a baseline service whose hook throws once the given phase has been reached, simulating process loss.
     */
    private static ManagedBaselineTransactionService crashingService(Path temp,
            ManagedBaselineTransactionService.Phase crashAfter) {
        return new ManagedBaselineTransactionService(
                new AdministrativeStateLocator(temp.resolve(ADMIN_STATE_DIRECTORY)),
                new ManagedPathPolicy(), phase -> {
            if (phase == crashAfter) {
                throw new IllegalStateException("injected process loss");
            }
        });
    }

    /**
     * Loads the one journal the crashed transaction left in the baseline root.
     */
    private static ManagedBaselineTransactionService.Journal latestJournal(
            ManagedBaselineTransactionService service, Path root) throws Exception {
        AdministrativeStateLocator.Resolution resolution = new AdministrativeStateLocator(
                root.getParent()
                        .resolve(ADMIN_STATE_DIRECTORY)).resolve(root);
        Path journalFile;
        try (var files = Files.list(resolution.baselineRoot())) {
            journalFile = files.filter(path -> path.getFileName()
                            .toString()
                            .endsWith(".json"))
                    .findFirst()
                    .orElseThrow();
        }
        String fileName = journalFile.getFileName()
                .toString();
        return service.journal(root, fileName.substring(0, fileName.length() - ".json".length()));
    }

    /**
     * Builds the managed-file map for one path and its UTF-8 content.
     */
    private static Map<String, byte[]> files(String path, String content) {
        return Map.of(path, content.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Initialises a Git repository at the root with one committed tracked file and returns the root.
     */
    private static Path init(Path root) throws Exception {
        Files.createDirectories(root);
        git(root, "init");
        git(root, "config", "user.name", "Test User");
        git(root, "config", "user.email", "test@example.com");
        Files.writeString(root.resolve("tracked.txt"), "baseline\n");
        git(root, "add", "tracked.txt");
        git(root, "commit", "-m", "baseline");
        return root;
    }

    /**
     * Runs a Git command in the root and returns its trimmed output.
     */
    private static String git(Path root, String... args) throws Exception {
        return GitProcessRunner.run(root, args)
                .trim();
    }

    // endregion
}
