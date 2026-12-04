package org.synesis.mcp.application;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import org.synesis.workspace.agent.AgentResponse;

/**
 * Cuts the project-wide lists of a {@code get_next_action} answer down to the caller's own entries before it is sent.
 *
 * <p>The answer is built with every lane, agent, work group, review grant and snapshot of the project, because the server's
 * own projection of the next step reads them. An agent needs only its own: its next step, its reviews and its continuations
 * are separate fields. Sent whole, those lists were about two thirds of every answer and most of what agents read from
 * Synesis, measured over 1,528 real answers (2026-12-03). The whole lists stay one call away, in
 * {@code request_coordination} with kind {@code collaboration_status}, so nothing an agent could read before is out of reach,
 * and the tool catalog, which installed provider manuals are checked against, is unchanged.</p>
 */
final class McpNextActionScope {

    /**
     * The field that names the caller's participant; an answer without it is left whole, since nothing says whose entries to keep.
     */
    private static final String CURRENT_PARTICIPANT = "currentParticipant";

    /**
     * Utility class; scoping is exposed as a static operation.
     */
    private McpNextActionScope() {
    }

    /**
     * Returns the answer with its project-wide lists cut down to the caller's entries.
     *
     * @param answer the answer the server projected
     * @return the answer to send; the same answer when it names no caller
     */
    static AgentResponse scoped(AgentResponse answer) {
        if (!(answer.result() instanceof Map<?, ?> result) || !(result.get(CURRENT_PARTICIPANT) instanceof String caller) || caller.isBlank()) {
            return answer;
        }

        var scoped = new LinkedHashMap<String, Object>();
        result.forEach((key, value) -> scoped.put(String.valueOf(key), value));
        // An agent offered a lane to continue sees what that lane's former owner holds, so it can judge the lane before it takes it
        var owners = new HashSet<Object>(values(keep(result.get("continuationCandidates"), entry -> true), "formerOwner"));
        owners.add(caller);
        var intents = keep(result.get("intents"), entry -> owners.contains(entry.get("participant")));
        var grants = keep(result.get("grants"), entry -> owners.contains(entry.get("targetParticipant")) || owners.contains(entry.get("reviewerParticipant")));
        // A grant names the snapshot it covers, or only the lane it reviews; a decision names the grant it was given under
        var grantedSnapshots = values(grants, "snapshotId");
        var grantedLanes = values(grants, "reviewedIntentId");
        grantedLanes.addAll(values(grants, "targetIntentId"));
        var grantIds = values(grants, "grantId");
        var snapshots = keep(result.get("snapshots"), entry -> owners.contains(entry.get("participant")) || grantedSnapshots.contains(entry.get("snapshotId"))
                || grantedLanes.contains(entry.get("laneId")) || entry.get("reviewDecision") instanceof Map<?, ?> decision && grantIds.contains(decision.get("grantId")));
        var groups = new HashSet<Object>();
        groups.addAll(values(intents, "workGroupId"));
        groups.addAll(values(grants, "workGroupId"));
        groups.addAll(values(snapshots, "workGroupId"));
        replace(scoped, "intents", intents);
        replace(scoped, "grants", grants);
        replace(scoped, "snapshots", snapshots);
        replace(scoped, "participants", keep(result.get("participants"), entry -> owners.contains(entry.get("id"))));
        replace(scoped, "groups", keep(result.get("groups"), entry -> groups.contains(entry.get("workGroupId"))));
        return new AgentResponse(answer.status(), answer.reason(), answer.nextAction(), scoped);
    }

    /**
     * Keeps the entries of a list that pass a test.
     *
     * @param list the list as the answer holds it, or {@code null} when the answer has none
     * @param test what an entry must satisfy to stay
     * @return the kept entries, or {@code null} when the answer had no such list
     */
    private static List<Map<?, ?>> keep(Object list, Predicate<Map<?, ?>> test) {
        if (!(list instanceof List<?> entries)) {
            return null;
        }

        return entries.stream().filter(Map.class::isInstance).<Map<?, ?>>map(entry -> (Map<?, ?>) entry).filter(test).toList();
    }

    /**
     * Collects the values one field takes across entries.
     *
     * @param entries the entries, or {@code null}
     * @param field   the field
     * @return the values that are present
     */
    private static Set<Object> values(List<Map<?, ?>> entries, String field) {
        var values = new HashSet<Object>();
        if (entries != null) {
            entries.stream().map(entry -> entry.get(field)).filter(Objects::nonNull).forEach(values::add);
        }

        return values;
    }

    /**
     * Puts a scoped list in place of the whole one, leaving a field the answer never had absent.
     *
     * @param answer the answer being scoped
     * @param field  the list's field
     * @param kept   the kept entries, or {@code null} when the answer had no such list
     */
    private static void replace(Map<String, Object> answer, String field, List<Map<?, ?>> kept) {
        if (kept != null) {
            answer.put(field, kept);
        }
    }
}
