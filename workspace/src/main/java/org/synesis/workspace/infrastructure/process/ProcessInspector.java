package org.synesis.workspace.infrastructure.process;

import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Interface for conservative process liveness and process metadata inspection.
 *
 * <p>Evidence is graded rather than boolean: a live process counts as the expected one only when its executable,
 * command line and, where both sides know it, start time all match, so a reused PID is never taken for the original.
 *
 * @since 1.0
 */
public interface ProcessInspector {

    // region Public methods

    /**
     * Creates a default Java process inspector using ProcessHandle APIs where available.
     *
     * @return system process inspector
     */
    static ProcessInspector system() {
        return new SystemProcessInspector();
    }

    /**
     * Captures the executable, command line, and start time of a just-started process.
     *
     * @param pid                started process ID
     * @param fallbackExecutable executable identity when process metadata is unavailable
     * @return process metadata with a current-time fallback for unavailable start-time evidence
     * @throws NullPointerException when the fallback executable is missing
     */
    static ProcessDetails startedProcessDetails(long pid, String fallbackExecutable) {
        Objects.requireNonNull(fallbackExecutable, "fallbackExecutable");
        var handle = ProcessHandle.of(pid).orElse(null);
        var info = handle == null ? null : handle.info();
        var executable = info == null ? fallbackExecutable : info.command().orElse(fallbackExecutable);
        var commandLine = info == null ? executable : info.commandLine().orElse(executable);
        var startTime = info == null ? System.currentTimeMillis() : info.startInstant().map(Instant::toEpochMilli).orElse(System.currentTimeMillis());
        return new ProcessDetails(pid, executable, commandLine, handle != null && handle.isAlive(), startTime);
    }

    /**
     * Inspects a candidate process PID.
     *
     * @param pid candidate process PID
     * @return process details if observed, or empty if process is not observed
     */
    Optional<ProcessDetails> inspectProcess(long pid);

    /**
     * Evaluates process evidence state conservatively.
     *
     * @param pid                    candidate PID, or {@code null}
     * @param expectedExecutablePart expected executable snippet (e.g. "java")
     * @param expectedCommandSnippet expected command snippet (e.g. "SynesisMcpServer")
     * @return process evidence state
     */
    default ProcessEvidenceState evaluateEvidence(Long pid, String expectedExecutablePart, String expectedCommandSnippet) {
        return evaluateEvidence(pid, expectedExecutablePart, expectedCommandSnippet, -1L);
    }

    /**
     * Evaluates process evidence and, when available, fences PID reuse with the expected process start timestamp.
     *
     * <p>The three-argument overload remains useful for older lifecycle records that do not carry start-time
     * evidence. A live process that exposes a start timestamp must match the expected value here; otherwise a reused
     * PID is not evidence that the original process is alive.</p>
     *
     * @param pid                      candidate process PID
     * @param expectedExecutablePart   expected executable identity fragment, or {@code null} to accept any
     * @param expectedCommandSnippet   expected command-line fragment, or {@code null} to accept any
     * @param expectedProcessStartTime expected process start epoch milliseconds, or a negative value when unknown
     * @return process evidence state
     */
    default ProcessEvidenceState evaluateEvidence(Long pid, String expectedExecutablePart, String expectedCommandSnippet, long expectedProcessStartTime) {
        if (pid == null || pid <= 0) {
            return ProcessEvidenceState.NOT_OBSERVED;
        }

        Optional<ProcessDetails> observed;
        try {
            observed = inspectProcess(pid);
        } catch (Exception ex) {
            return ProcessEvidenceState.PROCESS_EVIDENCE_UNAVAILABLE;
        }

        if (observed.isEmpty() || !observed.get().isLive()) {
            return ProcessEvidenceState.NOT_OBSERVED;
        }

        var details = observed.get();
        if (!containsIgnoringCase(details.executableName(), expectedExecutablePart)) {
            return ProcessEvidenceState.PID_REUSED_OR_MISMATCHED;
        }

        if (!containsIgnoringCase(details.commandLine(), expectedCommandSnippet)) {
            return ProcessEvidenceState.LIVE_UNVERIFIED;
        }

        if (expectedProcessStartTime >= 0 && details.processStartTime() >= 0 && expectedProcessStartTime != details.processStartTime()) {
            return ProcessEvidenceState.PID_REUSED_OR_MISMATCHED;
        }

        return ProcessEvidenceState.LIVE_VERIFIED;
    }

    // endregion

    // region Matching

    /**
     * Checks an observed value for an expected fragment, ignoring case.
     *
     * @param observed the observed value, or {@code null} when unavailable
     * @param expected the expected fragment, or {@code null} to accept anything
     * @return {@code true} when nothing is expected or the observed value contains the fragment
     */
    private static boolean containsIgnoringCase(String observed, String expected) {
        return expected == null || observed != null && observed.toLowerCase(Locale.ROOT).contains(expected.toLowerCase(Locale.ROOT));
    }

    // endregion

    // region Types

    /**
     * Process details observed for a candidate PID.
     *
     * @param pid              process identifier
     * @param executableName   name of process executable
     * @param commandLine      command line string, if available
     * @param isLive           {@code true} if process handle is active
     * @param processStartTime process start epoch milliseconds, or {@code -1} when unavailable
     */
    record ProcessDetails(long pid, String executableName, String commandLine, boolean isLive, long processStartTime) {

        /**
         * Creates process details without start-time evidence for compatibility with older callers.
         *
         * @param pid            observed process ID
         * @param executableName executable name or path
         * @param commandLine    observed command line
         * @param isLive         whether the process is live
         */
        public ProcessDetails(long pid, String executableName, String commandLine, boolean isLive) {
            this(pid, executableName, commandLine, isLive, -1L);
        }

        /**
         * Validates non-null invariants.
         *
         * @throws NullPointerException when the executable name is missing
         */
        public ProcessDetails {
            Objects.requireNonNull(executableName, "executableName");
        }
    }

    /**
     * System process inspector using standard JDK ProcessHandle.
     */
    final class SystemProcessInspector implements ProcessInspector {

        /**
         * The executable assumed when the operating system does not report one.
         */
        private static final String UNKNOWN_EXECUTABLE = "java";

        /**
         * Creates a default system process inspector.
         */
        public SystemProcessInspector() {
        }

        /**
         * Reads a live process's metadata from {@link ProcessHandle}.
         *
         * @param pid candidate process PID
         * @return the details of a live process, or empty when none runs under the PID or it cannot be read
         */
        @Override
        public Optional<ProcessDetails> inspectProcess(long pid) {
            try {
                return ProcessHandle.of(pid).filter(ProcessHandle::isAlive).map(handle -> {
                    var info = handle.info();
                    var start = info.startInstant().map(Instant::toEpochMilli).orElse(-1L);
                    return new ProcessDetails(pid, info.command().orElse(UNKNOWN_EXECUTABLE), info.commandLine().orElse(""), true, start);
                });
            } catch (Exception ex) {
                return Optional.empty();
            }
        }
    }

    // endregion
}
