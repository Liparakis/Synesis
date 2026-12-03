package org.synesis.cli.command.status;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.synesis.workspace.transport.control.ProjectStatus;

/**
 * Proves a lane nobody continued reads differently from a slow one: the status says how long it has been held and how many lanes wait
 * on it, on the screen and in the porcelain lines.
 */
final class StatusLinesHeldLaneTest {

    /**
     * The moment the status is drawn.
     */
    private static final Instant NOW = Instant.parse("2026-12-03T12:00:00Z");

    /**
     * When the held agent became suspended: forty minutes before {@link #NOW}.
     */
    private static final Instant HELD_SINCE = NOW.minus(Duration.ofMinutes(40));

    /**
     * A held agent's line says how long it has waited for another agent and how many lanes are bound to its contract.
     */
    @Test
    void theScreenSaysHowLongALaneWasHeldAndWhoWaitsOnIt() {
        var lines = StatusLines.screen(status(), NOW);

        assertTrue(lines.stream().anyMatch(line -> line.strip().equals("held 40 min, not continued by another agent, 2 lanes wait on its contract")), lines::toString);
    }

    /**
     * The porcelain line carries the same facts as two new keys, before the free-text lane goal that stays last.
     */
    @Test
    void thePorcelainLineCarriesTheHeldTimeAndTheBoundLanes() {
        var lines = StatusLines.porcelain(status());

        assertTrue(lines.contains("STATUS_AGENT=agt_held PROVIDER=claude STATE=RECOVERY_HELD ROLE=producer FILES=src/session.ts WAITING_ON= HELD_SINCE=" + HELD_SINCE
                + " BOUND_LANES=2 LANE=Write the session module"), lines::toString);
    }

    /**
     * Builds a status of one held agent with two lanes bound to its contract.
     *
     * @return the status
     */
    private static ProjectStatus status() {
        var held = new ProjectStatus.Agent("agt_held", "claude", "RECOVERY_HELD", "Write the session module", "producer", List.of("src/session.ts"), List.of(),
                Optional.of(HELD_SINCE), 2);
        return new ProjectStatus("project", "Demo", false, "", "", false, List.of(held), List.of(), List.of());
    }
}
