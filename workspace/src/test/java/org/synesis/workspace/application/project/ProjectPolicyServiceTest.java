package org.synesis.workspace.application.project;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.coordination.application.MembershipService;
import org.synesis.coordination.application.PolicyService;
import org.synesis.coordination.domain.membership.MembershipEntries.JoinAnswered;
import org.synesis.coordination.domain.membership.MembershipEntries.JoinRequested;
import org.synesis.coordination.domain.membership.MembershipEntries.ProjectShared;
import org.synesis.coordination.domain.membership.RecoveryKey;
import org.synesis.coordination.domain.policy.PolicyEntries.PolicyName;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.link.identity.OperatorKeyStore;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.ProjectApplicationService.ProjectApplicationException;
import org.synesis.workspace.application.project.ProjectPolicyService.AdoptionChoice;
import org.synesis.workspace.application.project.execution.ProjectCommandSpec;
import org.synesis.workspace.test.TestGit;

/**
 * The signed policy through the one door gates read it by (ADR-0104, Part A): the log decides once a baseline exists,
 * the file never does after it, and a log that cannot be read gates nothing and ungates nothing.
 */
final class ProjectPolicyServiceTest {

    // region Constants

    /**
     * The project file, relative to the project root.
     */
    private static final String PROJECT_FILE = ".synesis/project.json";

    /**
     * The passphrase of the operator key in these tests.
     */
    private static final String PASSPHRASE = "a passphrase for tests";

    /**
     * A validation command that runs a short Git status.
     */
    private static final ProjectCommandSpec STATUS = new ProjectCommandSpec(List.of("git", "status", "--short"), ".", 30);

    /**
     * A validation command that runs a Git log, used as a changed policy.
     */
    private static final ProjectCommandSpec LOG = new ProjectCommandSpec(List.of("git", "log"), ".", 30);

    /**
     * An operator prompt that answers with the tests' passphrase.
     */
    private static final ProjectPolicyService.OperatorPrompt TYPES = newKey -> PASSPHRASE.toCharArray();

    // endregion

    // region Fields

    /**
     * The temporary directory that holds the projects and the owner's log.
     */
    @TempDir
    Path tmp;

    /**
     * The project service used to locate the project.
     */
    private final ProjectApplicationService service = new ProjectApplicationService();

    // endregion

    // region Tests

    /**
     * Before a baseline is signed, the project file is the policy, as it always was.
     */
    @Test
    void beforeABaselineTheFileIsThePolicyAsItAlwaysWas() throws Exception {
        Path root = gitProject();
        ProjectLocation file = service.locate(root);
        commitFile(root, withPolicy(file, ",\"validation\":{\"argv\":[\"git\",\"status\"],\"workingDirectory\":\".\",\"timeoutSeconds\":30}"));

        assertEquals(new ProjectCommandSpec(List.of("git", "status"), ".", 30), service.locate(root).validation());
        assertTrue(ProjectPolicyService.read(service.locate(root)).snapshot().isEmpty());
    }

    /**
     * Once a baseline is signed, editing or committing the project file changes nothing, and the disagreement is
     * reported.
     */
    @Test
    void editingProjectJsonOrCommittingToItChangesNothingOnceTheBaselineExists() throws Exception {
        Path root = gitProject();
        ProjectLocation start = service.locate(root);
        ProjectPolicyService.decide(start, TYPES, Map.of(PolicyName.VALIDATION, ProjectMetadataCodec.validationValue(STATUS),
                PolicyName.VALIDATION_ALSO_IN_LANE, "true", PolicyName.REVIEW, "MANDATORY"), Optional.empty());
        assertEquals(STATUS, service.locate(root).validation());

        // The gap this ADR closes: the file says no validation, no review, and it is committed too.
        commitFile(root, withPolicy(start, ""));
        Files.writeString(root.resolve(PROJECT_FILE), withPolicy(start, ",\"validation\":{\"argv\":[\"true\"]}"));

        ProjectLocation signed = service.locate(root);
        assertEquals(STATUS, signed.validation(), "editing project.json changes nothing");
        assertTrue(signed.validationAlsoInLane());
        assertTrue(signed.review().mandatory());
        assertEquals(STATUS, service.require(root).validation());
        assertTrue(ProjectPolicyService.fileDisagreement(signed).orElseThrow().contains("the signed policy is used"));
    }

    /**
     * The legacy writer of the project file is refused once a baseline is signed.
     */
    @Test
    void theLegacyFileWriterIsRefusedOnceTheBaselineExists() throws Exception {
        Path root = gitProject();
        ProjectPolicyService.decide(service.locate(root), TYPES, validation(STATUS), Optional.empty());

        ProjectApplicationException refused = assertThrows(ProjectApplicationException.class, () -> service.setValidation(root, LOG, false));

        assertEquals("POLICY_IS_SIGNED", refused.code());
        assertEquals(STATUS, service.locate(root).validation());
    }

    /**
     * A log that cannot be read makes every gate fail closed and never falls back to the file, while the rest of the
     * project still opens.
     */
    @Test
    void aLogThatCannotBeReadMakesLocateFailClosedAndNeverFallsBackToTheFile() throws Exception {
        Path root = gitProject();
        ProjectLocation start = service.locate(root);
        ProjectPolicyService.decide(start, TYPES, validation(STATUS), Optional.empty());
        commitFile(root, withPolicy(start, ",\"validation\":{\"argv\":[\"true\"]}"));
        Path events = start.coordinationDirectory().resolve("events");
        try (var files = Files.list(events)) {
            Path entry = files.filter(Files::isRegularFile).sorted().findFirst().orElseThrow();
            byte[] bytes = Files.readAllBytes(entry);
            Files.write(entry, java.util.Arrays.copyOf(bytes, bytes.length / 2));
        }

        ProjectLocation unreadable = service.locate(root);

        // Everything that is not a gate still works, so doctor and the repair commands can open the project.
        assertEquals(root.toAbsolutePath().normalize(), unreadable.root());
        assertEquals(start.projectId(), unreadable.projectId());
        // Every gate asks through these accessors and is refused: it neither runs nor is skipped, and the file is not used.
        assertThrows(PolicyUnavailableException.class, unreadable::validation);
        assertThrows(PolicyUnavailableException.class, unreadable::review);
        assertThrows(PolicyUnavailableException.class, unreadable::validationAlsoInLane);
        assertEquals("POLICY_UNAVAILABLE", assertThrows(ProjectApplicationException.class, () -> ProjectPolicyService.read(unreadable)).code());
    }

    /**
     * Deleting the log of a project with a signed policy does not fall back to the file.
     */
    @Test
    void deletingTheLogOfAProjectWithASignedPolicyDoesNotFallBackToTheFile() throws Exception {
        Path root = gitProject();
        ProjectLocation start = service.locate(root);
        ProjectPolicyService.decide(start, TYPES, validation(STATUS), Optional.empty());
        commitFile(root, withPolicy(start, ""));
        try (var walk = Files.walk(start.coordinationDirectory())) {
            for (Path path : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                if (!path.equals(start.coordinationDirectory())) {
                    Files.delete(path);
                }
            }
        }

        ProjectLocation lost = service.locate(root);

        assertThrows(PolicyUnavailableException.class, lost::validation);
        assertThrows(PolicyUnavailableException.class, lost::review);
    }

    /**
     * A computer that joined and has received nothing yet has no policy, runs no gate, and may not sign.
     */
    @Test
    void aComputerThatJoinedAndHasReceivedNothingYetHasNoPolicyAndRunsNoGate() throws Exception {
        Path root = gitProject();
        ProjectLocation start = service.locate(root);
        org.synesis.coordination.persistence.ReplicationPeers.rememberDialed(start.coordinationDirectory(), NodeIdentity.generate().nodeId(), "synesis://project/x");

        ProjectLocation joiner = service.locate(root);

        assertFalse(joiner.policyReceived(), "an empty log of a joiner means not synced, not a project of its own");
        assertThrows(PolicyNotReceivedException.class, joiner::validation);
        assertEquals("NOT_THE_OWNER", assertThrows(ProjectApplicationException.class,
                () -> ProjectPolicyService.decide(joiner, TYPES, validation(STATUS), Optional.empty())).code());
    }

    /**
     * A location kept for a while follows the log when a new decision is recorded.
     */
    @Test
    void aLocationKeptForAWhileFollowsTheLogWhenAnEntryIsRecorded() throws Exception {
        Path root = gitProject();
        ProjectPolicyService.decide(service.locate(root), TYPES, validation(STATUS), Optional.empty());
        ProjectLocation kept = service.locate(root);
        assertEquals(STATUS, kept.validation());

        ProjectPolicyService.decide(service.locate(root), TYPES, validation(LOG), Optional.empty());

        assertEquals(LOG, kept.validation(), "a location held by a long-lived process is not a snapshot of the policy");
    }

    /**
     * A decision with a wrong passphrase, or with no passphrase, is refused and writes nothing.
     */
    @Test
    void aSecondDecisionIsRefusedWithAWrongPassphraseAndWritesNothing() throws Exception {
        Path root = gitProject();
        ProjectLocation start = service.locate(root);
        ProjectPolicyService.decide(start, TYPES, validation(STATUS), Optional.empty());

        ProjectApplicationException wrong = assertThrows(ProjectApplicationException.class,
                () -> ProjectPolicyService.decide(service.locate(root), newKey -> "not the passphrase".toCharArray(), validation(LOG), Optional.empty()));

        assertEquals("OPERATOR_PASSPHRASE_WRONG", wrong.code());
        assertEquals(STATUS, service.locate(root).validation());
        ProjectApplicationException nobody = assertThrows(ProjectApplicationException.class,
                () -> ProjectPolicyService.decide(service.locate(root), newKey -> null, validation(LOG), Optional.empty()));
        assertEquals("OPERATOR_KEY_UNAVAILABLE", nobody.code());
    }

    /**
     * The key file holds no plaintext, and a key that is not the registered one is refused.
     */
    @Test
    void theKeyFileHoldsNoPlaintextAndAKeyThatIsNotTheRegisteredOneIsRefused() throws Exception {
        Path root = gitProject();
        ProjectLocation start = service.locate(root);
        ProjectPolicyService.decide(start, TYPES, validation(STATUS), Optional.empty());
        assertTrue(new OperatorKeyStore(start.operatorKeyFile()).publicKey().length > 0);
        var file = new String(Files.readAllBytes(start.operatorKeyFile()), java.nio.charset.StandardCharsets.ISO_8859_1);
        assertFalse(file.contains(PASSPHRASE));

        // A different key in the file (another computer's, copied here) is not the registered one.
        Files.delete(start.operatorKeyFile());
        new OperatorKeyStore(start.operatorKeyFile(), 1_000).create(PASSPHRASE.toCharArray());

        ProjectApplicationException mismatch = assertThrows(ProjectApplicationException.class,
                () -> ProjectPolicyService.decide(service.locate(root), TYPES, validation(LOG), Optional.empty()));
        assertEquals("OPERATOR_KEY_MISMATCH", mismatch.code());
        assertEquals(STATUS, service.locate(root).validation());
    }

    /**
     * A lost key or passphrase comes back from the words shown once and from no other words, and the old file is moved
     * aside.
     */
    @Test
    void aLostKeyOrPassphraseComesBackFromTheWordsShownOnceAndFromNoOtherWords() throws Exception {
        Path root = gitProject();
        assertEquals("POLICY_BASELINE_REQUIRED", assertThrows(ProjectApplicationException.class,
                () -> ProjectPolicyService.restoreOperatorKey(service.locate(root), String.join(" ", RecoveryKey.generate().words()).toCharArray(), TYPES)).code());
        ProjectPolicyService.Decided first = ProjectPolicyService.decide(service.locate(root), TYPES, validation(STATUS), Optional.empty());
        assertEquals(24, first.operatorWords().size(), "the words of a new key are shown once");
        assertTrue(ProjectPolicyService.decide(service.locate(root), TYPES, validation(STATUS), Optional.empty()).operatorWords().isEmpty());
        ProjectLocation location = service.locate(root);
        Files.delete(location.operatorKeyFile());
        assertEquals("OPERATOR_KEY_MISSING", assertThrows(ProjectApplicationException.class,
                () -> ProjectPolicyService.decide(service.locate(root), TYPES, validation(LOG), Optional.empty())).code());

        // Other words, even well-formed ones such as the project's recovery words, give another key and restore nothing.
        assertEquals("OPERATOR_WORDS_WRONG", assertThrows(ProjectApplicationException.class,
                () -> ProjectPolicyService.restoreOperatorKey(location, String.join(" ", RecoveryKey.generate().words()).toCharArray(), TYPES)).code());
        assertEquals("RECOVERY_WORDS_COUNT", assertThrows(ProjectApplicationException.class,
                () -> ProjectPolicyService.restoreOperatorKey(location, "two words".toCharArray(), TYPES)).code());
        assertFalse(Files.exists(location.operatorKeyFile()));

        ProjectPolicyService.OperatorPrompt renewed = newKey -> "a new passphrase".toCharArray();
        var words = String.join(" ", first.operatorWords()).toUpperCase(java.util.Locale.ROOT);
        char[] typed = words.toCharArray();
        assertEquals(first.operatorKeyId(), ProjectPolicyService.restoreOperatorKey(location, typed, renewed));
        org.junit.jupiter.api.Assertions.assertArrayEquals(new char[typed.length], typed, "the typed words are wiped once used");
        ProjectPolicyService.decide(service.locate(root), renewed, validation(LOG), Optional.empty());
        assertEquals(LOG, service.locate(root).validation(), "the restored key signs under its new passphrase");

        // A forgotten passphrase: the file here is moved aside, not deleted, and the same key is stored again.
        ProjectPolicyService.restoreOperatorKey(location, words.toCharArray(), TYPES);
        ProjectPolicyService.decide(service.locate(root), TYPES, validation(STATUS), Optional.empty());
        assertEquals(STATUS, service.locate(root).validation());
        try (var siblings = Files.list(location.operatorKeyFile().getParent())) {
            assertEquals(1, siblings.filter(path -> path.getFileName().toString().contains(".before-restore-")).count());
        }
    }

    /**
     * Repeating a decision writes nothing, and a changed decision writes the next revision.
     */
    @Test
    void repeatingADecisionWritesNothingAndDecidingAgainChangesTheNextRevision() throws Exception {
        Path root = gitProject();
        ProjectPolicyService.Decided first = ProjectPolicyService.decide(service.locate(root), TYPES, validation(STATUS), Optional.empty());
        ProjectPolicyService.Decided again = ProjectPolicyService.decide(service.locate(root), TYPES, validation(STATUS), Optional.empty());
        ProjectPolicyService.Decided changed = ProjectPolicyService.decide(service.locate(root), TYPES, validation(LOG), Optional.empty());

        assertTrue(first.adopted().isPresent(), "the first decision writes the baseline");
        assertEquals(0, again.written());
        assertEquals(first.revision(), again.revision());
        assertEquals(1, changed.written());
        assertEquals(first.revision() + 1, changed.revision());
        assertTrue(changed.adopted().isEmpty());
        assertEquals(LOG, service.locate(root).validation());
    }

    /**
     * The migration adopts the file as committed on the control head, and a project with a baseline is not migrated
     * again.
     */
    @Test
    void migrationAdoptsTheFileAsCommittedOnTheControlHead() throws Exception {
        Path root = gitProject();
        ProjectLocation start = service.locate(root);
        commitFile(root, withPolicy(start, ",\"validation\":{\"argv\":[\"git\",\"status\",\"--short\"],\"workingDirectory\":\".\",\"timeoutSeconds\":30,\"alsoInLane\":true},\"review\":{\"mandatory\":true}"));

        ProjectPolicyService.Adoption adoption = ProjectPolicyService.adoption(service.locate(root));
        assertFalse(adoption.needsConfirmation());
        ProjectPolicyService.Decided adopted = ProjectPolicyService.decide(service.locate(root), TYPES, Map.of(), Optional.empty());

        assertEquals(4, adopted.written(), "the baseline and the three non-default fields");
        ProjectLocation signed = service.locate(root);
        assertEquals(STATUS, signed.validation());
        assertTrue(signed.validationAlsoInLane());
        assertTrue(signed.review().mandatory());

        ProjectPolicyService.Decided repeated = ProjectPolicyService.decide(service.locate(root), TYPES, Map.of(), Optional.empty());
        assertEquals(0, repeated.written(), "a project with a baseline is not migrated again");
    }

    /**
     * An empty policy is adopted as a baseline alone, with nothing for a person to confirm.
     */
    @Test
    void anEmptyPolicyIsAdoptedAsABaselineAloneAndTheFileHasNothingToConfirm() throws Exception {
        Path root = gitProject();

        ProjectPolicyService.Decided adopted = ProjectPolicyService.decide(service.locate(root), TYPES, Map.of(), Optional.empty());

        assertEquals(1, adopted.written());
        assertNull(service.locate(root).validation());
        assertTrue(ProjectPolicyService.read(service.locate(root)).snapshot().isPresent());
    }

    /**
     * A working file that differs from the committed one adopts nothing until a person picks.
     */
    @Test
    void aWorkingFileThatDiffersFromTheCommittedOneAdoptsNothingUntilAPersonPicks() throws Exception {
        Path root = gitProject();
        ProjectLocation start = service.locate(root);
        commitFile(root, withPolicy(start, ",\"validation\":{\"argv\":[\"git\",\"status\",\"--short\"],\"workingDirectory\":\".\",\"timeoutSeconds\":30}"));
        // An edit after the commit, the way an agent or a tool would leave one.
        Files.writeString(root.resolve(PROJECT_FILE), withPolicy(start, ",\"validation\":{\"argv\":[\"true\"],\"workingDirectory\":\".\",\"timeoutSeconds\":30}"));

        assertTrue(ProjectPolicyService.adoption(service.locate(root)).needsConfirmation());
        ProjectApplicationException needs = assertThrows(ProjectApplicationException.class,
                () -> ProjectPolicyService.decide(service.locate(root), TYPES, Map.of(), Optional.empty()));
        assertEquals("POLICY_ADOPTION_NEEDS_CONFIRMATION", needs.code());
        assertFalse(Files.exists(start.operatorKeyFile()), "nothing was signed and no key was made");
        assertTrue(ProjectPolicyService.read(service.locate(root)).snapshot().isEmpty());

        ProjectPolicyService.decide(service.locate(root), TYPES, Map.of(), Optional.of(AdoptionChoice.HEAD));

        assertEquals(STATUS, service.locate(root).validation(), "the committed copy was the pick");
    }

    /**
     * An uncommitted file with a policy needs a pick, and one with none does not.
     */
    @Test
    void anUncommittedFileWithAPolicyNeedsAPickAndOneWithNoneDoesNot() throws Exception {
        Path root = Files.createDirectories(tmp.resolve("plain"));
        ProjectLocation start = service.init(root, false).location();
        assertFalse(ProjectPolicyService.adoption(start).needsConfirmation());
        Files.writeString(start.metadataFile(), withPolicy(start, ",\"review\":{\"mandatory\":true}"));

        ProjectPolicyService.Adoption adoption = ProjectPolicyService.adoption(service.locate(root));

        assertTrue(adoption.head().isEmpty());
        assertTrue(adoption.needsConfirmation());
        ProjectPolicyService.decide(service.locate(root), TYPES, Map.of(), Optional.of(AdoptionChoice.FILE));
        assertTrue(service.locate(root).review().mandatory());
    }

    /**
     * The adoption request is raised once while the copies disagree, and closed when a person picks.
     */
    @Test
    void theAdoptionRequestIsRaisedOnceWhileTheCopiesDisagreeAndClosedWhenAPersonPicks() throws Exception {
        Path root = gitProject();
        ProjectLocation start = service.locate(root);
        NodeIdentity node = start.loadOrCreateIdentity();
        commitFile(root, withPolicy(start, ",\"review\":{\"mandatory\":true}"));
        Files.writeString(root.resolve(PROJECT_FILE), withPolicy(start, ""));
        PredictionEventStore store = start.openCoordinationStore();

        assertTrue(ProjectPolicyService.reconcileAdoptionRequest(service.locate(root), store, node));
        assertTrue(ProjectPolicyService.reconcileAdoptionRequest(service.locate(root), store, node), "still open, not raised again");
        assertEquals(1, store.operatorRequestProjection().open().stream().filter(request -> request.condition().equals(ProjectPolicyService.ADOPTION_CONDITION)).count());

        ProjectPolicyService.decide(service.locate(root), TYPES, Map.of(), Optional.of(AdoptionChoice.HEAD));
        store.catchUp();

        assertFalse(ProjectPolicyService.reconcileAdoptionRequest(service.locate(root), store, node));
        assertTrue(store.operatorRequestProjection().open(ProjectPolicyService.ADOPTION_CONDITION).isEmpty());
    }

    /**
     * A member before the owner's answer to its join has no policy and refuses every gate, while everything else works.
     */
    @Test
    void aMemberBeforeTheOwnersAnswerToItsJoinHasNoPolicyAndRefusesEveryGateAndOnlyThat() throws Exception {
        Path root = gitProject();
        ProjectLocation start = service.locate(root);
        NodeIdentity self = start.loadOrCreateIdentity();
        var owner = NodeIdentity.generate();
        copyOwnersLog(start, owner, ownersLog(start, owner, self, false), 0);

        ProjectLocation member = service.locate(root);

        assertFalse(member.policyReceived());
        assertEquals(root.toAbsolutePath().normalize(), member.root(), "everything but a gate still works");
        assertThrows(PolicyNotReceivedException.class, member::validation);
        assertThrows(PolicyNotReceivedException.class, member::review);
        assertThrows(PolicyNotReceivedException.class, member::validationAlsoInLane);
        ProjectApplicationException notOwner = assertThrows(ProjectApplicationException.class, () -> ProjectPolicyService.decide(member, TYPES, validation(STATUS), Optional.empty()));
        assertEquals("NOT_THE_OWNER", notOwner.code());
    }

    /**
     * A member the owner admitted whose log holds no baseline uses the committed file, never allows unsandboxed
     * commands, and signs nothing.
     */
    @Test
    void aMemberTheOwnerAdmittedWhoseLogHoldsNoBaselineUsesTheCommittedFileAsTheOwnerDoes() throws Exception {
        Path root = gitProject();
        ProjectLocation start = service.locate(root);
        commitFile(root, withPolicy(start, ",\"validation\":{\"argv\":[\"git\",\"status\",\"--short\"],\"workingDirectory\":\".\",\"timeoutSeconds\":30}"));
        NodeIdentity self = start.loadOrCreateIdentity();
        var owner = NodeIdentity.generate();
        copyOwnersLog(start, owner, ownersLog(start, owner, self, true), 0);

        ProjectLocation member = service.locate(root);

        assertTrue(member.policyReceived());
        assertEquals(STATUS, member.validation());
        assertFalse(member.policy().unsandboxedAllowed(), "a file never allows commands outside the sandbox");
        assertTrue(ProjectPolicyService.read(member).snapshot().isEmpty());
        assertEquals("NOT_THE_OWNER", assertThrows(ProjectApplicationException.class,
                () -> ProjectPolicyService.decide(member, TYPES, validation(LOG), Optional.empty())).code(), "a member still signs nothing");
    }

    /**
     * A member whose log holds the baseline uses the log and ignores the file.
     */
    @Test
    void aMemberWhoseLogHoldsTheBaselineUsesTheLogAndIgnoresTheFile() throws Exception {
        Path root = gitProject();
        ProjectLocation start = service.locate(root);
        commitFile(root, withPolicy(start, ",\"validation\":{\"argv\":[\"true\"],\"workingDirectory\":\".\",\"timeoutSeconds\":30}"));
        NodeIdentity self = start.loadOrCreateIdentity();
        var owner = NodeIdentity.generate();
        PredictionEventStore ownerStore = ownersLog(start, owner, self, true);
        ownerSigns(ownerStore, owner, STATUS);
        copyOwnersLog(start, owner, ownerStore, 0);

        assertEquals(STATUS, service.locate(root).validation(), "the signed log is the policy, not the file");
    }

    /**
     * A baseline signed after the member joined replaces the file's policy when it arrives, in a location the member
     * kept.
     */
    @Test
    void aBaselineSignedAfterTheMemberJoinedReplacesTheFilePolicyWhenItArrives() throws Exception {
        Path root = gitProject();
        ProjectLocation start = service.locate(root);
        commitFile(root, withPolicy(start, ",\"validation\":{\"argv\":[\"true\"],\"workingDirectory\":\".\",\"timeoutSeconds\":30}"));
        NodeIdentity self = start.loadOrCreateIdentity();
        var owner = NodeIdentity.generate();
        PredictionEventStore ownerStore = ownersLog(start, owner, self, true);
        copyOwnersLog(start, owner, ownerStore, 0);
        ProjectLocation member = service.locate(root);
        assertEquals(List.of("true"), member.validation().argv());

        long copied = ownerStore.entriesAfter(PredictionEventStore.OWN_LOG, 0, 100, Integer.MAX_VALUE).size();
        ownerSigns(ownerStore, owner, LOG);
        copyOwnersLog(start, owner, ownerStore, copied);

        assertEquals(LOG, member.validation(), "a location kept by the member follows the log once the baseline is in it");
    }

    /**
     * A new owner can sign only after the operator key is restored from its words, because the owner change moves the
     * node key and not the operator key.
     */
    @Test
    void aNewOwnerSignsWithTheOperatorKeyOnceItIsRestoredFromItsWords() throws Exception {
        Path root = gitProject();
        ProjectLocation start = service.locate(root);
        NodeIdentity self = start.loadOrCreateIdentity();
        var owner = NodeIdentity.generate();
        var recovery = RecoveryKey.generate();
        var operatorWords = RecoveryKey.generate();
        var ownerStore = new PredictionEventStore(tmp.resolve("owner"), start.projectId());
        ownerStore.append(UUID.randomUUID(), PredictionEventType.PROJECT_SHARED, owner.nodeId(), new ProjectShared(owner.publicKeyEncoded(), recovery.publicKey()).encode(), owner);
        var request = UUID.randomUUID();
        ownerStore.append(UUID.randomUUID(), PredictionEventType.JOIN_REQUESTED, owner.nodeId(), new JoinRequested(request, self.nodeId()).encode(), owner);
        ownerStore.append(UUID.randomUUID(), PredictionEventType.JOIN_ANSWERED, owner.nodeId(), new JoinAnswered(request, self.nodeId(), true, 0).encode(), owner);
        new PolicyService(ownerStore, owner).decide(operatorWords.identity(), List.of(new PolicyService.Decision(PolicyName.VALIDATION, ProjectMetadataCodec.validationValue(STATUS))));
        copyOwnersLog(start, owner, ownerStore, 0);
        new MembershipService(service.locate(root).openCoordinationStore(), self).recover(recovery, Optional.empty());
        assertEquals("OPERATOR_KEY_MISSING", assertThrows(ProjectApplicationException.class,
                () -> ProjectPolicyService.decide(service.locate(root), TYPES, Map.of(PolicyName.REVIEW, "MANDATORY"), Optional.empty())).code(),
                "the owner change moved the node key, not the operator key");

        ProjectPolicyService.restoreOperatorKey(service.locate(root), String.join(" ", operatorWords.words()).toCharArray(), TYPES);
        ProjectPolicyService.decide(service.locate(root), TYPES, Map.of(PolicyName.REVIEW, "MANDATORY"), Optional.empty());

        assertTrue(service.locate(root).review().mandatory());
        assertEquals(STATUS, service.locate(root).validation());
    }

    /**
     * An owner's shared project keeps its policy after sharing from the baseline computer, and can sign again.
     */
    @Test
    void anOwnersSharedProjectKeepsItsPolicyAfterSharingFromTheBaselineComputer() throws Exception {
        Path root = gitProject();
        ProjectLocation start = service.locate(root);
        ProjectPolicyService.decide(start, TYPES, validation(STATUS), Optional.empty());
        new MembershipService(service.locate(root).openCoordinationStore(), start.loadOrCreateIdentity()).share(Optional.empty());

        ProjectLocation owner = service.locate(root);

        assertTrue(owner.policyReceived());
        assertEquals(STATUS, owner.validation());
        ProjectPolicyService.Decided later = ProjectPolicyService.decide(owner, TYPES, Map.of(PolicyName.REVIEW, "MANDATORY"), Optional.empty());
        assertEquals(1, later.written());
        assertTrue(service.locate(root).review().mandatory());
    }

    /**
     * No source file reads the policy from the project file except the codec, the migration and the location door.
     */
    @Test
    void noPolicyReadsTheFileOutsideTheCodecAndTheMigration() throws IOException {
        var source = Path.of("src/main/java/org/synesis/workspace");
        Path module = Files.isDirectory(source) ? source : Path.of("workspace").resolve(source);
        try (var files = Files.walk(module)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                String name = file.getFileName().toString();
                if (name.equals("ProjectMetadataCodec.java") || name.equals("ProjectPolicyService.java") || name.equals("ProjectApplicationService.java")) {
                    continue;
                }
                assertFalse(Files.readString(file).contains("ProjectMetadataCodec.read"), name + " reads policy from the file; only the codec, the migration and the location door may");
            }
        }
    }

    // endregion

    // region Helpers

    /**
     * Creates a Git project with a committed README and returns its root.
     */
    private Path gitProject() throws Exception {
        Path root = Files.createDirectories(tmp.resolve("project"));
        TestGit.run(root, "init");
        TestGit.run(root, "config", "user.name", "Test User");
        TestGit.run(root, "config", "user.email", "test@example.com");
        Files.writeString(root.resolve("README.md"), "# Baseline\n");
        TestGit.run(root, "add", "README.md");
        TestGit.run(root, "commit", "-m", "initial commit");
        service.init(root, false);
        return root;
    }

    /**
     * Builds the policy decision that sets the validation command.
     */
    private static Map<PolicyName, String> validation(ProjectCommandSpec spec) {
        return Map.of(PolicyName.VALIDATION, ProjectMetadataCodec.validationValue(spec));
    }

    /**
     * Writes the project file and commits it.
     */
    private static void commitFile(Path root, String text) throws Exception {
        Files.writeString(root.resolve(PROJECT_FILE), text);
        TestGit.run(root, "add", PROJECT_FILE);
        TestGit.run(root, "commit", "-m", "policy in the file");
    }

    /**
     * Builds the text of a project file with the given extra fields.
     */
    private static String withPolicy(ProjectLocation location, String fields) {
        return "{\"schemaVersion\":2,\"projectId\":\"" + location.projectId() + "\",\"createdAt\":\"" + location.createdAt() + "\"" + fields + "}";
    }

    /** The owner's log as a member copies it: the project shared, a join request for {@code self}, and its answer when {@code answered}. */
    private PredictionEventStore ownersLog(ProjectLocation start, NodeIdentity owner, NodeIdentity self, boolean answered) throws Exception {
        var ownerStore = new PredictionEventStore(tmp.resolve("owner"), start.projectId());
        ownerStore.append(UUID.randomUUID(), PredictionEventType.PROJECT_SHARED, owner.nodeId(), new ProjectShared(owner.publicKeyEncoded(), new byte[0]).encode(), owner);
        var request = UUID.randomUUID();
        ownerStore.append(UUID.randomUUID(), PredictionEventType.JOIN_REQUESTED, owner.nodeId(), new JoinRequested(request, self.nodeId()).encode(), owner);
        if (answered) {
            ownerStore.append(UUID.randomUUID(), PredictionEventType.JOIN_ANSWERED, owner.nodeId(), new JoinAnswered(request, self.nodeId(), true, 0).encode(), owner);
        }
        return ownerStore;
    }

    /**
     * Copies the owner's log entries after the given point into the member's log.
     */
    private static void copyOwnersLog(ProjectLocation member, NodeIdentity owner, PredictionEventStore ownerStore, long after) throws Exception {
        member.openCoordinationStore().placeCopies(owner.nodeId(), ownerStore.entriesAfter(PredictionEventStore.OWN_LOG, after, 100, Integer.MAX_VALUE));
    }

    /**
     * Signs a validation command as the owner.
     */
    private static void ownerSigns(PredictionEventStore ownerStore, NodeIdentity owner, ProjectCommandSpec validation) throws Exception {
        new PolicyService(ownerStore, owner).decide(NodeIdentity.generate(), List.of(new PolicyService.Decision(PolicyName.VALIDATION, ProjectMetadataCodec.validationValue(validation))));
    }

    // endregion
}
