package org.synesis.coordination.domain.membership;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.synesis.coordination.domain.membership.MembershipEntries.JoinAnswered;
import org.synesis.coordination.domain.membership.MembershipEntries.JoinPolicy;
import org.synesis.coordination.domain.membership.MembershipEntries.JoinPolicySet;
import org.synesis.coordination.domain.membership.MembershipEntries.JoinRequested;
import org.synesis.coordination.domain.membership.MembershipEntries.MemberCard;
import org.synesis.coordination.domain.membership.MembershipEntries.MemberRemoved;
import org.synesis.coordination.domain.membership.MembershipEntries.OwnerChanged;
import org.synesis.coordination.domain.membership.MembershipEntries.ProjectShared;
import org.synesis.coordination.domain.policy.PolicyEntries.ProjectPolicySet;
import org.synesis.coordination.domain.prediction.ApplyMode;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.exception.MissingReferenceException;
import org.synesis.link.identity.NodeIdentity;

/**
 * Who belongs to a shared project, read from the membership entries (ADR-0098 step 6, "Membership and keys"; designer
 * items 7 to 12). The owner key is the owner computer's node key; the owner's statements carry the revision they were
 * written at, the number of owner statements before them, so an old one cannot be replayed. A project with no
 * {@code PROJECT_SHARED} is not shared, and nothing here refuses anything there.
 *
 * <p>Every rule is checked in {@link #validate}, on this computer's own append and on arrival alike; an arriving entry
 * that breaks one counts for nothing, as in step 4. An arriving entry that refers to what this computer has not
 * applied yet (a request in another member's log, an acceptance not arrived, an owner statement of a later revision)
 * waits for it, so every computer ends with the same membership whatever the order. One rule reaches every entry, not
 * only membership ones: an entry of a removed computer's log after the head its removal names counts for nothing.</p>
 */
public final class MembershipProjection {

    // region Constants

    /**
     * Refusal of an owner statement not written at the current revision.
     */
    private static final String REVISION_STALE = "STATEMENT_REVISION_STALE";

    /**
     * Refusal of an answer to a join request this computer has not applied.
     */
    private static final String REQUEST_NOT_FOUND = "JOIN_REQUEST_NOT_FOUND";

    /**
     * Refusal of a second answer where one already decides.
     */
    private static final String ALREADY_ANSWERED = "JOIN_ALREADY_ANSWERED";

    /**
     * Refusal of a removal of a computer that is not a member, or is the owner.
     */
    private static final String NOT_REMOVABLE = "NOT_A_REMOVABLE_MEMBER";

    /**
     * Refusal of an owner change to a computer that is not a member.
     */
    private static final String NEW_OWNER_NOT_A_MEMBER = "NEW_OWNER_NOT_A_MEMBER";

    /**
     * Refusal of a recovery statement that is missing its key, used before, or ahead of this computer.
     */
    private static final String RECOVERY_INVALID = "RECOVERY_STATEMENT_INVALID";

    /**
     * Refusal of a recovery signature that does not verify.
     */
    private static final String RECOVERY_SIGNATURE_INVALID = "RECOVERY_SIGNATURE_INVALID";

    /**
     * Writes a recovery signature as the text it is remembered by.
     */
    private static final HexFormat HEX = HexFormat.of();

    // region Fields

    /**
     * Whether {@code PROJECT_SHARED} has been applied.
     */
    private boolean shared;

    /**
     * The owner's computer; null before the project is shared.
     */
    private String ownerNodeId;

    /**
     * The recovery key's public half; empty when the project has none.
     */
    private byte[] recoveryPublicKey = new byte[0];

    /**
     * The number of owner statements applied: the revision the next one is written at.
     */
    private long revision;

    /**
     * Who may answer a join besides the owner, now.
     */
    private JoinPolicy policy = JoinPolicy.OWNER_ONLY;

    /**
     * Each policy by the revision it took effect at, so a member's answer is judged by the policy it was written under.
     */
    private final TreeMap<Long, JoinPolicy> policies = new TreeMap<>();

    /**
     * The current members, the owner first.
     */
    private final Set<String> members = new LinkedHashSet<>();

    /**
     * Every computer ever admitted, removed ones included.
     */
    private final Set<String> everMembers = new LinkedHashSet<>();

    /**
     * The head of each removed computer's log its removal names.
     */
    private final Map<String, Long> removedHeads = new LinkedHashMap<>();

    /**
     * Every join request, by its identifier, oldest first.
     */
    private final Map<UUID, JoinRequest> requests = new LinkedHashMap<>();

    /**
     * Each member's retained invitation, by computer.
     */
    private final Map<String, String> cards = new LinkedHashMap<>();

    /**
     * Recovery signatures already used: one authorises one change, never a second one later.
     */
    private final Set<String> usedRecoveryStatements = new LinkedHashSet<>();

    /**
     * The project the recovery statements name.
     */
    private final UUID projectId;

    // region Constructors

    /**
     * Creates an empty projection.
     *
     * @param projectId the project the recovery statements name
     */
    public MembershipProjection(UUID projectId) {
        this.projectId = projectId;
    }

    // region Nested types

    /**
     * One join request and its answer.
     *
     * @param requestId       the request
     * @param joinerNodeId    the joining computer
     * @param inviterNodeId   the member that holds its session and wrote the request
     * @param accepted        the answer applied, or empty while none is
     * @param answeredByOwner whether the owner gave that answer
     */
    public record JoinRequest(UUID requestId, String joinerNodeId, String inviterNodeId, Optional<Boolean> accepted,
                              boolean answeredByOwner) {
    }

    // region Public methods

    /**
     * Checks an entry against the membership rules without changing anything.
     *
     * @param event the entry
     * @param mode  how it is judged; a replay is not judged again
     * @throws IOException with the rule it breaks
     */
    public synchronized void validate(PredictionEvent event, ApplyMode mode) throws IOException {
        if (mode == ApplyMode.REPLAY) {
            return;
        }

        var signer = event.actorNodeId();
        var head = removedHeads.get(signer);
        if (head != null && event.sequence() > head) {
            throw new CoordinationException("MEMBER_REMOVED");
        }

        // An entry of a removed computer up to its head was written while it belonged, and is judged so wherever it
        // arrives, before or after the removal (designer item 10).
        var writtenAsMember = members.contains(signer) || head != null;
        switch (event.type()) {
            case PROJECT_SHARED -> {
                var payload = ProjectShared.decode(event.payload());
                if (shared) {
                    throw new CoordinationException("PROJECT_ALREADY_SHARED");
                }

                requireKeyOf(payload.ownerPublicKey(), signer, "OWNER_KEY_NOT_THE_SIGNERS");
            }
            case JOIN_REQUESTED -> {
                var payload = JoinRequested.decode(event.payload());
                requireWrittenAsMember(signer, writtenAsMember, mode);
                if (!NodeIdentity.isNodeId(payload.joinerNodeId())) {
                    throw new CoordinationException("JOINER_NOT_A_NODE_ID");
                }

                if (members.contains(payload.joinerNodeId())) {
                    throw new CoordinationException("ALREADY_A_MEMBER");
                }

                if (requests.containsKey(payload.requestId())) {
                    throw new CoordinationException("JOIN_REQUEST_EXISTS");
                }
            }
            case JOIN_ANSWERED -> validateAnswer(JoinAnswered.decode(event.payload()), signer, writtenAsMember, mode);
            case JOIN_POLICY_SET -> requireOwnerStatement(signer, JoinPolicySet.decode(event.payload()).revision(), mode);
            case PROJECT_POLICY_SET -> {
                var stated = ProjectPolicySet.decode(event.payload()).revision();
                if (shared) {
                    requireOwnerStatement(signer, stated, mode);
                } else {
                    // Before the project is shared the baseline's computer is the only writer, and the same counter
                    // orders its decisions; the policy projection judges who that is.
                    if (stated > revision) {
                        throw missing(mode, REVISION_STALE);
                    }

                    requireRevision(stated);
                }
            }
            case MEMBER_REMOVED -> {
                var payload = MemberRemoved.decode(event.payload());
                requireOwnerStatement(signer, payload.revision(), mode);
                if (!members.contains(payload.nodeId()) && !everMembers.contains(payload.nodeId())) {
                    // A member accepted by another member's entry this computer has not applied yet
                    throw missing(mode, NOT_REMOVABLE);
                }

                if (!members.contains(payload.nodeId()) || payload.nodeId().equals(ownerNodeId)) {
                    throw new CoordinationException(NOT_REMOVABLE);
                }
            }
            case MEMBER_CARD -> {
                MemberCard.decode(event.payload());
                requireWrittenAsMember(signer, writtenAsMember, mode);
            }
            case OWNER_CHANGED -> validateOwnerChange(OwnerChanged.decode(event.payload()), signer, writtenAsMember, mode);
            default -> {
            }
        }
    }


    /**
     * Applies a judged entry.
     *
     * @param event the entry
     * @throws IOException when its payload cannot be read
     */
    public synchronized void apply(PredictionEvent event) throws IOException {
        var signer = event.actorNodeId();
        switch (event.type()) {
            case PROJECT_SHARED -> {
                var payload = ProjectShared.decode(event.payload());
                if (shared) {
                    return;
                }

                shared = true;
                ownerNodeId = signer;
                recoveryPublicKey = payload.recoveryPublicKey();
                admit(signer);
            }
            case JOIN_REQUESTED -> {
                var payload = JoinRequested.decode(event.payload());
                requests.putIfAbsent(payload.requestId(), new JoinRequest(payload.requestId(), payload.joinerNodeId(), signer, Optional.empty(), false));
            }
            case JOIN_ANSWERED -> applyAnswer(JoinAnswered.decode(event.payload()), signer);
            case JOIN_POLICY_SET -> {
                revision++;
                policy = JoinPolicySet.decode(event.payload()).policy();
                policies.put(revision, policy);
            }
            case PROJECT_POLICY_SET -> revision++;
            case MEMBER_REMOVED -> {
                var payload = MemberRemoved.decode(event.payload());
                members.remove(payload.nodeId());
                removedHeads.put(payload.nodeId(), payload.head());
                cards.remove(payload.nodeId());
                revision++;
            }
            case MEMBER_CARD -> {
                // A removed computer's card, written while it belonged, is not dialed any more
                if (members.contains(signer)) {
                    cards.put(signer, MemberCard.decode(event.payload()).invitation());
                }
            }
            case OWNER_CHANGED -> {
                var payload = OwnerChanged.decode(event.payload());
                if (payload.recoverySignature().length > 0) {
                    usedRecoveryStatements.add(HEX.formatHex(payload.recoverySignature()));
                }
                ownerNodeId = NodeIdentity.deriveNodeId(payload.ownerPublicKey());
                recoveryPublicKey = payload.recoveryPublicKey();
                revision++;
            }
            default -> {
            }
        }
    }

    /**
     * Returns whether the project has been shared.
     *
     * @return whether the project has been shared
     */
    public synchronized boolean shared() {
        return shared;
    }

    /**
     * Returns the owner's computer, or empty before the project is shared.
     *
     * @return the owner's computer, or empty before the project is shared
     */
    public synchronized Optional<String> owner() {
        return Optional.ofNullable(ownerNodeId);
    }

    /**
     * Returns the recovery key's public half, empty when the project has none.
     *
     * @return a copy of the key
     */
    public synchronized byte[] recoveryPublicKey() {
        return recoveryPublicKey.clone();
    }

    /**
     * Returns the number of owner statements applied: the revision the next one is written at.
     *
     * @return the revision
     */
    public synchronized long revision() {
        return revision;
    }

    /**
     * Returns who may answer a join besides the owner.
     *
     * @return the join policy
     */
    public synchronized JoinPolicy policy() {
        return policy;
    }

    /**
     * Returns the current members, the owner first.
     *
     * @return an unmodifiable copy, in admission order
     */
    public synchronized Set<String> members() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(members));
    }

    /**
     * Returns the current members read together with whether the project is shared, so a caller never pairs one state's
     * flag with another state's members.
     *
     * @return an unmodifiable copy of the members, the owner first; empty before the project is shared
     */
    public synchronized Optional<Set<String>> sharedMembers() {
        return shared ? Optional.of(members()) : Optional.empty();
    }

    /**
     * Whether a computer belongs to the shared project now; in a project that is not shared, none does.
     *
     * @param node the computer
     * @return whether it is a member
     */
    public synchronized boolean isMember(String node) {
        return shared && members.contains(node);
    }

    /**
     * Whether a computer's log is copied: it belongs to the project, or it did and was removed, so that every copy of
     * its log stays complete.
     *
     * @param node the computer
     * @return whether its log is copied
     */
    public synchronized boolean logCopied(String node) {
        return !shared || everMembers.contains(node);
    }

    /**
     * The head of a removed computer's log its removal names.
     *
     * @param node the computer
     * @return the head, or empty for a computer not removed
     */
    public synchronized OptionalLong removedHead(String node) {
        var head = removedHeads.get(node);
        return head == null ? OptionalLong.empty() : OptionalLong.of(head);
    }

    /**
     * Returns the join requests, oldest first.
     *
     * @return the join requests
     */
    public synchronized List<JoinRequest> requests() {
        return List.copyOf(requests.values());
    }

    /**
     * Returns the join requests no one has answered yet, oldest first.
     *
     * @return the open join requests
     */
    public synchronized List<JoinRequest> openRequests() {
        return requests.values().stream().filter(request -> request.accepted().isEmpty()).toList();
    }

    /**
     * Returns each member's retained invitation, by computer.
     *
     * @return the invitations
     */
    public synchronized Map<String, String> cards() {
        return Map.copyOf(cards);
    }

    // region Judging entries

    /**
     * Judges an answer so that every computer ends the same whatever order the answers arrive in: the owner's answer
     * decides and takes its revision, even over a member's acceptance applied before it; a member's acceptance counts
     * only while no answer is applied, under the policy of the revision it was written at.
     *
     * @param payload         the answer
     * @param signer          the node that wrote it
     * @param writtenAsMember whether the signer belonged when it wrote the entry
     * @param mode            how it is judged
     * @throws IOException with the rule it breaks, or {@link MissingReferenceException} when it waits
     */
    private void validateAnswer(JoinAnswered payload, String signer, boolean writtenAsMember, ApplyMode mode) throws IOException {
        requireShared(mode);
        var request = requests.get(payload.requestId());
        if (request == null) {
            // The request is in the inviting member's log, which may arrive after the answer
            throw missing(mode, REQUEST_NOT_FOUND);
        }

        if (!request.joinerNodeId().equals(payload.joinerNodeId())) {
            throw new CoordinationException(REQUEST_NOT_FOUND);
        }

        if (payload.revision() > revision) {
            // Written after owner statements this computer has not applied yet
            throw missing(mode, REVISION_STALE);
        }

        if (signer.equals(ownerNodeId)) {
            requireRevision(payload.revision());
            if (request.answeredByOwner()) {
                throw new CoordinationException(ALREADY_ANSWERED);
            }

            return;
        }

        if (request.accepted().isPresent()) {
            throw new CoordinationException(ALREADY_ANSWERED);
        }

        if (policyAt(payload.revision()) != JoinPolicy.ANY_MEMBER || !payload.accepted() || !writtenAsMember) {
            throw new CoordinationException("JOIN_ANSWER_NOT_THE_OWNERS");
        }
    }

    /**
     * Judges an owner change: the new owner must be a member, and the change is either the owner's statement or
     * signed once by the recovery key.
     *
     * @param payload         the change
     * @param signer          the node that wrote it
     * @param writtenAsMember whether the signer belonged when it wrote the entry
     * @param mode            how it is judged
     * @throws IOException with the rule it breaks, or {@link MissingReferenceException} when it waits
     */
    private void validateOwnerChange(OwnerChanged payload, String signer, boolean writtenAsMember, ApplyMode mode) throws IOException {
        requireShared(mode);
        var newOwner = NodeIdentity.deriveNodeId(payload.ownerPublicKey());
        if (!members.contains(newOwner)) {
            throw everMembers.contains(newOwner) ? new CoordinationException(NEW_OWNER_NOT_A_MEMBER) : missing(mode, NEW_OWNER_NOT_A_MEMBER);
        }

        if (payload.recoverySignature().length == 0) {
            requireOwnerStatement(signer, payload.revision(), mode);
            return;
        }

        // The recovery key speaks for the owner from any member's computer, at the revision it saw or an earlier one,
        // once: a used signature never authorises a later change back.
        requireWrittenAsMember(signer, writtenAsMember, mode);
        if (payload.revision() > revision) {
            throw missing(mode, RECOVERY_INVALID);
        }

        if (recoveryPublicKey.length == 0 || usedRecoveryStatements.contains(HEX.formatHex(payload.recoverySignature()))) {
            throw new CoordinationException(RECOVERY_INVALID);
        }

        try {
            if (!NodeIdentity.verifySignature(recoveryPublicKey, payload.recoveryStatement(projectId), payload.recoverySignature())) {
                throw new CoordinationException(RECOVERY_SIGNATURE_INVALID);
            }
        } catch (GeneralSecurityException malformed) {
            throw new CoordinationException(RECOVERY_SIGNATURE_INVALID, malformed);
        }
    }

    /**
     * What an entry that refers to something this computer has not applied yet meets: on this computer's own append a
     * refusal, on arrival a wait, so the entry applies once what it refers to has arrived, the same on every computer.
     *
     * @param mode how the entry is judged
     * @param code the refusal code
     * @return the exception to throw
     */
    private static CoordinationException missing(ApplyMode mode, String code) {
        return mode.checking() ? new CoordinationException(code) : new MissingReferenceException(code);
    }

    /**
     * Requires the project to be shared.
     *
     * @param mode how the entry is judged
     * @throws CoordinationException {@code PROJECT_NOT_SHARED}, waiting on arrival
     */
    private void requireShared(ApplyMode mode) throws CoordinationException {
        if (!shared) {
            throw missing(mode, "PROJECT_NOT_SHARED");
        }
    }

    /**
     * Requires an entry's writer to have belonged to the project when it wrote it.
     *
     * @param node            the writer
     * @param writtenAsMember whether it belonged
     * @param mode            how the entry is judged
     * @throws CoordinationException {@code NOT_A_MEMBER}, waiting on arrival for a computer never seen admitted
     */
    private void requireWrittenAsMember(String node, boolean writtenAsMember, ApplyMode mode) throws CoordinationException {
        requireShared(mode);
        if (!writtenAsMember) {
            // A computer whose acceptance has not arrived here yet, unless it is one this computer saw removed
            throw everMembers.contains(node) ? new CoordinationException("NOT_A_MEMBER") : missing(mode, "NOT_A_MEMBER");
        }
    }

    /**
     * An owner statement: written by the owner at the revision it holds. One written at a later revision waits for the
     * statements before it, which may include the change that made its writer the owner.
     *
     * @param signer the node that wrote it
     * @param stated the revision it was written at
     * @param mode   how it is judged
     * @throws CoordinationException with the rule it breaks
     */
    private void requireOwnerStatement(String signer, long stated, ApplyMode mode) throws CoordinationException {
        requireShared(mode);
        if (stated > revision) {
            throw missing(mode, REVISION_STALE);
        }

        if (!signer.equals(ownerNodeId)) {
            throw new CoordinationException("NOT_THE_OWNER");
        }

        requireRevision(stated);
    }

    /**
     * Requires a statement to be written at the current revision.
     *
     * @param stated the revision it was written at
     * @throws CoordinationException {@code STATEMENT_REVISION_STALE} otherwise
     */
    private void requireRevision(long stated) throws CoordinationException {
        if (stated != revision) {
            throw new CoordinationException(REVISION_STALE);
        }
    }

    /**
     * Requires a key to derive to a node.
     *
     * @param key  the X.509-encoded public key
     * @param node the node it must belong to
     * @param code the refusal otherwise
     * @throws CoordinationException with {@code code} when the key is another node's
     */
    private static void requireKeyOf(byte[] key, String node, String code) throws CoordinationException {
        if (!NodeIdentity.deriveNodeId(key).equals(node)) {
            throw new CoordinationException(code);
        }
    }

    // region Applying entries

    /**
     * Applies a judged answer: the owner's decides, a member's acceptance admits while no answer is applied.
     *
     * @param payload the answer
     * @param signer  the node that wrote it
     */
    private void applyAnswer(JoinAnswered payload, String signer) {
        var request = requests.get(payload.requestId());
        if (request == null) {
            return;
        }

        if (signer.equals(ownerNodeId)) {
            revision++;
            var wasAccepted = request.accepted().orElse(false);
            requests.put(request.requestId(), new JoinRequest(request.requestId(), request.joinerNodeId(), request.inviterNodeId(),
                    Optional.of(payload.accepted()), true));
            if (payload.accepted()) {
                admit(request.joinerNodeId());
            } else if (wasAccepted) {
                // The owner's decline decides over a member's acceptance that arrived first; the joiner's log stays copied.
                members.remove(request.joinerNodeId());
                cards.remove(request.joinerNodeId());
            }
            return;
        }

        if (request.accepted().isEmpty() && payload.accepted()) {
            requests.put(request.requestId(), new JoinRequest(request.requestId(), request.joinerNodeId(), request.inviterNodeId(),
                    Optional.of(true), false));
            admit(request.joinerNodeId());
        }
    }

    /**
     * Makes a computer a member.
     *
     * @param node the computer
     */
    private void admit(String node) {
        members.add(node);
        everMembers.add(node);
        removedHeads.remove(node);
    }

    /**
     * Returns the join policy in force at a revision.
     *
     * @param statementRevision the revision
     * @return the last policy set at or before it, or {@code OWNER_ONLY} when none was
     */
    private JoinPolicy policyAt(long statementRevision) {
        var set = policies.floorEntry(statementRevision);
        return set == null ? JoinPolicy.OWNER_ONLY : set.getValue();
    }
}
