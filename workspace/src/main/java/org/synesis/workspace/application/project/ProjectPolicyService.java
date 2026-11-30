package org.synesis.workspace.application.project;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.synesis.coordination.application.PolicyService;
import org.synesis.coordination.application.PolicyService.Decision;
import org.synesis.coordination.domain.collaboration.ReviewPolicy;
import org.synesis.coordination.domain.membership.MembershipProjection;
import org.synesis.coordination.domain.membership.RecoveryKey;
import org.synesis.coordination.exception.CoordinationArgumentException;
import org.synesis.coordination.domain.operator.OperatorRequest;
import org.synesis.coordination.domain.policy.PolicyEntries.PolicyName;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.coordination.persistence.ReplicationPeers;
import org.synesis.link.identity.IdentityBootstrap;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.link.identity.OperatorKeyException;
import org.synesis.link.identity.OperatorKeyStore;
import org.synesis.workspace.application.ProjectApplicationService.ProjectApplicationException;
import org.synesis.workspace.application.project.execution.ProjectCommandSpec;
import org.synesis.workspace.lifecycle.process.GitProcessRunner;

/**
 * The project's gating policy as the owner's signed decisions give it (ADR-0104, Part A): the door
 * {@code ProjectApplicationService.locate} reads validation, review and the lane gate through, the commands that
 * write a decision, and the migration of a project whose policy is still in {@code project.json}.
 *
 * <p>Once the baseline entry is applied, {@code project.json} is ignored for policy; before it, the file is the
 * policy, as it always was, because nothing else exists to read. If the log cannot be read the policy is unavailable
 * and nothing gates or ungates: reading never falls back to the file. A member computer applies the same rule as the
 * owner once its log holds the owner's accepting answer to its join ({@link Reading#admitted()}): no baseline in the
 * log means the committed file, and a baseline that arrives later replaces it. Before that answer it has no policy: its
 * location refuses every policy accessor ({@link PolicyNotReceivedException}) instead of integrating with the gate off,
 * while everything else on it works so the log can arrive.</p>
 *
 * <p>Writing needs the operator key, which a person unlocks with a passphrase at a terminal. This class is used by
 * commands a person runs; the MCP server and the daemon read policy and never write it. Every passphrase and every
 * set of recovery words it is handed is wiped before it returns.</p>
 */
public final class ProjectPolicyService {

    // region Constants

    /**
     * The operator request raised when the file and the committed file disagree on a policy nobody has signed yet.
     */
    public static final String ADOPTION_CONDITION = "policy_adoption_needs_confirmation";

    /**
     * The project file as Git names it on the control branch's head.
     */
    private static final String COMMITTED_PROJECT_FILE = "HEAD:.synesis/project.json";

    /**
     * The prefix of an operator request ID; {@link #REQUEST_ID_HEX} random hex characters follow it.
     */
    private static final String REQUEST_ID_PREFIX = "opr_";

    /**
     * How many hex characters of a random UUID make an operator request ID.
     */
    private static final int REQUEST_ID_HEX = 16;

    /**
     * The refusal when no passphrase could be asked for, shared by every command that unlocks or stores the key.
     */
    private static final String NO_PASSPHRASE = "The operator key needs a passphrase typed at a terminal, and none could be asked for";

    // endregion

    // region Types

    /**
     * The policy in force, as the signed log gives it.
     *
     * @param validation           the validation command, or {@code null} for none
     * @param validationAlsoInLane whether it also runs in each lane alone
     * @param review               the review policy of every work group announced
     * @param unsandboxedAllowed   whether agents' commands may run on a computer with no sandbox
     * @param sandboxPaths         the extra sandbox folders, one {@code ro:} or {@code rw:} line each
     * @param revision             the owner-statement revision, the one the next decision is written at
     * @param statements           how many decisions are applied, the baseline included
     * @param operatorKeyId        the registered operator key as a node ID derived from its public half, to compare by eye
     */
    public record Snapshot(ProjectCommandSpec validation, boolean validationAlsoInLane, ReviewPolicy review, boolean unsandboxedAllowed,
                           String sandboxPaths, long revision, long statements, String operatorKeyId) {
    }

    /**
     * What this computer's log says about policy.
     *
     * @param snapshot       the policy in force, or empty before a baseline is applied
     * @param shared         whether the project is shared
     * @param ownsTheProject whether this computer may write decisions: it is the owner, or the project is not shared
     * @param admitted       whether this computer's log holds the owner's accepting answer to its own join request, so it has
     *                       every entry the owner had when it admitted this computer; a baseline signed before then is in the log
     */
    public record Reading(Optional<Snapshot> snapshot, boolean shared, boolean ownsTheProject, boolean admitted) {
    }

    /**
     * The policy a file holds, which is what a baseline adopts.
     *
     * @param validation      the validation command, or {@code null}
     * @param alsoInLane      whether it also runs in each lane alone
     * @param reviewMandatory whether review is mandatory
     */
    public record FilePolicy(ProjectCommandSpec validation, boolean alsoInLane, boolean reviewMandatory) {

        /**
         * Reads the policy a location's file declares.
         *
         * @param location the location as the file reads
         * @return its policy
         */
        static FilePolicy of(ProjectLocation location) {
            return new FilePolicy(location.validation(), location.validationAlsoInLane(), location.review().mandatory());
        }

        /**
         * Whether this is what a project with no policy has.
         *
         * @return whether nothing is declared
         */
        public boolean isDefault() {
            return validation == null && !alsoInLane && !reviewMandatory;
        }

        /**
         * The decisions a baseline signs to adopt this policy, in the order they are written.
         *
         * @return one value per policy name
         */
        private Map<PolicyName, String> decisions() {
            var decisions = new LinkedHashMap<PolicyName, String>();
            decisions.put(PolicyName.VALIDATION, ProjectMetadataCodec.validationValue(validation));
            decisions.put(PolicyName.VALIDATION_ALSO_IN_LANE, Boolean.toString(alsoInLane));
            decisions.put(PolicyName.REVIEW, reviewMandatory ? "MANDATORY" : "NONE");
            return decisions;
        }

        /**
         * Describes the policy for a person, as doctor and the adoption request show it.
         *
         * @return one line naming each setting
         */
        private String describe() {
            return "validation=" + (validation == null ? "none" : String.join(" ", validation.argv())) + " alsoInLane=" + alsoInLane + " review="
                    + (reviewMandatory ? "mandatory" : "none");
        }
    }

    /**
     * The two places an unsigned policy can be read from.
     *
     * @param head              the file as committed on the control branch's head, or empty when it is not committed
     * @param working           the file in the working tree
     * @param needsConfirmation whether adopting either one silently could adopt an edit nobody confirmed
     */
    public record Adoption(Optional<FilePolicy> head, FilePolicy working, boolean needsConfirmation) {
    }

    /**
     * Which copy of the file a person adopts as the baseline.
     */
    public enum AdoptionChoice {
        /**
         * The file as committed on the control branch's head: only integration moves that branch.
         */
        HEAD,
        /**
         * The file in the working tree.
         */
        FILE
    }

    /**
     * Asks a person for the operator key's passphrase.
     */
    @FunctionalInterface
    public interface OperatorPrompt {

        /**
         * Asks for the passphrase.
         *
         * @param newKey whether a key is being created, so the person should type it twice
         * @return the passphrase, or {@code null} when no person can be asked; the caller clears it
         * @throws IOException when the terminal cannot be read
         */
        char[] passphrase(boolean newKey) throws IOException;
    }

    /**
     * What a decision command did.
     *
     * @param written       how many entries were appended, the baseline included
     * @param revision      the owner-statement revision after the write
     * @param entry         the sequence of the last entry written in this computer's log, or zero when none
     * @param adopted       what the baseline adopted from the file, or empty when this command wrote no baseline
     * @param operatorKeyId the operator key that signed, as a node ID derived from its public half
     * @param operatorWords the 24 recovery words of the operator key this command made, to show once; empty when it
     *                      used a key that existed
     */
    public record Decided(int written, long revision, long entry, Optional<FilePolicy> adopted, String operatorKeyId, List<String> operatorWords) {
    }

    /**
     * The policy of one location, read from the log when asked and again when an entry has been recorded since.
     */
    private static final class LogPolicy implements ProjectLocation.PolicySource {

        /**
         * The location as the file reads, whose log is the source.
         */
        private final ProjectLocation file;

        /**
         * How many entries the log had recorded when {@link #cached} was read, or {@code -1} before the first read.
         */
        private long recorded = -1;

        /**
         * The policy last read, or {@code null} before the first read.
         */
        private ProjectLocation.Policy cached;

        /**
         * Creates the source for one location.
         *
         * @param file the location as the file reads
         */
        LogPolicy(ProjectLocation file) {
            this.file = file;
        }

        @Override
        public synchronized ProjectLocation.Policy current() {
            // Every change of the policy begins with an entry recorded in this computer's log or a copy of another's
            var now = PredictionEventStore.recordedEvents(file.coordinationDirectory());
            if (cached != null && now == recorded) {
                return cached;
            }

            Reading reading;
            try {
                reading = read(file);
            } catch (ProjectApplicationException unreadable) {
                throw new PolicyUnavailableException(unreadable);
            }

            cached = policyOf(reading);
            recorded = now;
            return cached;
        }

        /**
         * Chooses the policy a reading puts in force: the signed one, none for a member not yet admitted, or the file.
         *
         * @param reading what the log says
         * @return the policy in force
         * @throws PolicyUnavailableException when this computer made an operator key but the log has lost the baseline
         */
        private ProjectLocation.Policy policyOf(Reading reading) {
            if (reading.snapshot().isPresent()) {
                var signed = reading.snapshot().get();
                return new ProjectLocation.Policy(signed.validation(), signed.review(), signed.validationAlsoInLane(), true, signed.unsandboxedAllowed());
            }

            if (!reading.ownsTheProject() && !reading.admitted()) {
                return new ProjectLocation.Policy(null, ReviewPolicy.none(), false, false, false);
            }

            // This computer made the project's operator key, so a baseline was meant to exist. A log without it has lost
            // it, and the file an agent could have written is not the policy
            if (reading.ownsTheProject() && Files.exists(file.operatorKeyFile())) {
                throw new PolicyUnavailableException(new IOException("an operator key exists on this computer but the log holds no baseline"));
            }

            return new ProjectLocation.Policy(file.validation(), file.review(), file.validationAlsoInLane(), true, false);
        }
    }

    // endregion

    /**
     * Not instantiable: every operation is static.
     */
    private ProjectPolicyService() {
    }

    // region Reading

    /**
     * Gives a location read from the file the policy of the signed log, once the log has a baseline. The log is read
     * when a gate first asks for policy, not when the location is made, so a command that never asks does not need a
     * readable log, and a location kept for a long time follows the log: it is read again whenever an entry has been
     * recorded since. A log that cannot be read refuses the gate ({@link PolicyUnavailableException}); a member that
     * has not applied the owner's baseline refuses every policy accessor ({@link PolicyNotReceivedException}) while
     * everything else on it works, so the baseline can arrive.
     *
     * @param file the location as the file reads
     * @return the same location with the policy in force
     */
    public static ProjectLocation overlay(ProjectLocation file) {
        return file.withPolicySource(new LogPolicy(file));
    }

    /**
     * Reads the policy from this computer's log without changing anything.
     *
     * @param location the project
     * @return what the log says
     * @throws ProjectApplicationException {@code POLICY_UNAVAILABLE} when the log cannot be read, or holds a decision
     *                                     this build cannot read
     */
    public static Reading read(ProjectLocation location) throws ProjectApplicationException {
        var coordination = location.coordinationDirectory();
        if (!Files.isDirectory(coordination) || PredictionEventStore.recordedEvents(coordination) == 0) {
            return new Reading(Optional.empty(), false, !joining(coordination), false);
        }

        try {
            return read(location, PredictionEventStore.openReadOnly(coordination, location.projectId()));
        } catch (IOException | GeneralSecurityException | RuntimeException unreadable) {
            throw new ProjectApplicationException("POLICY_UNAVAILABLE", "The project's signed policy could not be read from its log, so no gate runs and none is skipped", unreadable);
        }
    }

    /**
     * Compares the file with the policy in force, for doctor.
     *
     * @param location the project
     * @return a description of how the file disagrees, or empty when it agrees or no baseline exists
     * @throws ProjectApplicationException when the log cannot be read
     */
    public static Optional<String> fileDisagreement(ProjectLocation location) throws ProjectApplicationException {
        var reading = read(location);
        if (reading.snapshot().isEmpty()) {
            return Optional.empty();
        }

        FilePolicy file;
        try {
            file = FilePolicy.of(ProjectMetadataCodec.readFile(location));
        } catch (IOException unreadable) {
            return Optional.empty();
        }

        var policy = reading.snapshot().get();
        var signed = new FilePolicy(policy.validation(), policy.validationAlsoInLane(), policy.review().mandatory());
        if (file.equals(signed)) {
            return Optional.empty();
        }

        return Optional.of("this file says " + file.describe() + ", the signed policy says " + signed.describe() + "; the signed policy is used");
    }

    // endregion

    // region Migration

    /**
     * Finds what a baseline would adopt: the file as committed on the control branch's head, because only integration
     * moves that branch and agents cannot reach it, and the file in the working tree, which any process can write.
     *
     * @param location the project
     * @return the two copies and whether they disagree enough to need a person's pick
     * @throws ProjectApplicationException when the file cannot be read
     */
    public static Adoption adoption(ProjectLocation location) throws ProjectApplicationException {
        try {
            var working = FilePolicy.of(ProjectMetadataCodec.readFile(location));
            var head = committedPolicy(location);
            // Untracked, uncommitted or outside Git, the file has nothing to vouch for it: it is adopted without a
            // question only when it declares nothing
            var needs = head.map(committed -> !committed.equals(working)).orElse(!working.isDefault());
            return new Adoption(head, working, needs);
        } catch (IOException unreadable) {
            throw new ProjectApplicationException("MALFORMED", "Project metadata is malformed", unreadable);
        }
    }

    /**
     * Raises or closes the operator request that asks a person to confirm the policy to adopt (ADR-0104, Migration),
     * on the computer that owns the project. Raised once while the file and the committed file disagree and no
     * baseline exists; closed when a baseline is applied or the disagreement is gone.
     *
     * @param location the project
     * @param store    this computer's log, open for appends
     * @param node     this computer's node key
     * @return whether a request is open after this call
     * @throws IOException              when an entry is refused
     * @throws GeneralSecurityException when signing fails
     */
    public static boolean reconcileAdoptionRequest(ProjectLocation location, PredictionEventStore store, NodeIdentity node) throws IOException, GeneralSecurityException {
        var membership = store.membershipProjection();
        if (membership.shared() && !membership.owner().map(owner -> owner.equals(node.nodeId())).orElse(false)) {
            return false;
        }

        var open = store.operatorRequestProjection().open(ADOPTION_CONDITION);
        Adoption found;
        try {
            found = adoption(location);
        } catch (ProjectApplicationException unreadable) {
            // Nothing new is known about the file: a request that stands stands
            return open.isPresent();
        }

        var needed = !store.policyProjection().baselineApplied() && found.needsConfirmation();
        if (needed && open.isEmpty()) {
            var evidence = "committed: " + found.head().map(FilePolicy::describe).orElse("not committed") + "\nworking file: " + found.working().describe();
            var request = OperatorRequest.raised(REQUEST_ID_PREFIX + UUID.randomUUID().toString().replace("-", "").substring(0, REQUEST_ID_HEX), ADOPTION_CONDITION,
                    "The policy in .synesis/project.json differs from the committed one, or is uncommitted, so no policy is signed. Pick one with 'synesis project policy adopt --from head' or '--from file'.", evidence);
            store.append(UUID.randomUUID(), PredictionEventType.OPERATOR_REQUEST_RAISED, node.nodeId(), request.encodeRaised(), node);
            return true;
        }

        if (!needed && open.isPresent()) {
            store.append(UUID.randomUUID(), PredictionEventType.OPERATOR_REQUEST_CLOSED, node.nodeId(),
                    OperatorRequest.encodeClosed(open.get().id(), "The policy was signed or the files agree."), node);
            return false;
        }

        return open.isPresent();
    }

    // endregion

    // region Writing

    /**
     * Signs decisions with the operator key, writing the baseline first on a project that has none: the policy of the
     * file the person picked (or the only one, when no pick is needed), then the decisions asked for.
     *
     * @param location  the project
     * @param prompt    how to ask a person for the passphrase
     * @param decisions what to decide, which wins over what the baseline adopts
     * @param choice    which copy of the file to adopt when a baseline is written and the copies disagree; may be empty
     * @return what was written
     * @throws ProjectApplicationException {@code NOT_THE_OWNER}, {@code POLICY_UNAVAILABLE}, {@code OPERATOR_KEY_UNAVAILABLE}
     *                                     (no person to ask), {@code OPERATOR_PASSPHRASE_WRONG}, {@code OPERATOR_KEY_MISSING}
     *                                     (a baseline exists but its key is not on this computer), {@code OPERATOR_KEY_MISMATCH},
     *                                     {@code POLICY_ADOPTION_NEEDS_CONFIRMATION}, or the entry's refusal
     */
    public static Decided decide(ProjectLocation location, OperatorPrompt prompt, Map<PolicyName, String> decisions, Optional<AdoptionChoice> choice)
            throws ProjectApplicationException {
        Objects.requireNonNull(prompt, "prompt");
        if (decisions.containsKey(PolicyName.VALIDATION)) {
            requireReadableValidation(decisions.get(PolicyName.VALIDATION));
        }

        var reading = read(location);
        if (!reading.ownsTheProject()) {
            throw new ProjectApplicationException("NOT_THE_OWNER", "Only the owner's computer decides the project's policy");
        }

        var wanted = new LinkedHashMap<PolicyName, String>();
        Optional<FilePolicy> adopted = Optional.empty();
        var baseline = reading.snapshot().isPresent();
        if (!baseline) {
            var picked = pick(adoption(location), choice);
            adopted = Optional.of(picked);
            wanted.putAll(picked.decisions());
        }
        wanted.putAll(decisions);

        var keys = new OperatorKeyStore(location.operatorKeyFile());
        char[] passphrase = null;
        RecoveryKey words = null;
        var signed = false;
        try {
            var creating = !keys.exists();
            if (creating && baseline) {
                throw new ProjectApplicationException("OPERATOR_KEY_MISSING", "This project has a signed policy, but its operator key is not on this computer");
            }

            passphrase = requirePassphrase(prompt, creating);
            // A new key comes from 24 words the person keeps, so a lost file or passphrase is restored by the words alone
            // and no entry, file or node key can replace the key
            NodeIdentity operator;
            if (creating) {
                var fresh = RecoveryKey.generate();
                operator = keys.create(passphrase, fresh.identity());
                // Set only once the file is this command's own, so a failure discards nothing else
                words = fresh;
            } else {
                operator = keys.unlock(passphrase);
            }

            var pending = wanted.entrySet().stream().map(entry -> new Decision(entry.getKey(), entry.getValue())).toList();
            var written = new PolicyService(location.openCoordinationStore(), location.loadOrCreateIdentity()).decide(operator, pending);
            signed = true;
            return new Decided(written.written(), written.revision(), written.entry(), adopted, NodeIdentity.deriveNodeId(operator.publicKeyEncoded()),
                    words == null ? List.of() : words.words());
        } catch (OperatorKeyException wrong) {
            throw new ProjectApplicationException(wrong.code(), "The operator key could not be used");
        } catch (CoordinationException refused) {
            throw new ProjectApplicationException(refused.code(), "The decision was refused: " + refused.code());
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            throw new ProjectApplicationException("POLICY_WRITE_FAILED", "The decision could not be written", failure);
        } finally {
            wipe(passphrase);
            if (words != null && !signed) {
                discardUnregistered(location, NodeIdentity.deriveNodeId(words.publicKey()));
            }
        }
    }

    /**
     * Puts the project's operator key back on this computer from its 24 recovery words, under a new passphrase: for a
     * lost key file or passphrase, or a new owner's computer. The words must give the key the log registered, so they
     * restore that key and never register another. Nothing is written to the log.
     *
     * @param location the project
     * @param words    the 24 words, as the person typed them, or {@code null} for none; wiped before this returns
     * @param prompt   how to ask a person for the new passphrase
     * @return the restored key as a node ID derived from its public half
     * @throws ProjectApplicationException {@code POLICY_BASELINE_REQUIRED} (no key is registered yet), a
     *                                     {@code RECOVERY_WORDS_*} code for words that cannot be read,
     *                                     {@code OPERATOR_WORDS_WRONG}, {@code OPERATOR_KEY_UNAVAILABLE}, a passphrase
     *                                     refusal, or {@code OPERATOR_KEY_RESTORE_FAILED}
     */
    public static String restoreOperatorKey(ProjectLocation location, char[] words, OperatorPrompt prompt) throws ProjectApplicationException {
        try {
            Objects.requireNonNull(prompt, "prompt");
            var registered = read(location).snapshot().orElseThrow(() -> new ProjectApplicationException("POLICY_BASELINE_REQUIRED",
                    "This project has no signed policy yet, so it has no operator key to restore"));
            var operator = recoveryIdentity(words);
            var keyId = NodeIdentity.deriveNodeId(operator.publicKeyEncoded());
            if (!keyId.equals(registered.operatorKeyId())) {
                throw new ProjectApplicationException("OPERATOR_WORDS_WRONG", "These words give another key than the operator key this project registered");
            }

            storeRestored(location, operator, prompt);
            return keyId;
        } finally {
            wipe(words);
        }
    }

    // endregion

    // region Log helpers

    /**
     * Reads the policy and membership from an open log.
     *
     * @param location the project
     * @param store    the log, open for reading
     * @return what the log says
     * @throws IOException when the log cannot be read
     */
    private static Reading read(ProjectLocation location, PredictionEventStore store) throws IOException {
        var policy = store.policyProjection();
        var membership = store.membershipProjection();
        var self = localNode(location);
        var owns = !membership.shared() || membership.owner().map(owner -> owner.equals(self)).orElse(false);
        var admitted = admitted(membership, self);
        if (!policy.baselineApplied()) {
            return new Reading(Optional.empty(), membership.shared(), owns, admitted);
        }

        var snapshot = new Snapshot(ProjectMetadataCodec.parseValidationValue(policy.validation()), policy.validationAlsoInLane(),
                policy.reviewMandatory() ? ReviewPolicy.mandatoryIndependent() : ReviewPolicy.none(), policy.unsandboxedAllowed(),
                policy.sandboxPaths(), membership.revision(), policy.statements(), NodeIdentity.deriveNodeId(policy.operatorKey().orElseThrow()));
        return new Reading(Optional.of(snapshot), membership.shared(), owns, admitted);
    }

    /**
     * Whether the owner accepted this computer's own join request. The owner's own answer counts, not a member's
     * acceptance: the owner's log is replicated in order, so the answer is behind every owner entry written before it,
     * a baseline included.
     *
     * @param membership the log's membership
     * @param self       this computer's node ID
     * @return whether this computer is an admitted member
     */
    private static boolean admitted(MembershipProjection membership, String self) {
        return membership.isMember(self) && membership.requests().stream()
                .anyMatch(request -> request.joinerNodeId().equals(self) && request.answeredByOwner() && request.accepted().orElse(false));
    }

    /**
     * Whether this computer joined another's project by dialing its inviter and has not received a single entry yet, so
     * that an empty log means "not synced" and not "a project of my own". Unreadable peers count as joining: a computer
     * that cannot say it owns the project does not decide for it. A computer that only carries the older follower role
     * ({@code project follow}) is not counted: its log is a copy of the leader's and that role predates the baseline.
     *
     * @param coordination the coordination directory
     * @return whether this computer is waiting for another's log
     */
    private static boolean joining(Path coordination) {
        if (!Files.isDirectory(coordination)) {
            return false;
        }

        try {
            return !ReplicationPeers.read(coordination).dialed().isEmpty();
        } catch (IOException | RuntimeException unreadable) {
            return true;
        }
    }

    /**
     * This computer's node ID without creating anything.
     *
     * @param location the project
     * @return the node ID, empty when the identity cannot be read, which owns nothing
     */
    private static String localNode(ProjectLocation location) {
        return new IdentityBootstrap(location.linkDirectory()).inspect().nodeId();
    }

    /**
     * Reads the policy of the project file as committed on the control branch's head.
     *
     * @param location the project
     * @return the committed policy, or empty when the file is not committed or Git cannot show it
     */
    private static Optional<FilePolicy> committedPolicy(ProjectLocation location) {
        try {
            var shown = GitProcessRunner.runResult(location.root(), "show", COMMITTED_PROJECT_FILE);
            if (shown.exitCode() != 0) {
                return Optional.empty();
            }

            return Optional.of(FilePolicy.of(ProjectMetadataCodec.readDocument(location, shown.output())));
        } catch (IOException | RuntimeException notCommitted) {
            return Optional.empty();
        }
    }

    /**
     * Picks the file copy a baseline adopts: the person's choice, or the only one when the copies agree.
     *
     * @param found  the two copies
     * @param choice the person's pick, or empty
     * @return the policy to adopt
     * @throws ProjectApplicationException {@code POLICY_ADOPTION_NEEDS_CONFIRMATION} when a pick is needed and none was
     *                                     made, or the pick names a copy that does not exist
     */
    private static FilePolicy pick(Adoption found, Optional<AdoptionChoice> choice) throws ProjectApplicationException {
        if (choice.isPresent()) {
            return switch (choice.get()) {
                case FILE -> found.working();
                case HEAD -> found.head().orElseThrow(() -> new ProjectApplicationException("POLICY_ADOPTION_NEEDS_CONFIRMATION",
                        "project.json is not committed on the control branch, so there is no committed policy to adopt; use --from file"));
            };
        }

        if (found.needsConfirmation()) {
            throw new ProjectApplicationException("POLICY_ADOPTION_NEEDS_CONFIRMATION",
                    "The policy in project.json differs from the committed one, or is not committed; choose with 'synesis project policy adopt --from head' or '--from file'");
        }

        return found.head().orElse(found.working());
    }

    /**
     * Refuses a validation command the reader would refuse, since a signed one that does not read back would leave the
     * project's policy unreadable.
     *
     * @param value the validation decision's value
     * @throws ProjectApplicationException {@code PROJECT_INVALID} when the value cannot be read back
     */
    private static void requireReadableValidation(String value) throws ProjectApplicationException {
        try {
            ProjectMetadataCodec.parseValidationValue(value);
        } catch (IOException | RuntimeException invalid) {
            throw new ProjectApplicationException("PROJECT_INVALID", "The validation command is not valid: " + invalid.getMessage(), invalid);
        }
    }

    // endregion

    // region Key helpers

    /**
     * Asks for a passphrase and refuses when no person could give one.
     *
     * @param prompt how to ask
     * @param newKey whether a key is being created
     * @return a non-empty passphrase, which the caller wipes
     * @throws ProjectApplicationException {@code OPERATOR_KEY_UNAVAILABLE} when none was given
     * @throws IOException                 when the terminal cannot be read
     */
    private static char[] requirePassphrase(OperatorPrompt prompt, boolean newKey) throws ProjectApplicationException, IOException {
        var passphrase = prompt.passphrase(newKey);
        if (passphrase == null || passphrase.length == 0) {
            throw new ProjectApplicationException("OPERATOR_KEY_UNAVAILABLE", NO_PASSPHRASE);
        }

        return passphrase;
    }

    /**
     * Turns typed recovery words into the key they give.
     *
     * @param words the typed words, or {@code null} for none
     * @return the key the words give
     * @throws ProjectApplicationException a {@code RECOVERY_WORDS_*} code for words that cannot be read
     */
    private static NodeIdentity recoveryIdentity(char[] words) throws ProjectApplicationException {
        // shortcut: RecoveryKey parses a String, so the phrase lives as one until collected; a char[] overload there would end that
        try {
            return RecoveryKey.fromWords(words == null ? "" : new String(words)).identity();
        } catch (CoordinationArgumentException unreadable) {
            throw new ProjectApplicationException(unreadable.getMessage().split(":")[0], unreadable.getMessage());
        }
    }

    /**
     * Stores a restored operator key under a new passphrase the person types.
     *
     * @param location the project
     * @param operator the key the words gave
     * @param prompt   how to ask for the new passphrase
     * @throws ProjectApplicationException {@code OPERATOR_KEY_UNAVAILABLE}, a passphrase refusal, or
     *                                     {@code OPERATOR_KEY_RESTORE_FAILED}
     */
    private static void storeRestored(ProjectLocation location, NodeIdentity operator, OperatorPrompt prompt) throws ProjectApplicationException {
        char[] passphrase = null;
        try {
            passphrase = requirePassphrase(prompt, true);
            new OperatorKeyStore(location.operatorKeyFile()).restore(passphrase, operator);
        } catch (OperatorKeyException refused) {
            throw new ProjectApplicationException(refused.code(), "The operator key could not be stored");
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            throw new ProjectApplicationException("OPERATOR_KEY_RESTORE_FAILED", "The operator key could not be stored", failure);
        } finally {
            wipe(passphrase);
        }
    }

    /**
     * Deletes a key this command made whose words were never shown, unless the log registered it after all: a kept file
     * would be signed with on the next run, and no one would hold its words. Unsure means kept.
     *
     * @param location the project
     * @param keyId    the made key's ID
     */
    private static void discardUnregistered(ProjectLocation location, String keyId) {
        try {
            if (read(location).snapshot().map(Snapshot::operatorKeyId).filter(keyId::equals).isEmpty()) {
                Files.deleteIfExists(location.operatorKeyFile());
            }
        } catch (ProjectApplicationException | IOException unsure) {
            // The decision's own failure is what the person sees
        }
    }

    /**
     * Overwrites a secret held in an array, so it does not outlive its use.
     *
     * @param secret the secret, or {@code null} when none was read
     */
    private static void wipe(char[] secret) {
        if (secret != null) {
            Arrays.fill(secret, '\0');
        }
    }

    // endregion
}
