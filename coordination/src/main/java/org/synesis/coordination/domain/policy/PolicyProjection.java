package org.synesis.coordination.domain.policy;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import org.synesis.coordination.domain.membership.MembershipProjection;
import org.synesis.coordination.domain.policy.PolicyEntries.PolicyName;
import org.synesis.coordination.domain.policy.PolicyEntries.ProjectPolicySet;
import org.synesis.coordination.domain.prediction.ApplyMode;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.exception.MissingReferenceException;
import org.synesis.link.identity.NodeIdentity;

/**
 * The owner's decisions about how the project is gated, read from {@code PROJECT_POLICY_SET} entries (ADR-0104,
 * Part A). Gates ask this projection and never a file an agent could write.
 *
 * <p>Two signatures stand behind every decision. The entry is signed by the writer's node key, like every entry, and
 * {@link MembershipProjection} judges it as an owner statement: the same revision counter as the membership
 * statements, so policy and membership have one order, and in a shared project only the owner's computer counts. The
 * payload is signed again by the operator key the baseline registered, which sits behind a passphrase and is used
 * only by commands a person runs, so reading the node key forges nothing. The baseline is the first entry: it names
 * the operator key and is signed by it. A computer that has not applied a baseline has no policy.</p>
 *
 * <p>The rules are checked on this computer's own append and on arrival alike; an arriving entry that breaks one
 * counts for nothing. An entry that needs a baseline not applied yet waits for it, so every computer ends with the
 * same policy whatever the order.</p>
 */
public final class PolicyProjection {

    // region Constants

    /**
     * Refusal of a decision whose operator signature does not verify.
     */
    private static final String SIGNATURE_INVALID = "POLICY_SIGNATURE_INVALID";

    /**
     * Refusal of a decision that comes before the baseline.
     */
    private static final String BASELINE_REQUIRED = "POLICY_BASELINE_REQUIRED";

    // region Fields

    /**
     * The project the operator signatures name.
     */
    private final UUID projectId;

    /**
     * The membership projection that judges the owner statement and its revision.
     */
    private final MembershipProjection membership;

    /**
     * The registered operator key's public half, X.509 encoded; null before the baseline.
     */
    private byte[] operatorKey;

    /**
     * The node that wrote the baseline; null before it.
     */
    private String baselineSigner;

    /**
     * The validation command as JSON text, empty for none.
     */
    private String validation = "";

    /**
     * Whether the validation command also runs in each lane alone.
     */
    private boolean alsoInLane;

    /**
     * Whether every work group needs an independent review.
     */
    private boolean reviewMandatory;

    /**
     * Whether agents' commands may run on a computer with no sandbox.
     */
    private boolean unsandboxedAllowed;

    /**
     * The extra sandbox folders, one {@code ro:} or {@code rw:} line each.
     */
    private String sandboxPaths = "";

    /**
     * How many decisions are applied, the baseline included.
     */
    private long statements;

    // region Constructors

    /**
     * Creates an empty projection.
     *
     * @param projectId  the project the operator signatures name
     * @param membership the membership projection that judges the owner statement and its revision
     */
    public PolicyProjection(UUID projectId, MembershipProjection membership) {
        this.projectId = projectId;
        this.membership = membership;
    }

    // region Public methods

    /**
     * Checks an entry against the policy rules without changing anything.
     *
     * @param event the entry
     * @param mode  how it is judged; a replay is not judged again
     * @throws IOException with the rule it breaks
     */
    public synchronized void validate(PredictionEvent event, ApplyMode mode) throws IOException {
        if (mode == ApplyMode.REPLAY) {
            return;
        }

        switch (event.type()) {
            case PROJECT_SHARED -> {
                // The computer that holds the baseline becomes the owner and nothing is re-keyed: sharing from another
                // node would leave decisions signed by a node key that is no longer the owner's.
                if (baselineSigner != null && !baselineSigner.equals(event.actorNodeId())) {
                    throw new CoordinationException("OWNER_NOT_THE_POLICY_BASELINE_SIGNER");
                }
            }
            case PROJECT_POLICY_SET -> validateDecision(ProjectPolicySet.decode(event.payload()), event.actorNodeId(), mode);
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
        if (event.type() != PredictionEventType.PROJECT_POLICY_SET) {
            return;
        }

        var decision = ProjectPolicySet.decode(event.payload());
        statements++;
        switch (decision.name()) {
            case OPERATOR_KEY -> {
                operatorKey = Base64.getDecoder().decode(decision.value());
                if (baselineSigner == null) {
                    baselineSigner = event.actorNodeId();
                }
            }
            case VALIDATION -> validation = decision.value();
            case VALIDATION_ALSO_IN_LANE -> alsoInLane = Boolean.parseBoolean(decision.value());
            case REVIEW -> reviewMandatory = decision.value().equals("MANDATORY");
            case SANDBOX_UNSANDBOXED -> unsandboxedAllowed = decision.value().equals("ALLOW");
            case SANDBOX_PATHS -> sandboxPaths = decision.value();
        }
    }

    /**
     * Whether the owner's baseline entry has been applied. Without it this computer has no policy.
     *
     * @return whether a baseline is applied
     */
    public synchronized boolean baselineApplied() {
        return operatorKey != null;
    }

    /**
     * Returns the registered operator key's public half, X.509 encoded.
     *
     * @return the key, or empty before the baseline
     */
    public synchronized Optional<byte[]> operatorKey() {
        return Optional.ofNullable(operatorKey).map(byte[]::clone);
    }

    /**
     * Returns the computer that wrote the baseline, which is the owner.
     *
     * @return the node, or empty before the baseline
     */
    public synchronized Optional<String> baselineSigner() {
        return Optional.ofNullable(baselineSigner);
    }

    /**
     * Returns the validation command as the JSON text it was decided in.
     *
     * @return the text, empty when the project declares none
     */
    public synchronized String validation() {
        return validation;
    }

    /**
     * Returns whether the validation command also runs in each lane alone.
     *
     * @return whether it does
     */
    public synchronized boolean validationAlsoInLane() {
        return alsoInLane;
    }

    /**
     * Returns whether every work group needs an independent review.
     *
     * @return whether review is mandatory
     */
    public synchronized boolean reviewMandatory() {
        return reviewMandatory;
    }

    /**
     * Returns whether agents' commands may run on a computer with no sandbox.
     *
     * @return whether the owner allowed it; the default is no
     */
    public synchronized boolean unsandboxedAllowed() {
        return unsandboxedAllowed;
    }

    /**
     * Returns the extra sandbox folders the owner declared, one {@code ro:} or {@code rw:} line each.
     *
     * @return the lines, empty when none
     */
    public synchronized String sandboxPaths() {
        return sandboxPaths;
    }

    /**
     * Returns how many decisions are applied, the baseline included.
     *
     * @return the number of applied decisions
     */
    public synchronized long statements() {
        return statements;
    }

    // region Private helpers

    /**
     * Judges one decision: in a project on one computer only the baseline's writer decides, the first decision
     * must be the baseline signed by the key it names, and every later one must be signed by the registered key.
     *
     * @param decision the decision
     * @param signer   the node that wrote the entry
     * @param mode     how it is judged
     * @throws IOException with the rule it breaks, or {@link MissingReferenceException} for an arriving decision
     *                     whose baseline has not arrived
     */
    private void validateDecision(ProjectPolicySet decision, String signer, ApplyMode mode) throws IOException {
        if (!membership.shared() && baselineSigner != null && !baselineSigner.equals(signer)) {
            throw new CoordinationException("NOT_THE_OWNER");
        }

        var statement = decision.statement(projectId);
        if (operatorKey == null) {
            if (decision.name() != PolicyName.OPERATOR_KEY) {
                // The baseline is in the owner's log before any decision, so on arrival it comes first
                throw mode.checking() ? new CoordinationException(BASELINE_REQUIRED) : new MissingReferenceException(BASELINE_REQUIRED);
            }

            requireSignature(Base64.getDecoder().decode(decision.value()), statement, decision, SIGNATURE_INVALID);
            return;
        }

        requireSignature(operatorKey, statement, decision, decision.name() == PolicyName.OPERATOR_KEY ? "POLICY_BASELINE_EXISTS" : SIGNATURE_INVALID);
    }

    /**
     * Requires the operator signature of a decision to verify under a key.
     *
     * @param key       the operator key's public half
     * @param statement the signed statement
     * @param decision  the decision carrying the signature
     * @param code      the refusal when it does not verify
     * @throws CoordinationException with {@code code} when the signature or key is invalid
     */
    private static void requireSignature(byte[] key, byte[] statement, ProjectPolicySet decision, String code) throws CoordinationException {
        try {
            if (!NodeIdentity.verifySignature(key, statement, decision.operatorSignature())) {
                throw new CoordinationException(code);
            }
        } catch (GeneralSecurityException | RuntimeException malformed) {
            throw new CoordinationException(code, malformed);
        }
    }
}
