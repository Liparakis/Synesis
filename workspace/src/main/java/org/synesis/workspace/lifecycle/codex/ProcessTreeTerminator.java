package org.synesis.workspace.lifecycle.codex;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Ownership-verified, bounded repeated-discovery process-tree terminator.
 *
 * <p>One descendant snapshot is never treated as complete. The terminator
 * re-enumerates observable descendants after graceful and forced phases and never targets a process
 * whose root attachment identity cannot be proven. Detached or re-parented processes are reported
 * as unobservable rather than claimed clean. The default implementation is thread-safe for
 * independent calls; one invocation owns its deadline and process observations.
 *
 * @since 1.0
 */
@SuppressWarnings("DuplicatedCode")
final class ProcessTreeTerminator {

    // region Constants

    /**
     * Longest single sleep between discovery rounds.
     */
    private static final long POLL_MILLIS = 25L;

    // region Fields

    /**
     * Source of process observations and signals.
     */
    private final Inspector inspector;

    // region Constructors

    /**
     * Creates a terminator using the JDK process-handle inspector.
     */
    ProcessTreeTerminator() {
        this(new JdkInspector());
    }

    /**
     * Creates a terminator with an injected process inspector.
     *
     * @param inspector deterministic or operating-system process inspector
     */
    ProcessTreeTerminator(Inspector inspector) {
        this.inspector = Objects.requireNonNull(inspector, "inspector");
    }

    // region Termination helpers

    /**
     * Tells whether an observation differs from the recorded attachment in PID, executable, command or start instant.
     *
     * @param expected recorded attachment
     * @param actual   observation
     * @return whether the process is not the attachment
     */
    private static boolean mismatches(AttachmentIdentity expected, ObservedProcess actual) {
        return expected.pid() != actual.pid() || !expected.executable().equals(actual.executable()) || !expected.commandIdentity().equals(actual.commandIdentity())
                || expected.startEpochMillis() != actual.startEpochMillis();
    }

    /**
     * Sleeps one polling interval, or less when the deadline is nearer.
     *
     * @param deadlineMillis absolute deadline
     */
    private static void waitUntil(long deadlineMillis) {
        var remaining = deadlineMillis - System.currentTimeMillis();
        if (remaining <= 0) {
            return;
        }

        try {
            Thread.sleep(Math.min(POLL_MILLIS, remaining));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Builds a result whose observable descendants are its survivors.
     *
     * @param outcome    outcome
     * @param identity   attachment
     * @param survivors  surviving PIDs
     * @param forced     whether a forced signal was sent
     * @param diagnostic diagnostic code
     * @return the result
     */
    private static Result result(Outcome outcome, AttachmentIdentity identity, List<Long> survivors, boolean forced, String diagnostic) {
        return result(outcome, identity, survivors, survivors, forced, diagnostic);
    }

    /**
     * Builds a result.
     *
     * @param outcome               outcome
     * @param identity              attachment
     * @param survivors             surviving PIDs
     * @param observableDescendants last observed descendant PIDs
     * @param forced                whether a forced signal was sent
     * @param diagnostic            diagnostic code
     * @return the result
     */
    private static Result result(Outcome outcome, AttachmentIdentity identity, List<Long> survivors, List<Long> observableDescendants, boolean forced, String diagnostic) {
        return new Result(outcome, identity.attachmentGeneration(), identity.pid(), survivors, observableDescendants, forced, diagnostic);
    }

    // region Termination

    /**
     * Terminates the exact owned attachment tree through repeated discovery.
     *
     * @param identity           exact verified attachment identity
     * @param expectedGeneration generation recorded by lifecycle state
     * @param grace              bounded graceful phase
     * @param deadline           absolute termination deadline
     * @return structured result with all observable survivors
     */
    Result terminate(AttachmentIdentity identity, long expectedGeneration, Duration grace, Instant deadline) {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(grace, "grace");
        Objects.requireNonNull(deadline, "deadline");
        if (grace.isNegative()) {
            throw new IllegalArgumentException("grace must not be negative");
        }

        if (identity.attachmentGeneration() != expectedGeneration) {
            return result(Outcome.ATTACHMENT_GENERATION_MISMATCH, identity, List.of(), false, "attachment_generation_mismatch");
        }
        ObservedProcess root = inspector.process(identity.pid()).orElse(null);
        if (root != null && mismatches(identity, root)) {
            return ownershipUnproven(identity, false);
        }
        // A root that cannot be observed cannot prove its descendants belong to this attachment, so nothing is enumerated
        // or signalled by a possibly reused PID and unobservable descendants are left to the documented platform limitation
        if (root == null) {
            return result(Outcome.ROOT_ALREADY_EXITED, identity, List.of(), false, "root_already_exited");
        }
        boolean rootPresent;
        boolean forced = false;
        List<ObservedProcess> lastObservedDescendants = List.of();
        long graceDeadline = Math.min(deadline.toEpochMilli(), System.currentTimeMillis() + grace.toMillis());
        while (System.currentTimeMillis() < graceDeadline) {
            Optional<ObservedProcess> refreshed = inspector.process(identity.pid());
            if (refreshed.isPresent() && mismatches(identity, refreshed.get())) {
                return ownershipUnproven(identity, false);
            }
            rootPresent = refreshed.isPresent();
            if (rootPresent) {
                root = refreshed.get();
            }
            boolean rootAlive = rootPresent && inspector.alive(root);
            List<ObservedProcess> descendants = ownedDescendants(root);
            lastObservedDescendants = descendants;
            descendants.forEach(inspector::graceful);
            if (rootAlive) {
                inspector.graceful(root);
            }
            waitUntil(graceDeadline);
            Optional<ObservedProcess> afterGrace = inspector.process(identity.pid());
            if (afterGrace.isPresent() && mismatches(identity, afterGrace.get())) {
                return ownershipUnproven(identity, false);
            }
            if (afterGrace.isPresent()) {
                root = afterGrace.get();
            }
            rootPresent = afterGrace.isPresent();
            List<ObservedProcess> afterGraceDescendants = ownedDescendants(root);
            if ((!rootPresent || !inspector.alive(root)) && afterGraceDescendants.isEmpty()) {
                if (hasLiveUnobservableDescendant(lastObservedDescendants)) {
                    return detached(identity, lastObservedDescendants, false);
                }
                return result(rootPresent ? Outcome.CLEAN_GRACEFUL : Outcome.ROOT_ALREADY_EXITED, identity, List.of(), false, rootPresent ? "clean_graceful" : "root_already_exited");
            }
        }
        while (System.currentTimeMillis() < deadline.toEpochMilli()) {
            Optional<ObservedProcess> refreshed = inspector.process(identity.pid());
            if (refreshed.isPresent() && mismatches(identity, refreshed.get())) {
                return ownershipUnproven(identity, forced);
            }
            rootPresent = refreshed.isPresent();
            if (rootPresent) {
                root = refreshed.get();
            }
            List<ObservedProcess> descendants = ownedDescendants(root);
            lastObservedDescendants = descendants;
            for (ObservedProcess process : descendants) {
                if (inspector.alive(process)) {
                    inspector.force(process);
                    forced = true;
                }
            }
            if (rootPresent && inspector.alive(root)) {
                inspector.force(root);
                forced = true;
            }
            waitUntil(deadline.toEpochMilli());
            Optional<ObservedProcess> afterForce = inspector.process(identity.pid());
            if (afterForce.isPresent() && mismatches(identity, afterForce.get())) {
                return ownershipUnproven(identity, forced);
            }
            if (afterForce.isPresent()) {
                root = afterForce.get();
            }
            rootPresent = afterForce.isPresent();
            List<ObservedProcess> remaining = ownedDescendants(root);
            if ((!rootPresent || !inspector.alive(root)) && remaining.isEmpty()) {
                if (hasLiveUnobservableDescendant(lastObservedDescendants)) {
                    return detached(identity, lastObservedDescendants, forced);
                }
                Outcome outcome = !rootPresent && !forced ? Outcome.ROOT_ALREADY_EXITED : forced ? Outcome.FORCED : Outcome.CLEAN_GRACEFUL;
                return result(outcome, identity, List.of(), forced, outcome == Outcome.ROOT_ALREADY_EXITED ? "root_already_exited" : outcome == Outcome.FORCED ? "forced" : "clean_graceful");
            }
        }
        Optional<ObservedProcess> finalRoot = inspector.process(identity.pid());
        if (finalRoot.isPresent() && mismatches(identity, finalRoot.get())) {
            return ownershipUnproven(identity, forced);
        }
        if (finalRoot.isPresent()) {
            root = finalRoot.get();
        }
        rootPresent = finalRoot.isPresent();
        List<ObservedProcess> remaining = ownedDescendants(root);
        List<Long> survivors = new ArrayList<>();
        remaining.stream().filter(inspector::alive).map(ObservedProcess::pid).forEach(survivors::add);
        if (rootPresent && inspector.alive(root)) {
            survivors.add(root.pid());
        }
        if (!rootPresent && remaining.isEmpty() && hasLiveUnobservableDescendant(lastObservedDescendants)) {
            return detached(identity, lastObservedDescendants, forced);
        }
        Outcome outcome = rootPresent && inspector.alive(root) ? Outcome.ROOT_SURVIVED : survivors.isEmpty() ? forced ? Outcome.FORCED : Outcome.CLEAN_GRACEFUL : Outcome.DESCENDANTS_SURVIVED;
        return result(outcome, identity, survivors, remaining.stream().map(ObservedProcess::pid).toList(), forced, outcome.name().toLowerCase(Locale.ROOT));
    }

    /**
     * Reports that processes seen earlier are alive but no longer observable under the root.
     *
     * @param identity     attachment
     * @param lastObserved descendants seen in the last round
     * @param forced       whether a forced signal was sent
     * @return the result
     */
    private Result detached(AttachmentIdentity identity, List<ObservedProcess> lastObserved, boolean forced) {
        return result(Outcome.DETACHED_OR_REPARENTED_UNOBSERVABLE,
                identity,
                lastObserved.stream().filter(inspector::alive).map(ObservedProcess::pid).toList(),
                lastObserved.stream().map(ObservedProcess::pid).toList(),
                forced,
                "detached_or_reparented_unobservable");
    }

    /**
     * Reports that the process at the root PID is not the attachment, so nothing was or will be signalled.
     *
     * @param identity attachment
     * @param forced   whether a forced signal was sent before the mismatch
     * @return the result
     */
    private static Result ownershipUnproven(AttachmentIdentity identity, boolean forced) {
        return result(Outcome.PROCESS_OWNERSHIP_UNPROVEN, identity, List.of(), forced, "process_ownership_unproven");
    }

    /**
     * Lists the root's observable descendants, deepest first so children die before their parents re-spawn them.
     *
     * @param root the attachment root
     * @return descendants with a known start instant
     */
    private List<ObservedProcess> ownedDescendants(ObservedProcess root) {
        return inspector.descendants(root.pid()).stream().filter(process -> process.pid() != root.pid()).filter(process -> process.startEpochMillis() > 0)
                .sorted(Comparator.comparingInt(ObservedProcess::depth).reversed().thenComparingLong(ObservedProcess::pid)).toList();
    }

    /**
     * Tells whether any process seen earlier is still alive.
     *
     * @param prior processes seen earlier
     * @return whether one survives
     */
    private boolean hasLiveUnobservableDescendant(List<ObservedProcess> prior) {
        return prior.stream().anyMatch(inspector::alive);
    }

    // region Nested types

    /**
     * Structured hard-stop outcomes.
     */
    public enum Outcome {

        /**
         * Root and descendants exited during graceful shutdown.
         */
        CLEAN_GRACEFUL,

        /**
         * At least one verified process required forced termination.
         */
        FORCED,

        /**
         * The verified root had already exited.
         */
        ROOT_ALREADY_EXITED,

        /**
         * Observable descendants remained at the deadline.
         */
        DESCENDANTS_SURVIVED,

        /**
         * The verified root remained at the deadline.
         */
        ROOT_SURVIVED,

        /**
         * Recorded attachment generation did not match.
         */
        ATTACHMENT_GENERATION_MISMATCH,

        /**
         * Root identity could not be proven.
         */
        PROCESS_OWNERSHIP_UNPROVEN,

        /**
         * A process escaped observable ownership.
         */
        DETACHED_OR_REPARENTED_UNOBSERVABLE
    }

    /**
     * Process inspection seam used by deterministic fixture tests.
     */
    public interface Inspector {

        /**
         * Looks up the owned root process.
         *
         * @param pid root PID
         * @return observed process, or empty
         */
        Optional<ObservedProcess> process(long pid);

        /**
         * Enumerates observable live descendants.
         *
         * @param pid owned root PID
         * @return observable live descendants
         */
        List<ObservedProcess> descendants(long pid);

        /**
         * Requests graceful termination.
         *
         * @param process process to terminate
         */
        void graceful(ObservedProcess process);

        /**
         * Requests forced termination.
         *
         * @param process process to terminate forcibly
         */
        void force(ObservedProcess process);

        /**
         * Checks whether a process remains live.
         *
         * @param process process
         * @return whether it remains live
         */
        boolean alive(ObservedProcess process);
    }

    /**
     * Exact root ownership evidence captured before termination.
     *
     * @param pid                  root PID
     * @param executable           verified executable
     * @param commandIdentity      verified command identity
     * @param startEpochMillis     verified start instant
     * @param attachmentGeneration lifecycle attachment generation
     */
    public record AttachmentIdentity(long pid, String executable, String commandIdentity, long startEpochMillis, long attachmentGeneration) {

        /**
         * Validates process identity evidence.
         */
        public AttachmentIdentity {
            if (pid <= 0 || executable == null || executable.isBlank() || commandIdentity == null || commandIdentity.isBlank() || startEpochMillis <= 0 || attachmentGeneration < 0) {
                throw new IllegalArgumentException("invalid attachment identity");
            }
        }
    }

    /**
     * Structured bounded hard-stop result.
     *
     * @param outcome               structured outcome
     * @param attachmentGeneration  attachment generation
     * @param rootPid               verified root PID
     * @param survivors             observable survivors at deadline
     * @param observableDescendants last observable descendants
     * @param forced                whether forced termination was requested
     * @param diagnostic            bounded diagnostic
     */
    public record Result(Outcome outcome, long attachmentGeneration, long rootPid, List<Long> survivors, List<Long> observableDescendants, boolean forced, String diagnostic) {

        /**
         * Validates and freezes survivor lists.
         */
        public Result {
            Objects.requireNonNull(outcome, "outcome");
            survivors = List.copyOf(Objects.requireNonNull(survivors, "survivors"));
            observableDescendants = List.copyOf(Objects.requireNonNull(observableDescendants, "observableDescendants"));
            diagnostic = diagnostic == null ? "" : diagnostic;
        }
    }

    /**
     * Immutable process observation.
     *
     * @param pid              observed PID
     * @param executable       observed executable
     * @param commandIdentity  observed command identity
     * @param startEpochMillis observed start instant
     * @param depth            descendant depth below the root
     */
    public record ObservedProcess(long pid, String executable, String commandIdentity, long startEpochMillis, int depth) {

        /**
         * Validates process observation.
         */
        public ObservedProcess {
            if (pid <= 0 || executable == null || executable.isBlank() || commandIdentity == null || commandIdentity.isBlank() || startEpochMillis <= 0 || depth < 0) {
                throw new IllegalArgumentException("invalid observed process");
            }
        }
    }

    /**
     * Supplies process-tree evidence using the local JDK process API.
     *
     * <p>Every signal and liveness check looks the PID up again and acts only while the process there has the start
     * instant that was observed, so a PID the system reused for another process between observation and signal is never
     * signalled. A process whose start instant cannot be read is not observable, so it is never signalled either.</p>
     */
    private static final class JdkInspector implements Inspector {

        /**
         * Observes a process.
         *
         * @param handle process handle
         * @param depth  depth below the root
         * @return the observation, or empty when the process does not report a start instant
         */
        private static Optional<ObservedProcess> observed(ProcessHandle handle, int depth) {
            var info = handle.info();
            var started = info.startInstant().map(Instant::toEpochMilli).orElse(0L);
            if (started <= 0) {
                return Optional.empty();
            }

            var executable = info.command().orElse("unknown");
            return Optional.of(new ObservedProcess(handle.pid(), executable, info.commandLine().orElse(executable), started, depth));
        }

        /**
         * Counts the parent links from a descendant up to the root.
         *
         * @param handle descendant
         * @param root   root PID
         * @return depth, 1 for a direct child
         */
        private static int depth(ProcessHandle handle, long root) {
            var depth = 1;
            var current = handle;
            while (current.parent().isPresent() && current.parent().get().pid() != root) {
                depth++;
                current = current.parent().get();
            }

            return depth;
        }

        /**
         * Finds the process an observation describes, if it is still the same process.
         *
         * @param process observation
         * @return its handle, or empty when the PID is gone or now names a process started at another instant
         */
        private static Optional<ProcessHandle> same(ObservedProcess process) {
            // Looking the PID up alone signalled whatever process held it now, which after a reuse is not one Synesis started
            return ProcessHandle.of(process.pid()).filter(handle -> handle.info().startInstant().map(Instant::toEpochMilli).orElse(0L) == process.startEpochMillis());
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public Optional<ObservedProcess> process(long pid) {
            return ProcessHandle.of(pid).flatMap(handle -> observed(handle, 0));
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public List<ObservedProcess> descendants(long pid) {
            return ProcessHandle.of(pid).map(handle -> handle.descendants().flatMap(child -> observed(child, depth(child, pid)).stream()).toList()).orElseGet(List::of);
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public void graceful(ObservedProcess process) {
            same(process).ifPresent(ProcessHandle::destroy);
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public void force(ObservedProcess process) {
            same(process).ifPresent(ProcessHandle::destroyForcibly);
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public boolean alive(ObservedProcess process) {
            return same(process).map(ProcessHandle::isAlive).orElse(false);
        }
    }
}
