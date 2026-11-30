package org.synesis.projectrecord.domain;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.projectrecord.guardrail.ScopeMatcher;

/**
 * Immutable domain view of an explicit typed project constraint: a signed rule that blocks or warns about edits to the
 * paths its scopes match.
 *
 * <p>Only records typed as {@code PROJECT_CONSTRAINT} become constraints. An ordinary decision never does, whatever
 * its title says, so a constraint cannot be forged by wording.</p>
 *
 * @since 1.0
 */
@SuppressWarnings("ClassCanBeRecord")
public final class ProjectConstraint {

    // region Constants

    /**
     * Evidence kind recorded on every constraint this class creates.
     */
    private static final String EVIDENCE_KIND = "constraint";

    /**
     * Prefix of the evidence reference, followed by the normalized scope.
     */
    private static final String SCOPE_REFERENCE_PREFIX = "scope=";

    // endregion

    // region Fields

    /**
     * Identity of the record the constraint was read from.
     */
    private final UUID recordId;

    /**
     * Short constraint title.
     */
    private final String title;

    /**
     * Why the constraint exists.
     */
    private final String rationale;

    /**
     * Lifecycle status; only ACTIVE constraints apply.
     */
    private final ConstraintStatus status;

    /**
     * What happens when the constraint applies.
     */
    private final Effect effect;

    /**
     * Path scopes the constraint protects.
     */
    private final List<String> scopes;

    /**
     * Record IDs of the constraints this one replaces.
     */
    private final List<UUID> supersedes;

    // endregion

    // region Constructors

    /**
     * Constructs a typed project constraint domain model.
     *
     * @param recordId   record ID
     * @param title      constraint title
     * @param rationale  constraint rationale
     * @param status     lifecycle status
     * @param effect     enforcement effect
     * @param scopes     target scopes
     * @param supersedes superseded constraint IDs
     * @throws NullPointerException     if an argument is null
     * @throws IllegalArgumentException if the constraint supersedes itself
     */
    public ProjectConstraint(UUID recordId, String title, String rationale, ConstraintStatus status, Effect effect, List<String> scopes, List<UUID> supersedes) {
        this.recordId = Objects.requireNonNull(recordId, "record ID");
        this.title = Objects.requireNonNull(title, "title");
        this.rationale = Objects.requireNonNull(rationale, "rationale");
        this.status = Objects.requireNonNull(status, "status");
        this.effect = Objects.requireNonNull(effect, "effect");
        this.scopes = List.copyOf(Objects.requireNonNull(scopes, "scopes"));
        this.supersedes = List.copyOf(Objects.requireNonNull(supersedes, "supersedes"));
        if (supersedes.contains(recordId)) {
            throw new IllegalArgumentException("self-supersession is forbidden: " + recordId);
        }
    }

    // endregion

    // region Public methods

    /**
     * Extracts a {@link ProjectConstraint} from a verified {@link DecisionRecord}.
     *
     * @param record target decision record
     * @return extracted constraint, or null if the record is not a project constraint
     */
    public static ProjectConstraint fromRecord(DecisionRecord record) {
        Objects.requireNonNull(record, "record");
        if (record.recordType() != DecisionRecord.RecordType.PROJECT_CONSTRAINT) {
            return null;
        }

        // A constraint record always carries a payload; the record constructor enforces it
        var payload = record.constraintPayload();
        return new ProjectConstraint(record.recordId(), record.title(), record.rationale(), payload.status(), payload.effect(), payload.scopes(), payload.supersedes());
    }

    /**
     * Creates a new signed revision-one {@link DecisionRecord} holding an active typed project constraint.
     *
     * @param projectId namespace project ID
     * @param recordId  record identity
     * @param ownerNode owner node identity
     * @param effect    constraint effect (BLOCK vs WARN)
     * @param scope     primary scope pattern
     * @param title     constraint title
     * @param rationale constraint rationale
     * @param signer    identity whose key signs the record
     * @return signed DecisionRecord containing typed constraint payload
     * @throws GeneralSecurityException if signing fails
     * @throws IllegalArgumentException if the scope is invalid or the signer is not the owner
     */
    public static DecisionRecord createTypedRecord(UUID projectId, UUID recordId, String ownerNode, Effect effect, String scope, String title, String rationale, NodeIdentity signer)
            throws GeneralSecurityException {
        Objects.requireNonNull(scope, "scope");
        var normalizedScope = ScopeMatcher.normalizePath(scope);
        var payload = new DecisionRecord.ConstraintPayload(effect, ConstraintStatus.ACTIVE, List.of(normalizedScope), List.of());
        var reference = SCOPE_REFERENCE_PREFIX + normalizedScope;
        var evidence = new DecisionEvidence(EVIDENCE_KIND, reference, DecisionRecord.sha256(reference.getBytes(StandardCharsets.UTF_8)));
        var now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        return DecisionRecord.createConstraint(projectId, recordId, 1, null, ownerNode, ownerNode, DecisionStatus.ACCEPTED, now, now, title, rationale, List.of(evidence), payload, signer);
    }

    /**
     * Filters a list of active constraints to exclude any constraint that is explicitly superseded by another
     * constraint in the list via its {@link #supersedes()} record IDs.
     *
     * @param constraints active constraints list, or null for none
     * @return effective active constraints excluding superseded ones
     */
    public static List<ProjectConstraint> filterEffectiveActive(List<ProjectConstraint> constraints) {
        if (constraints == null) {
            return List.of();
        }

        var supersededIds = new HashSet<UUID>();
        constraints.forEach(constraint -> supersededIds.addAll(constraint.supersedes()));
        return constraints.stream().filter(constraint -> !supersededIds.contains(constraint.recordId())).toList();
    }

    /**
     * Returns the constraint record ID.
     *
     * @return record ID
     */
    public UUID recordId() {
        return recordId;
    }

    /**
     * Returns the constraint title.
     *
     * @return title
     */
    public String title() {
        return title;
    }

    /**
     * Returns the constraint rationale.
     *
     * @return rationale
     */
    public String rationale() {
        return rationale;
    }

    /**
     * Returns the constraint lifecycle status.
     *
     * @return status
     */
    public ConstraintStatus status() {
        return status;
    }

    /**
     * Returns the constraint enforcement effect.
     *
     * @return effect
     */
    public Effect effect() {
        return effect;
    }

    /**
     * Returns the list of target scopes.
     *
     * @return scopes
     */
    public List<String> scopes() {
        return scopes;
    }

    /**
     * Returns the list of superseded constraint record IDs.
     *
     * @return supersedes
     */
    List<UUID> supersedes() {
        return supersedes;
    }

    /**
     * Evaluates whether this active constraint applies to a normalized target path using {@link ScopeMatcher}.
     *
     * @param targetPath repository-relative file path
     * @return true if the constraint is active and the path matches any configured scope
     * @throws IllegalArgumentException if the path is absolute or traverses upwards
     */
    public boolean appliesTo(String targetPath) {
        return status == ConstraintStatus.ACTIVE && scopes.stream().anyMatch(scope -> ScopeMatcher.matches(scope, targetPath));
    }

    // endregion

    // region Types

    /**
     * Constraint enforcement effect. The ordinal is the wire value, so constants may only be appended.
     */
    public enum Effect {
        /**
         * Hard block: prevents protected operation and forces re-planning.
         */
        BLOCK,
        /**
         * Soft warning: allows operation but emits a diagnostic warning.
         */
        WARN
    }

    /**
     * Constraint lifecycle status. The ordinal is the wire value, so constants may only be appended.
     */
    public enum ConstraintStatus {
        /**
         * Active constraint enforced against actions.
         */
        ACTIVE,
        /**
         * Inactive constraint ignored during action checks.
         */
        INACTIVE,
        /**
         * Superseded constraint replaced by a newer record.
         */
        SUPERSEDED
    }

    // endregion
}
