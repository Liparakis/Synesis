package org.synesis.workspace.lifecycle.lease;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;
import org.synesis.workspace.infrastructure.process.ProcessInspector;

/**
 * Exercises stale-lease detection and bounded grace-period behavior.
 */
class StaleAndGraceTest {

    @Test
    void evaluatesSuspectedStaleAndRecoveryEligibleStates() {
        long start = System.currentTimeMillis();
        SessionProcessIdentity identity = new SessionProcessIdentity(99999L,
                "java",
                "java -jar synesis.jar",
                start,
                "nonce123");
        SessionLeaseRecord record = new SessionLeaseRecord(
                1, "proj-1", "codex", "conn-1", "w-1", "s-1",
                identity, "0.1.0-SNAPSHOT", start, start, SessionLeaseState.ACTIVE
        );

        // Process missing, heartbeat recent -> SUSPECTED_STALE
        ProcessInspector deadInspector = _ -> java.util.Optional.empty();
        SessionLeaseService service = new SessionLeaseService(new SessionLeaseStore(), deadInspector);

        Clock clockStale = Clock.fixed(Instant.ofEpochMilli(start + 180000L),
                ZoneId.of("UTC")); // 3 min later
        SessionLeasePolicy policyStale = new SessionLeasePolicy(clockStale,
                Duration.ofSeconds(30),
                Duration.ofMinutes(2),
                Duration.ofMinutes(5));

        SessionLeaseState state1 = service.evaluateLiveness(record, policyStale);
        assertEquals(SessionLeaseState.SUSPECTED_STALE, state1);
        assertEquals(start + Duration.ofMinutes(5).toMillis(),
                service.recoveryDeadlineEpochMillis(record, policyStale).orElseThrow());

        // Process missing, heartbeat beyond grace period (6 min) -> RECOVERY_ELIGIBLE
        Clock clockGrace = Clock.fixed(Instant.ofEpochMilli(start + 360000L),
                ZoneId.of("UTC")); // 6 min later
        SessionLeasePolicy policyGrace = new SessionLeasePolicy(clockGrace,
                Duration.ofSeconds(30),
                Duration.ofMinutes(2),
                Duration.ofMinutes(5));

        SessionLeaseState state2 = service.evaluateLiveness(record, policyGrace);
        assertEquals(SessionLeaseState.RECOVERY_ELIGIBLE, state2);
        assertTrue(service.recoveryDeadlineEpochMillis(record, policyGrace).isEmpty());
    }

    @Test
    void treatsMatchingPidAndCommandWithDifferentStartTimeAsAmbiguous() {
        long start = System.currentTimeMillis();
        SessionProcessIdentity identity = new SessionProcessIdentity(99999L,
                "java",
                "java -jar synesis.jar",
                start,
                "nonce-reused-pid");
        SessionLeaseRecord record = new SessionLeaseRecord(
                1, "proj-1", "codex", "conn-reused-pid", "w-1", "s-1",
                identity, "0.1.0-SNAPSHOT", start, start, SessionLeaseState.ACTIVE
        );
        ProcessInspector reusedPidInspector = _ -> java.util.Optional.of(
                new ProcessInspector.ProcessDetails(99999L, "java", "java -jar synesis.jar", true,
                        start + 1));
        SessionLeaseService service = new SessionLeaseService(new SessionLeaseStore(),
                reusedPidInspector);
        SessionLeasePolicy policy = new SessionLeasePolicy(
                Clock.fixed(Instant.ofEpochMilli(start + Duration.ofMinutes(10).toMillis()),
                        ZoneId.of("UTC")),
                Duration.ofSeconds(30), Duration.ofMinutes(2), Duration.ofMinutes(5));

        assertEquals(SessionLeaseState.AMBIGUOUS, service.evaluateLiveness(record, policy));
    }
}
