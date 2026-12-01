package org.synesis.workspace.project;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.synesis.coordination.domain.ownership.OwnershipRegistry;
import org.synesis.projectrecord.domain.DecisionRecord;
import org.synesis.projectrecord.domain.ProjectConfig;
import org.synesis.projectrecord.domain.ProjectConstraint;
import org.synesis.projectrecord.persistence.DecisionStore;
import org.synesis.workspace.infrastructure.json.ProviderJson;

/**
 * Harness-neutral action guardrail evaluator.
 *
 * <p>Evaluates target repository-relative paths against verified project constraints stored within a workspace
 * profile. A profile whose configuration or records cannot be read yields {@link Outcome#INVALID_INPUT}, which every
 * hook turns into a deny, so an unreadable policy never allows an edit. Ownership is only read, never changed.
 *
 * @since 1.0
 */
public final class ActionGuardrail {

    // region Constants

    /**
     * Most constraint heads one evaluation reads. The read is verified and read-only, because it runs on every hook
     * call and must never rewrite the store it checks.
     */
    private static final int MAX_HEADS = 1_000;

    /**
     * The profile's project configuration, which names the project whose records apply.
     */
    private static final String PROJECT_CONFIG = "project.conf";

    /**
     * The profile's decision record store.
     */
    private static final String RECORDS = "records";

    /**
     * The project metadata file beside a profile that has no configuration of its own.
     */
    private static final String PROJECT_METADATA = "project.json";

    /**
     * The prefix of a request description that names the capability to check ownership of.
     */
    private static final String CAPABILITY_PREFIX = "capability=";

    // endregion

    // region Constructors

    /**
     * Prevents instantiation of this static utility.
     */
    private ActionGuardrail() {
    }

    // endregion

    // region Public methods

    /**
     * Evaluates an action check request against the active constraints in a workspace profile.
     *
     * @param profile workspace profile directory path containing project configuration and record store
     * @param request evaluation request containing normalized relative path
     * @return evaluation response containing outcome and matched constraints
     */
    public static Response evaluate(Path profile, Request request) {
        Objects.requireNonNull(request, "request");
        return evaluate(profile, List.of(request), null, null).getFirst();
    }

    /**
     * Evaluates project policy first, then applies semantic ownership without ever mutating the ownership registry.
     *
     * @param profile         workspace profile directory
     * @param request         evaluation request
     * @param ownership       semantic ownership view
     * @param requesterNodeId authenticated requester node
     * @return policy or ownership response
     */
    public static Response evaluate(Path profile, Request request, OwnershipRegistry ownership, String requesterNodeId) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(ownership, "ownership");
        return evaluate(profile, List.of(request), ownership, requesterNodeId).getFirst();
    }

    /**
     * Evaluates several requests against one reading of the profile's constraints, each answered exactly as
     * {@link #evaluate(Path, Request)} or, with an ownership view, {@link #evaluate(Path, Request, OwnershipRegistry, String)}
     * answers it. A patch touches several paths, and the constraint store is verified once for all of them.
     *
     * @param profile         workspace profile directory
     * @param requests        the requests, in order
     * @param ownership       semantic ownership view, or {@code null} to judge project policy only
     * @param requesterNodeId authenticated requester node, used with {@code ownership}
     * @return one response per request, in the same order
     */
    public static List<Response> evaluate(Path profile, List<Request> requests, OwnershipRegistry ownership, String requesterNodeId) {
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(requests, "requests");
        Constraints constraints = null;
        var responses = new ArrayList<Response>(requests.size());
        for (var request : requests) {
            Objects.requireNonNull(request, "request");
            if (request.relativePath() == null || request.relativePath().isBlank()) {
                responses.add(new Response(Outcome.INVALID_INPUT, null, null, "No target relative path specified"));
                continue;
            }

            constraints = constraints == null ? Constraints.read(profile) : constraints;
            var policy = constraints.judge(request.relativePath());
            responses.add(ownership == null ? policy : withOwnership(policy, request, ownership, requesterNodeId));
        }
        return responses;
    }

    // endregion

    // region Decision

    /**
     * Applies semantic ownership to an allowed or warned policy answer.
     *
     * @param policy          the policy answer
     * @param request         the request
     * @param ownership       semantic ownership view
     * @param requesterNodeId authenticated requester node
     * @return the policy answer, or the request for the owner
     */
    private static Response withOwnership(Response policy, Request request, OwnershipRegistry ownership, String requesterNodeId) {
        if (policy.outcome() != Outcome.ALLOWED && policy.outcome() != Outcome.WARNING) {
            return policy;
        }

        var capability = request.description() != null && request.description().startsWith(CAPABILITY_PREFIX) ? request.description().substring(CAPABILITY_PREFIX.length()).trim() : request.toolName();
        var decision = ownership.evaluate(capability, requesterNodeId);
        if (decision.result() == OwnershipRegistry.Result.REQUEST_OWNER) {
            var message = "REQUEST_OWNER capability=" + capability + " ownerNode=" + decision.owner().nodeId() + " ownerSupervisor=" + decision.owner().supervisorId() + " intentVersion="
                    + decision.owner().intentVersion();
            return new Response(Outcome.REQUEST_OWNER, null, policy.warningConstraint(), message);
        }

        return policy;
    }

    // endregion

    // region Constraints

    /**
     * Reads the verified constraint heads of a profile: from the store of the project its configuration names or,
     * without a configuration, of the project named by the metadata file beside the profile.
     *
     * @param profile workspace profile directory
     * @return the heads, or none when the profile names no project
     * @throws Exception when the configuration, metadata or store cannot be read or verified
     */
    private static List<DecisionRecord> heads(Path profile) throws Exception {
        var records = profile.resolve(RECORDS);
        var configPath = profile.resolve(PROJECT_CONFIG);
        if (Files.exists(configPath)) {
            return DecisionStore.readVerifiedHeads(records, ProjectConfig.load(configPath).projectId(), MAX_HEADS);
        }

        var projectJson = profile.getParent() == null ? null : profile.getParent().resolve(PROJECT_METADATA);
        if (!Files.isDirectory(records) || projectJson == null || !Files.exists(projectJson)) {
            return List.of();
        }

        if (ProviderJson.parse(Files.readString(projectJson)) instanceof Map<?, ?> map && map.get("projectId") instanceof String projectId) {
            return DecisionStore.readVerifiedHeads(records, UUID.fromString(projectId), MAX_HEADS);
        }

        return List.of();
    }

    // endregion

    // region Types

    /**
     * Action evaluation outcome classification.
     */
    public enum Outcome {

        /**
         * Operation is allowed with no matching constraints.
         */
        ALLOWED,

        /**
         * Operation matches a WARN constraint.
         */
        WARNING,

        /**
         * Operation matches a BLOCK constraint.
         */
        BLOCKED,

        /**
         * Operation is directed to another node's semantic capability owner.
         */
        REQUEST_OWNER,

        /**
         * Operation is unsupported for guardrail validation.
         */
        UNSUPPORTED,

        /**
         * Input request or path is invalid.
         */
        INVALID_INPUT
    }

    /**
     * Action check evaluation request.
     *
     * @param projectRoot  project workspace root directory
     * @param relativePath normalized repository-relative file path
     * @param toolName     tool/action identifier
     * @param description  optional action description or context
     */
    public record Request(Path projectRoot, String relativePath, String toolName, String description) {

    }

    /**
     * Action check evaluation response.
     *
     * @param outcome            evaluation outcome classification
     * @param blockingConstraint matched BLOCK constraint, if any
     * @param warningConstraint  matched WARN constraint, if any
     * @param message            human readable status explanation or denial reason
     */
    public record Response(Outcome outcome, ProjectConstraint blockingConstraint, ProjectConstraint warningConstraint, String message) {

    }

    /**
     * The effective active constraints of a profile, read and verified once for every path an evaluation judges, or
     * the answer every path gets when the profile cannot be read.
     *
     * @param effective the effective active constraints, empty when the profile could not be read
     * @param failure   the {@link Outcome#INVALID_INPUT} answer for an unreadable profile, or {@code null}
     */
    private record Constraints(List<ProjectConstraint> effective, Response failure) {

        /**
         * Reads the effective active constraints of a profile.
         *
         * @param profile workspace profile directory
         * @return the constraints, or the failure every path is answered with
         */
        static Constraints read(Path profile) {
            List<DecisionRecord> heads;
            try {
                heads = heads(profile);
            } catch (Exception e) {
                return new Constraints(List.of(), new Response(Outcome.INVALID_INPUT, null, null, "Project configuration error: " + e.getMessage()));
            }

            var activeConstraints = new ArrayList<ProjectConstraint>();
            for (var head : heads) {
                var constraint = ProjectConstraint.fromRecord(head);
                if (constraint != null && constraint.status() == ProjectConstraint.ConstraintStatus.ACTIVE) {
                    activeConstraints.add(constraint);
                }
            }
            return new Constraints(ProjectConstraint.filterEffectiveActive(activeConstraints), null);
        }

        /**
         * Judges one path: the first blocking constraint that applies refuses it, else the first warning warns.
         *
         * @param relativePath the non-blank target path
         * @return the policy answer
         */
        Response judge(String relativePath) {
            if (failure != null) {
                return failure;
            }

            ProjectConstraint blockingConstraint = null;
            ProjectConstraint warningConstraint = null;
            for (var constraint : effective) {
                try {
                    if (!constraint.appliesTo(relativePath)) {
                        continue;
                    }
                } catch (IllegalArgumentException e) {
                    return new Response(Outcome.INVALID_INPUT, null, null, "Invalid scope path format: " + e.getMessage());
                }

                if (constraint.effect() == ProjectConstraint.Effect.BLOCK) {
                    blockingConstraint = constraint;
                    break;
                }

                if (constraint.effect() == ProjectConstraint.Effect.WARN && warningConstraint == null) {
                    warningConstraint = constraint;
                }
            }

            if (blockingConstraint != null) {
                var denialReason = "Synesis blocked this edit.\n\n" + "Constraint: " + blockingConstraint.title() + "\n" + "Effect: BLOCK\n" + "Scope: " + String.join(", ", blockingConstraint.scopes()) + "\n" + "Reason: "
                        + blockingConstraint.rationale() + "\n\n" + "Re-plan without modifying the protected scope.";
                return new Response(Outcome.BLOCKED, blockingConstraint, warningConstraint, denialReason);
            }

            if (warningConstraint != null) {
                var warnMsg = "Synesis Warning: Active project constraint '" + warningConstraint.title() + "' applies to this scope. Rationale: " + warningConstraint.rationale();
                return new Response(Outcome.WARNING, null, warningConstraint, warnMsg);
            }

            return new Response(Outcome.ALLOWED, null, null, "Allowed");
        }
    }

    // endregion
}
