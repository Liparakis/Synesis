package org.synesis.workspace.infrastructure.process;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Exercises process identity inspection and PID-reuse classification.
 */
class ProcessInspectorTest {

    /**
     * Proves that a missing or zero process id is reported as not observed.
     */
    @Test
    void evaluatesNotObservedWhenPidNullOrZero() {
        var inspector = ProcessInspector.system();
        assertEquals(ProcessEvidenceState.NOT_OBSERVED,
                inspector.evaluateEvidence(null, "java", "SynesisMcpServer"));
        assertEquals(ProcessEvidenceState.NOT_OBSERVED,
                inspector.evaluateEvidence(0L, "java", "SynesisMcpServer"));
    }

    /**
     * Proves that a process that cannot be inspected is reported as not observed.
     */
    @Test
    void evaluatesNotObservedWhenProcessHandleFails() {
        ProcessInspector mockInspector = _ -> Optional.empty();
        assertEquals(ProcessEvidenceState.NOT_OBSERVED,
                mockInspector.evaluateEvidence(99999L, "java", "SynesisMcpServer"));
    }

    /**
     * Proves that a live process whose executable and command line match is verified.
     */
    @Test
    void evaluatesLiveVerifiedWhenExecutableAndCommandMatch() {
        ProcessInspector mockInspector = _ -> Optional.of(new ProcessInspector.ProcessDetails(1234L,
                "C:\\jdk\\bin\\java.exe",
                "java -jar SynesisMcpServer.jar",
                true,
                -1L));

        ProcessEvidenceState state = mockInspector.evaluateEvidence(1234L, "java", "SynesisMcpServer");
        assertEquals(ProcessEvidenceState.LIVE_VERIFIED, state);
    }

    /**
     * Proves that a process with a different executable is classified as a reused or mismatched process id.
     */
    @Test
    void evaluatesPidReusedOrMismatchedWhenExecutableDiffers() {
        ProcessInspector mockInspector = _ -> Optional.of(new ProcessInspector.ProcessDetails(5678L,
                "C:\\Windows\\notepad.exe",
                "notepad.exe text.txt",
                true,
                -1L));

        ProcessEvidenceState state = mockInspector.evaluateEvidence(5678L, "java", "SynesisMcpServer");
        assertEquals(ProcessEvidenceState.PID_REUSED_OR_MISMATCHED, state);
    }

    /**
     * Proves that a matching process whose start time differs from the recorded one is classified as a reused process
     * id.
     */
    @Test
    void evaluatesPidReusedWhenProcessStartTimeDiffers() {
        ProcessInspector mockInspector = _ -> Optional.of(new ProcessInspector.ProcessDetails(5678L,
                "C:\\jdk\\bin\\java.exe",
                "java -jar SynesisMcpServer.jar",
                true,
                200L));

        ProcessEvidenceState state = mockInspector.evaluateEvidence(5678L, "java", "SynesisMcpServer",
                100L);
        assertEquals(ProcessEvidenceState.PID_REUSED_OR_MISMATCHED, state);
    }

    /**
     * Proves that a matching process whose start time equals the recorded one is verified.
     */
    @Test
    void evaluatesLiveVerifiedWhenProcessStartTimeMatches() {
        ProcessInspector mockInspector = _ -> Optional.of(new ProcessInspector.ProcessDetails(1234L,
                "C:\\jdk\\bin\\java.exe",
                "java -jar SynesisMcpServer.jar",
                true,
                100L));

        ProcessEvidenceState state = mockInspector.evaluateEvidence(1234L, "java", "SynesisMcpServer",
                100L);
        assertEquals(ProcessEvidenceState.LIVE_VERIFIED, state);
    }
}
