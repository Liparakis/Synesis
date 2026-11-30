package org.synesis.coordination.domain.task;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;
import org.synesis.coordination.domain.identity.CommitId;
import org.synesis.coordination.domain.identity.IntegrationAttemptId;
import org.synesis.coordination.domain.integration.IntegrationAttemptRecord;

/**
 * Integration attempts of a {@link TaskCompletionProjection}, the single attempt still in flight, and the last
 * control head that integration advanced. The status strings are persisted in {@link IntegrationAttemptRecord}.
 */
final class IntegrationAttemptLedger {

    // region Constants

    /**
     * Status of an attempt under way.
     */
    static final String STARTED = "started";

    /**
     * Status of an attempt that stopped and will be tried again.
     */
    static final String PENDING = "pending";

    /**
     * Status of an attempt that failed.
     */
    static final String FAILED = "failed";

    /**
     * Status of an attempt that met a merge conflict.
     */
    static final String CONFLICT = "conflict";

    /**
     * Status of an attempt that advanced the control branch.
     */
    static final String ADVANCED = "advanced";

    // region Fields

    /**
     * Every attempt, by its identifier, in the order begun.
     */
    private final Map<IntegrationAttemptId, IntegrationAttemptRecord> attempts = new LinkedHashMap<>();

    /** The computer whose merge pass made each attempt: since ADR-0098 step 5 every computer merges its own lanes. */
    private final Map<IntegrationAttemptId, String> writers = new LinkedHashMap<>();

    /**
     * The attempt under way on each computer.
     */
    private final Map<String, IntegrationAttemptId> activeByWriter = new LinkedHashMap<>();

    /**
     * The control head each computer last advanced to.
     */
    private final Map<String, CommitId> headByWriter = new LinkedHashMap<>();

    /**
     * The attempt begun last and not finished, on any computer; null when none.
     */
    private IntegrationAttemptId activeAttemptId = null;

    /**
     * The control head last advanced to, on any computer; null before the first.
     */
    private CommitId lastControlHeadAdvanced = null;

    // region Constructors

    /**
     * Creates an empty ledger.
     */
    IntegrationAttemptLedger() {
    }

    /**
     * Copies a ledger to judge one event on.
     *
     * @param source the ledger to copy
     */
    IntegrationAttemptLedger(IntegrationAttemptLedger source) {
        attempts.putAll(source.attempts);
        writers.putAll(source.writers);
        activeByWriter.putAll(source.activeByWriter);
        headByWriter.putAll(source.headByWriter);
        activeAttemptId = source.activeAttemptId;
        lastControlHeadAdvanced = source.lastControlHeadAdvanced;
    }

    // region Package methods

    /**
     * Records a started attempt and makes it the active one.
     */
    void begin(String writer, IntegrationAttemptId id, IntegrationAttemptRecord record) {
        attempts.put(id, record);
        writers.put(id, writer);
        activeByWriter.put(writer, id);
        activeAttemptId = id;
    }

    /**
     * Rewrites a known attempt; an unknown attempt is left alone.
     */
    void update(IntegrationAttemptId id, UnaryOperator<IntegrationAttemptRecord> change) {
        var current = attempts.get(id);
        if (current != null) {
            attempts.put(id, change.apply(current));
        }
    }

    /**
     * Rewrites a known attempt and, if it was the active one, ends it.
     */
    void finish(IntegrationAttemptId id, UnaryOperator<IntegrationAttemptRecord> change) {
        update(id, change);
        if (id.equals(activeAttemptId)) {
            activeAttemptId = null;
        }
        var writer = writers.get(id);
        if (writer != null && id.equals(activeByWriter.get(writer))) {
            activeByWriter.remove(writer);
        }
    }

    /**
     * Records that a computer's pass advanced the control branch.
     *
     * @param writer the computer
     * @param commit the new control head
     */
    void advanceHead(String writer, CommitId commit) {
        lastControlHeadAdvanced = commit;
        headByWriter.put(writer, commit);
    }

    /**
     * Returns the attempt under way on one computer.
     *
     * @param writer the computer
     * @return the attempt, or empty when none is
     */
    Optional<IntegrationAttemptRecord> active(String writer) {
        var id = activeByWriter.get(writer);
        return id == null ? Optional.empty() : Optional.ofNullable(attempts.get(id));
    }

    /**
     * Returns the control head one computer last advanced to.
     *
     * @param writer the computer
     * @return the commit, or null before its first
     */
    String lastControlHeadAdvanced(String writer) {
        var head = headByWriter.get(writer);
        return head == null ? null : head.value();
    }

    /**
     * Returns the attempt begun last and not finished.
     *
     * @return the attempt, or empty when none is
     */
    Optional<IntegrationAttemptRecord> active() {
        return activeAttemptId == null ? Optional.empty() : Optional.ofNullable(attempts.get(activeAttemptId));
    }

    /**
     * Returns the attempt begun just before the given one, as it ended.
     */
    Optional<IntegrationAttemptRecord> before(IntegrationAttemptId id) {
        // The attempt before it of the same computer: another computer's attempts are not its pass's history.
        var writer = writers.get(id);
        IntegrationAttemptRecord previous = null;
        for (var attempt : attempts.entrySet()) {
            if (attempt.getKey().equals(id)) {
                return Optional.ofNullable(previous);
            }

            if (java.util.Objects.equals(writers.get(attempt.getKey()), writer)) {
                previous = attempt.getValue();
            }
        }
        return Optional.empty();
    }

    /**
     * Returns the control head last advanced to.
     *
     * @return the commit, or null before the first
     */
    String lastControlHeadAdvanced() {
        return lastControlHeadAdvanced == null ? null : lastControlHeadAdvanced.value();
    }
}
