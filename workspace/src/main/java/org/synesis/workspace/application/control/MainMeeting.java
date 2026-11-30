package org.synesis.workspace.application.control;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.synesis.coordination.domain.collaboration.ReviewValidationPayload;
import org.synesis.coordination.domain.identity.LaneGrantId;
import org.synesis.coordination.domain.integration.IntegrationAttemptPayload;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.domain.prediction.PredictionEventType;
import org.synesis.coordination.domain.task.TaskSnapshotRecord;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.workspace.lifecycle.process.GitProcessRunner;

/**
 * How this computer's copy of {@code main} meets the other computers' copies (ADR-0098 step 5, "Getting onto
 * {@code main}"). Every computer merges its own lanes onto its own copy and records each advance in its own log
 * ({@code CONTROL_BRANCH_ADVANCED}: the head it moved from and the head it moved to). Another computer's newer head
 * is fetched over Link and taken by fast-forward, and only after an audit: every commit it adds must be the result of
 * an advance an entry names, whose snapshots were reviewed where review is required. Nothing is ever pushed into a
 * computer, and {@code main} only ever moves forward.
 */
public final class MainMeeting {

    // region Constants

    /**
     * Longest chain of advances an audit follows; a longer one is a defect, never a real history of a handful of
     * computers between two meetings.
     */
    private static final int MAX_STEPS = 100_000;

    // endregion

    // region Constructors

    /**
     * Prevents instantiation of this holder of static helpers.
     */
    private MainMeeting() {
    }

    // endregion

    // region Public methods

    /**
     * The advances one computer's passes made, oldest first.
     *
     * @param events the applied entries
     * @param writer the computer
     * @return its advances, in log order
     */
    public static List<Advance> advancesBy(List<PredictionEvent> events, String writer) {
        Map<String, Advance> byHead = advances(events);
        List<Advance> made = new ArrayList<>();
        for (PredictionEvent event : events) {
            if (event.type() == PredictionEventType.CONTROL_BRANCH_ADVANCED && event.actorNodeId().equals(writer)) {
                try {
                    Advance advance = byHead.get(IntegrationAttemptPayload.decode(event.payload()).integrationCommitSha());
                    if (advance != null && advance.writer().equals(writer)) {
                        made.add(advance);
                    }
                } catch (IOException | RuntimeException undecodable) {
                    // Names nothing.
                }
            }
        }
        return made;
    }

    /**
     * The heads other computers' passes advanced to last, as this computer's logs name them.
     *
     * @param events the applied entries
     * @return each writer's last advanced head
     */
    public static Map<String, String> lastHeads(List<PredictionEvent> events) {
        Map<String, String> last = new HashMap<>();
        for (PredictionEvent event : events) {
            if (event.type() == PredictionEventType.CONTROL_BRANCH_ADVANCED) {
                try {
                    last.put(event.actorNodeId(), IntegrationAttemptPayload.decode(event.payload()).integrationCommitSha());
                } catch (IOException | RuntimeException undecodable) {
                    // Names nothing.
                }
            }
        }
        return last;
    }

    /**
     * Whether this copy of {@code main} holds every head another computer's pass advanced to, as this computer's logs
     * name them: then every lane integrated anywhere is on this copy's {@code main} (ADR-0098 step 5, item 5). Each copy
     * reads it from its own Git, so no entry announces it. A head this computer cannot compare, not fetched yet or Git
     * unreadable, is not held.
     *
     * @param repository the control checkout
     * @param events     the applied entries
     * @return {@code true} when every advanced head is in this copy
     */
    public static boolean holdsEveryHead(Path repository, List<PredictionEvent> events) {
        Map<String, String> heads = lastHeads(events);
        if (heads.isEmpty()) {
            return true;
        }
        try {
            String own = GitProcessRunner.run(repository, "rev-parse", "HEAD");
            for (String head : heads.values()) {
                if (!own.equals(head) && !GitProcessRunner.isAncestor(repository, head, own)) {
                    return false;
                }
            }
            return true;
        } catch (IOException | RuntimeException unreadable) {
            return false;
        }
    }

    /**
     * Compares this copy's head with another head held here.
     *
     * @param repository the control checkout
     * @param own        this copy's head
     * @param other      the other head
     * @return how they relate
     * @throws IOException when Git cannot compare them
     */
    public static Relation relate(Path repository, String own, String other) throws IOException {
        if (own.equals(other) || GitProcessRunner.isAncestor(repository, other, own)) {
            return Relation.HELD;
        }
        return GitProcessRunner.isAncestor(repository, own, other) ? Relation.BEHIND : Relation.DIVERGED;
    }

    /**
     * Checks the commits another head adds to this copy before they are taken (ADR-0098 step 5, item 3). The head's
     * history is followed back advance by advance, each named by an entry, until a commit this copy holds; every
     * advance on the way must name snapshots this computer has seen, each made on the advancing computer's own lane,
     * and each accepted by a reviewer who is not its author where review is required. A verdict given under a grant that was
     * revoked, a review released to another reviewer while its computer was away (step 7, designer item 17), does not count
     * whichever arrived first, so a late rejection no longer refuses a copy whose new reviewer accepted; with no verdict
     * left the review is missing, as before. The cherry-picked commits
     * inside one advance are that advance's; the validation command passed before its entry was written. Every other
     * history a merge commit inside an advance brings in, a re-merge's old head above all, is followed back the same way.
     *
     * @param repository the control checkout
     * @param store      this computer's logs
     * @param own        this copy's head
     * @param other      the head to take
     * @return why the head may not be taken yet; empty when it may
     * @throws IOException when Git cannot be read
     */
    public static List<String> audit(Path repository, PredictionEventStore store, String own, String other) throws IOException {
        List<PredictionEvent> events = store.events();
        Map<String, Advance> byHead = advances(events);
        Map<String, Map<String, UUID>> grantOfVerdict = grantsOfVerdicts(events);
        List<String> problems = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        ArrayDeque<String> heads = new ArrayDeque<>(List.of(other));
        for (int steps = 0; !heads.isEmpty(); steps++) {
            String commit = heads.pop();
            if (commit.equals(own) || GitProcessRunner.isAncestor(repository, commit, own)) {
                continue;
            }
            Advance advance = byHead.get(commit);
            if (advance == null) {
                // The writer's entry may not have arrived yet: the head waits for the next pull.
                problems.add("UNNAMED_COMMIT:" + commit);
                return problems;
            }
            if (steps > MAX_STEPS) {
                problems.add("ADVANCE_CHAIN_INVALID:" + commit);
                return problems;
            }
            if (!seen.add(commit)) {
                // Reached again through another merged history: checked already.
                continue;
            }
            for (String snapshotId : advance.snapshotIds()) {
                Optional<TaskSnapshotRecord> snapshot = store.taskCompletionProjection().findSnapshotById(snapshotId);
                if (snapshot.isEmpty()) {
                    problems.add("SNAPSHOT_NOT_SEEN:" + snapshotId);
                    continue;
                }
                String producer = snapshot.get().provenance().participant();
                // A lane whose introduction has not arrived yet is not proven to be the writer's: the head waits.
                boolean ownLane = store.collaborationProjection().introducingNode(snapshot.get().provenance().participantIdentity())
                        .map(advance.writer()::equals).orElse(false);
                if (!ownLane) {
                    problems.add("NOT_THE_LANES_COMPUTER:" + snapshotId);
                }
                // Accepted by every reviewer, one of them not its author: a disputed snapshot is not accepted.
                Map<String, String> verdicts = new HashMap<>(store.taskCompletionProjection().verdicts(snapshot.get().snapshotIdentity()));
                Map<String, UUID> grants = grantOfVerdict.getOrDefault(snapshotId, Map.of());
                verdicts.keySet().removeIf(reviewer -> grants.containsKey(reviewer)
                        && store.workGroupProjection().grantRevoked(new LaneGrantId(grants.get(reviewer))));
                if (snapshot.get().reviewRequired() && (verdicts.isEmpty() || !verdicts.values().stream().allMatch("ACCEPTED"::equals)
                        || verdicts.keySet().stream().allMatch(producer::equals))) {
                    problems.add("REVIEW_MISSING:" + snapshotId);
                }
            }
            // An advance moves to a descendant of where it started, so the walk only goes back and ends; an entry that
            // names anything else describes no history.
            if (advance.from() == null || advance.from().isBlank() || advance.from().equals(commit)
                    || !GitProcessRunner.isAncestor(repository, advance.from(), commit)) {
                problems.add("ADVANCE_CHAIN_INVALID:" + commit);
                return problems;
            }
            heads.push(advance.from());
            // A merge commit inside an advance brings in another history: a re-merge's own advances and its old head.
            // Each is followed back the same way, whether or not the re-merge needed a review.
            for (String line : GitProcessRunner.run(repository, "rev-list", "--merges", "--parents", advance.from() + ".." + commit)
                    .lines().toList()) {
                String[] ids = line.trim().split("\\s+");
                for (int parent = 2; parent < ids.length; parent++) {
                    heads.push(ids[parent]);
                }
            }
        }
        return problems;
    }

    // endregion

    // region Package methods

    /**
     * Every advance the logs this computer holds name, by the head each moved to, in the order they took effect here.
     *
     * @param events the applied entries
     * @return the advances by head
     */
    static Map<String, Advance> advances(List<PredictionEvent> events) {
        Map<String, Advance> byHead = new HashMap<>();
        for (PredictionEvent event : events) {
            if (event.type() != PredictionEventType.CONTROL_BRANCH_ADVANCED) {
                continue;
            }
            try {
                IntegrationAttemptPayload advanced = IntegrationAttemptPayload.decode(event.payload());
                byHead.putIfAbsent(advanced.integrationCommitSha(), new Advance(event.actorNodeId(),
                        advanced.expectedControlHead(), advanced.integrationCommitSha(), advanced.taskSnapshotIds()));
            } catch (IOException | RuntimeException undecodable) {
                // Names nothing; the projections judged the entry.
            }
        }
        return byHead;
    }

    // endregion

    // region Helpers

    /** The grant each reviewer's latest verdict on each snapshot was given under, by snapshot ID and reviewer. */
    private static Map<String, Map<String, UUID>> grantsOfVerdicts(List<PredictionEvent> events) throws IOException {
        Map<String, Map<String, UUID>> grants = new HashMap<>();
        for (PredictionEvent event : events) {
            if (event.type() == PredictionEventType.REVIEW_VALIDATION_RECORDED) {
                ReviewValidationPayload verdict = ReviewValidationPayload.decode(event.payload());
                grants.computeIfAbsent(verdict.snapshotId(), id -> new HashMap<>()).put(verdict.targetParticipant(), verdict.grantId());
            }
        }
        return grants;
    }

    // endregion

    // region Types

    /**
     * One advance a log names.
     *
     * @param writer      the computer whose pass made it
     * @param from        the head the pass started from
     * @param to          the head it moved to
     * @param snapshotIds the snapshots it integrated
     */
    public record Advance(String writer, String from, String to, List<String> snapshotIds) {
    }

    /**
     * What comparing this copy with another computer's head found.
     */
    public enum Relation {
        /** The other head is in this copy already. */
        HELD,

        /** This copy is an ancestor of the other head: it may fast-forward, once the audit passes. */
        BEHIND,

        /** Each holds work the other lacks: one of the two re-merges (designer item 5). */
        DIVERGED
    }

    // endregion
}
