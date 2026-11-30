package org.synesis.workspace.lifecycle.lease;

import java.time.Clock;
import java.time.Duration;
import java.util.Objects;

/**
 * Configurable policy thresholds and clock reference for provider-session leases.
 *
 * <p>A lease whose process is gone is only suspected stale until the abandonment grace period has passed since its
 * last heartbeat; only then may its work be recovered, so a process restarting on the same connection keeps it.</p>
 *
 * @since 1.0
 */
@SuppressWarnings("ClassCanBeRecord")
public final class SessionLeasePolicy {

    // region Constants

    /**
     * Default interval between heartbeats.
     */
    private static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofSeconds(30);

    /**
     * Default heartbeat age after which a live session is suspected stale.
     */
    private static final Duration DEFAULT_STALE_THRESHOLD = Duration.ofMinutes(2);

    /**
     * Default heartbeat age after which a session whose process is gone may be recovered.
     */
    private static final Duration DEFAULT_GRACE_PERIOD = Duration.ofMinutes(5);

    // region Fields

    /**
     * Clock every lease time is read from.
     */
    private final Clock clock;

    /**
     * Recommended heartbeat renewal interval.
     */
    private final Duration heartbeatInterval;

    /**
     * Heartbeat age after which a session is suspected stale.
     */
    private final Duration suspectedStaleThreshold;

    /**
     * Heartbeat age after which an abandoned session may be recovered.
     */
    private final Duration abandonmentGracePeriod;

    // region Constructors

    /**
     * Creates a lease policy with system UTC clock and default duration thresholds.
     */
    public SessionLeasePolicy() {
        this(Clock.systemUTC(), DEFAULT_HEARTBEAT_INTERVAL, DEFAULT_STALE_THRESHOLD, DEFAULT_GRACE_PERIOD);
    }

    /**
     * Creates a lease policy with explicit clock and thresholds.
     *
     * @param clock                   clock source
     * @param heartbeatInterval       recommended heartbeat renewal interval
     * @param suspectedStaleThreshold elapsed time after heartbeat when session becomes suspected
     *                                stale
     * @param abandonmentGracePeriod  elapsed time after heartbeat when session becomes abandonment
     *                                eligible
     */
    public SessionLeasePolicy(Clock clock, Duration heartbeatInterval, Duration suspectedStaleThreshold, Duration abandonmentGracePeriod) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.heartbeatInterval = Objects.requireNonNull(heartbeatInterval, "heartbeatInterval");
        this.suspectedStaleThreshold = Objects.requireNonNull(suspectedStaleThreshold, "suspectedStaleThreshold");
        this.abandonmentGracePeriod = Objects.requireNonNull(abandonmentGracePeriod, "abandonmentGracePeriod");
    }

    // region Accessors

    /**
     * Returns the clock reference.
     *
     * @return clock
     */
    @SuppressWarnings("unused")
    public Clock clock() {
        return clock;
    }

    /**
     * Returns current instant from clock.
     *
     * @return current instant
     */
    long nowMillis() {
        return clock.millis();
    }

    /**
     * Returns heartbeat renewal interval.
     *
     * @return duration
     */
    Duration heartbeatInterval() {
        return heartbeatInterval;
    }

    /**
     * Returns suspected stale threshold.
     *
     * @return duration
     */
    Duration suspectedStaleThreshold() {
        return suspectedStaleThreshold;
    }

    /**
     * Returns abandonment grace period.
     *
     * @return duration
     */
    Duration abandonmentGracePeriod() {
        return abandonmentGracePeriod;
    }
}
