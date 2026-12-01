package org.synesis.coordination.persistence;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.application.PolicyService;
import org.synesis.coordination.application.PolicyService.Decision;
import org.synesis.coordination.domain.membership.MembershipEntries.JoinAnswered;
import org.synesis.coordination.domain.membership.MembershipEntries.JoinRequested;
import org.synesis.coordination.domain.membership.MembershipEntries.ProjectShared;
import org.synesis.coordination.domain.policy.PolicyEntries.PolicyName;
import org.synesis.coordination.domain.policy.PolicyEntries.ProjectPolicySet;
import org.synesis.coordination.domain.policy.PolicyProjection;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.link.identity.NodeIdentity;

/**
 * The owner's signed decisions through real stores (ADR-0104, Part A): who may write one, what the operator key adds,
 * and what a replay, a forgery or another computer's copy changes.
 */
final class PolicyStoreTest {

    // region Constants

    /**
     * The review policy value that makes review mandatory.
     */
    private static final String MANDATORY = "MANDATORY";

    /**
     * The refusal message for a decision that the operator key did not sign.
     */
    private static final String SIGNATURE_INVALID = "POLICY_SIGNATURE_INVALID";

    /**
     * A validation command policy value.
     */
    private static final String COMMAND = "{\"argv\":[\"git\",\"status\"],\"workingDirectory\":\".\",\"timeoutSeconds\":120}";

    // endregion

    // region Fields

    /**
     * Project ID shared by every store.
     */
    private final UUID project = UUID.randomUUID();

    /**
     * Folder that holds the stores of the test.
     */
    private Path temp;

    /**
     * The node of the owner computer.
     */
    private NodeIdentity a;

    /**
     * The node of another computer.
     */
    private NodeIdentity b;

    /**
     * The operator key identity that signs decisions.
     */
    private NodeIdentity operator;

    // endregion

    // region Setup

    /**
     * Creates the folder and the three identities.
     */
    @BeforeEach
    void setUp(@TempDir Path directory) throws Exception {
        temp = directory;
        a = NodeIdentity.generate();
        b = NodeIdentity.generate();
        operator = NodeIdentity.generate();
    }

    // endregion

    // region Tests

    /**
     * The baseline registers the operator key and the decisions after it set the policy, which the log alone gives back
     * after a reopen.
     */
    @Test
    void theBaselineRegistersTheOperatorKeyAndTheDecisionsThatFollowSetThePolicy() throws Exception {
        PredictionEventStore store = store("a");
        PolicyProjection policy = store.policyProjection();
        assertFalse(policy.baselineApplied(), "a project with no baseline has no policy");

        PolicyService.Written written = decide(store, a, operator, List.of(
                new Decision(PolicyName.VALIDATION, COMMAND),
                new Decision(PolicyName.VALIDATION_ALSO_IN_LANE, "true"),
                new Decision(PolicyName.REVIEW, MANDATORY)));

        assertEquals(4, written.written(), "the baseline and three decisions");
        assertEquals(4, written.revision());
        assertTrue(policy.baselineApplied());
        assertArrayEquals(operator.publicKeyEncoded(), policy.operatorKey().orElseThrow());
        assertEquals(a.nodeId(), policy.baselineSigner().orElseThrow());
        assertEquals(COMMAND, policy.validation());
        assertTrue(policy.validationAlsoInLane());
        assertTrue(policy.reviewMandatory());
        assertFalse(policy.unsandboxedAllowed(), "the sandbox allowance defaults to no");
        assertEquals(4, policy.statements());

        PredictionEventStore reopened = store("a");
        assertEquals(COMMAND, reopened.policyProjection().validation(), "the log alone gives the policy back");
    }

    /**
     * Deciding what is already in force writes nothing while a new decision is written.
     */
    @Test
    void decidingWhatIsAlreadyInForceWritesNothing() throws Exception {
        PredictionEventStore store = store("a");
        decide(store, a, operator, List.of(new Decision(PolicyName.VALIDATION, COMMAND)));

        PolicyService.Written again = decide(store, a, operator, List.of(new Decision(PolicyName.VALIDATION, COMMAND),
                new Decision(PolicyName.REVIEW, "NONE")));

        assertEquals(0, again.written());
        assertEquals(2, again.revision());
        assertEquals(2, store.policyProjection().statements());
    }

    /**
     * A decision before any baseline is refused as needing a baseline.
     */
    @Test
    void aDecisionWithNoBaselineBeforeItIsRefused() throws Exception {
        PredictionEventStore store = store("a");

        assertEquals("POLICY_BASELINE_REQUIRED", refusal(store, a, decision(operator, 0, PolicyName.VALIDATION, COMMAND)));
        assertFalse(store.policyProjection().baselineApplied());
    }

    /**
     * A decision signed by a key other than the registered operator key is refused and changes nothing.
     */
    @Test
    void aDecisionSignedByAnotherKeyThanTheRegisteredOperatorKeyCountsForNothing() throws Exception {
        PredictionEventStore store = store("a");
        decide(store, a, operator, List.of());
        var thief = NodeIdentity.generate();

        // The node key signs the entry, as an agent that read it could; the payload still lacks the operator key.
        assertEquals(SIGNATURE_INVALID, refusal(store, a, decision(thief, 1, PolicyName.VALIDATION, "")));
        assertEquals(SIGNATURE_INVALID, refusal(store, a, decision(a, 1, PolicyName.REVIEW, "NONE")));
        assertEquals("", store.policyProjection().validation());
        assertEquals(1, store.policyProjection().statements());
    }

    /**
     * A second baseline is refused unless the current operator key signs the new key.
     */
    @Test
    void aSecondBaselineCannotReplaceTheRegisteredKeyUnlessTheCurrentKeySignsIt() throws Exception {
        PredictionEventStore store = store("a");
        decide(store, a, operator, List.of());
        var next = NodeIdentity.generate();

        assertEquals("POLICY_BASELINE_EXISTS", refusal(store, a, decision(next, 1, PolicyName.OPERATOR_KEY, key(next))));
        assertArrayEquals(operator.publicKeyEncoded(), store.policyProjection().operatorKey().orElseThrow());

        put(store, a, PredictionEventType.PROJECT_POLICY_SET, decision(operator, 1, PolicyName.OPERATOR_KEY, key(next)));
        assertArrayEquals(next.publicKeyEncoded(), store.policyProjection().operatorKey().orElseThrow());
    }

    /**
     * A replayed or reordered decision is refused as stale.
     */
    @Test
    void aReplayedOrReorderedStatementIsStale() throws Exception {
        PredictionEventStore store = store("a");
        decide(store, a, operator, List.of(new Decision(PolicyName.REVIEW, MANDATORY)));
        byte[] replayed = decision(operator, 1, PolicyName.REVIEW, MANDATORY);

        assertEquals("STATEMENT_REVISION_STALE", refusal(store, a, replayed));
        assertEquals("STATEMENT_REVISION_STALE", refusal(store, a, decision(operator, 5, PolicyName.REVIEW, "NONE")));
        assertTrue(store.policyProjection().reviewMandatory());
    }

    /**
     * A signature moved to another value or another project is refused as invalid.
     */
    @Test
    void aStatementCannotBeMovedToAnotherProjectOrAnotherValue() throws Exception {
        PredictionEventStore store = store("a");
        decide(store, a, operator, List.of());
        byte[] signedForNone = new ProjectPolicySet(1, PolicyName.REVIEW, "NONE",
                operator.sign(ProjectPolicySet.statement(project, 1, PolicyName.REVIEW, "NONE"))).encode();
        // The same signature carried over a different value is no signature at all.
        byte[] swapped = new ProjectPolicySet(1, PolicyName.REVIEW, MANDATORY, ProjectPolicySet.decode(signedForNone).operatorSignature()).encode();
        byte[] otherProject = new ProjectPolicySet(1, PolicyName.REVIEW, MANDATORY,
                operator.sign(ProjectPolicySet.statement(UUID.randomUUID(), 1, PolicyName.REVIEW, MANDATORY))).encode();

        assertEquals(SIGNATURE_INVALID, refusal(store, a, swapped));
        assertEquals(SIGNATURE_INVALID, refusal(store, a, otherProject));
        assertFalse(store.policyProjection().reviewMandatory());
    }

    /**
     * A node that did not sign the baseline cannot decide for an unshared project.
     */
    @Test
    void aNodeThatIsNotTheBaselineSignerCannotDecideForAnUnsharedProject() throws Exception {
        PredictionEventStore store = store("a");
        decide(store, a, operator, List.of());

        assertEquals("NOT_THE_OWNER", refusal(store, b, decision(operator, 1, PolicyName.REVIEW, MANDATORY)));
    }

    /**
     * A decision with an unknown name is refused.
     */
    @Test
    void anUnknownDecisionNameIsRefusedAndNothingIsApplied() throws Exception {
        PredictionEventStore store = store("a");
        decide(store, a, operator, List.of());
        byte[] unknown = org.synesis.coordination.domain.identity.WireFormat.encode(0x53505331, out -> {
            out.writeLong(1);
            out.writeInt(5);
            out.write("gates".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.writeInt(0);
            out.writeInt(64);
            out.write(new byte[64]);
        });

        assertEquals("POLICY_NAME_UNKNOWN", refusal(store, a, unknown));
    }

    /**
     * Sharing from a node other than the baseline signer is refused, and the baseline signer becomes the owner.
     */
    @Test
    void sharingFromAnotherNodeThanTheBaselineSignerIsRefused() throws Exception {
        PredictionEventStore store = store("a");
        decide(store, a, operator, List.of());

        IOException refused = assertThrows(IOException.class,
                () -> put(store, b, PredictionEventType.PROJECT_SHARED, new ProjectShared(b.publicKeyEncoded(), new byte[0]).encode()));

        assertEquals("OWNER_NOT_THE_POLICY_BASELINE_SIGNER", refused.getMessage());
        put(store, a, PredictionEventType.PROJECT_SHARED, new ProjectShared(a.publicKeyEncoded(), new byte[0]).encode());
        assertEquals(a.nodeId(), store.membershipProjection().owner().orElseThrow(), "the baseline signer becomes the owner and nothing is re-keyed");
    }

    /**
     * In a shared project a member computer cannot decide even when it holds the operator key.
     */
    @Test
    void inASharedProjectOnlyTheOwnersComputerDecidesEvenWithTheOperatorKey() throws Exception {
        PredictionEventStore storeA = store("a");
        PredictionEventStore storeB = store("b");
        decide(storeA, a, operator, List.of(new Decision(PolicyName.VALIDATION, COMMAND)));
        put(storeA, a, PredictionEventType.PROJECT_SHARED, new ProjectShared(a.publicKeyEncoded(), new byte[0]).encode());
        var request = UUID.randomUUID();
        put(storeA, a, PredictionEventType.JOIN_REQUESTED, new JoinRequested(request, b.nodeId()).encode());
        long revision = storeA.membershipProjection().revision();
        put(storeA, a, PredictionEventType.JOIN_ANSWERED, new JoinAnswered(request, b.nodeId(), true, revision).encode());
        pull(storeA, storeB, a.nodeId());

        // B holds the operator key too (the worst case: it was copied) and still counts for nothing.
        long now = storeB.membershipProjection().revision();
        assertEquals("NOT_THE_OWNER", refusal(storeB, b, decision(operator, now, PolicyName.VALIDATION, "")));
        assertThrows(IOException.class, () -> decide(storeB, b, operator, List.of(new Decision(PolicyName.REVIEW, MANDATORY))));
        assertEquals(COMMAND, storeB.policyProjection().validation());
    }

    /**
     * A member applies the owner decisions from the owner log and ends with the same policy and membership.
     */
    @Test
    void aMemberAppliesTheOwnersDecisionsFromTheOwnersLogAndEndsWithTheSamePolicy() throws Exception {
        PredictionEventStore storeA = store("a");
        PredictionEventStore storeB = store("b");
        decide(storeA, a, operator, List.of(new Decision(PolicyName.VALIDATION, COMMAND)));
        put(storeA, a, PredictionEventType.PROJECT_SHARED, new ProjectShared(a.publicKeyEncoded(), new byte[0]).encode());
        var request = UUID.randomUUID();
        put(storeA, a, PredictionEventType.JOIN_REQUESTED, new JoinRequested(request, b.nodeId()).encode());
        put(storeA, a, PredictionEventType.JOIN_ANSWERED, new JoinAnswered(request, b.nodeId(), true, storeA.membershipProjection().revision()).encode());
        assertFalse(storeB.policyProjection().baselineApplied(), "a member that has received nothing has no policy");

        pull(storeA, storeB, a.nodeId());
        assertEquals(COMMAND, storeB.policyProjection().validation());

        decide(storeA, a, operator, List.of(new Decision(PolicyName.REVIEW, MANDATORY), new Decision(PolicyName.VALIDATION, "")));
        pull(storeA, storeB, a.nodeId());

        for (PredictionEventStore store : List.of(storeA, storeB, store("b"))) {
            assertEquals("", store.policyProjection().validation());
            assertTrue(store.policyProjection().reviewMandatory());
            assertEquals(storeA.membershipProjection().revision(), store.membershipProjection().revision());
            assertArrayEquals(operator.publicKeyEncoded(), store.policyProjection().operatorKey().orElseThrow());
        }
    }

    /**
     * A baseline forged in another computer log is copied but applied to nothing.
     */
    @Test
    void aForgedEntryInAnotherComputersLogCountsForNothingWhereverItArrives() throws Exception {
        PredictionEventStore storeA = store("a");
        PredictionEventStore storeB = store("b");
        decide(storeA, a, operator, List.of(new Decision(PolicyName.VALIDATION, COMMAND)));
        put(storeA, a, PredictionEventType.PROJECT_SHARED, new ProjectShared(a.publicKeyEncoded(), new byte[0]).encode());
        // B's own log, written before it joined anything, holds a baseline of its own with its own operator key.
        var forged = NodeIdentity.generate();
        decide(storeB, b, forged, List.of(new Decision(PolicyName.VALIDATION, "")));

        pull(storeB, storeA, b.nodeId());

        assertEquals(COMMAND, storeA.policyProjection().validation(), "B is no owner here: its entries are copied and applied to nothing");
        assertArrayEquals(operator.publicKeyEncoded(), storeA.policyProjection().operatorKey().orElseThrow());
    }

    // endregion

    // region Helpers

    /**
     * Opens the store in a named subfolder.
     */
    private PredictionEventStore store(String name) throws Exception {
        return new PredictionEventStore(temp.resolve(name), project);
    }

    /**
     * Appends an event signed by a node.
     */
    private static void put(PredictionEventStore store, NodeIdentity who, PredictionEventType type, byte[] payload) throws Exception {
        store.append(UUID.randomUUID(), type, who.nodeId(), payload, who);
    }

    /**
     * Appends a policy entry that must be refused, checks nothing was written and returns the refusal message.
     */
    private static String refusal(PredictionEventStore store, NodeIdentity who, byte[] payload) throws Exception {
        long before = store.logHeads().get(PredictionEventStore.OWN_LOG);
        IOException failure = assertThrows(IOException.class, () -> put(store, who, PredictionEventType.PROJECT_POLICY_SET, payload));
        assertEquals(before, store.logHeads().get(PredictionEventStore.OWN_LOG), "a refused entry writes nothing");
        return failure.getMessage();
    }

    /**
     * Builds a signed policy decision payload.
     */
    private byte[] decision(NodeIdentity signsWith, long revision, PolicyName name, String value) throws Exception {
        byte[] statement = ProjectPolicySet.statement(project, revision, name, value);
        return new ProjectPolicySet(revision, name, value, signsWith.sign(statement)).encode();
    }

    /**
     * Returns the base64 public key of an identity.
     */
    private static String key(NodeIdentity identity) {
        return Base64.getEncoder().encodeToString(identity.publicKeyEncoded());
    }

    /** Decides through a fresh store, as the service does, then brings the test's long-lived store up to date. */
    private static PolicyService.Written decide(PredictionEventStore store, NodeIdentity who, NodeIdentity operatorKey, List<Decision> decisions) throws Exception {
        PolicyService.Written written = new PolicyService(store, who).decide(operatorKey, decisions);
        store.catchUp();
        return written;
    }

    /**
     * Copies the other writer log entries into a store and returns how many were placed.
     */
    private static int pull(PredictionEventStore from, PredictionEventStore to, String writer) throws Exception {
        List<byte[]> entries = from.entriesAfter(PredictionEventStore.OWN_LOG, to.logHeads().getOrDefault(writer, 0L), 1000, Integer.MAX_VALUE);
        return to.placeCopies(writer, entries);
    }

    // endregion
}
