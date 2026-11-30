package org.synesis.cli.command.coordination;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.synesis.coordination.application.MembershipService;
import org.synesis.coordination.replication.MembershipView;

import org.synesis.workspace.transport.control.LinkRuntimeOwner;

/**
 * Keeps this computer linked to every other member it can reach (ADR-0098 step 6, "Links"; designer item 13): it
 * hosts its member card and publishes it in the log, and dials the card of each member it holds no session with.
 *
 * <p>Of two members, the one with the lower node ID dials first, so a pair does not open two sessions at once; the
 * other dials too once it has had no session with that member for {@value #FALLBACK_SECONDS} seconds, so a member
 * that cannot be reached in one direction is still linked in the other. A dial redials on its own afterwards, for as
 * long as the member is one.</p>
 */
final class MemberLinks implements AutoCloseable {

    // region Constants

    /**
     * How long a member waits without a session before it dials a member that should have dialed it.
     */
    static final long FALLBACK_SECONDS = 60;

    /**
     * Time between checks of the sessions.
     */
    private static final long INTERVAL_SECONDS = 15;

    /**
     * Where a failed check is reported.
     */
    private static final System.Logger LOG = System.getLogger(MemberLinks.class.getName());

    // endregion

    // region Fields

    /**
     * The owner of this computer's Link sessions.
     */
    private final LinkRuntimeOwner owner;

    /**
     * The members the log names.
     */
    private final MembershipView view;

    /**
     * Publishes this member's card in the log.
     */
    private final MembershipService membership;

    /**
     * This computer's node ID.
     */
    private final String self;

    /**
     * When each member was first seen without a session, by node ID.
     */
    private final Map<String, Long> missingSince = new ConcurrentHashMap<>();

    /**
     * The one thread that runs the checks.
     */
    private final ScheduledExecutorService runner = Executors.newSingleThreadScheduledExecutor(runnable -> {
        var thread = new Thread(runnable, "synesis-member-links");
        thread.setDaemon(true);
        return thread;
    });

    // endregion

    // region Constructors

    /**
     * Creates the link checks of this member.
     *
     * @param owner the owner of this computer's Link sessions
     * @param view the members the log names
     * @param membership publishes this member's card in the log
     * @param self this computer's node ID
     */
    MemberLinks(LinkRuntimeOwner owner, MembershipView view, MembershipService membership, String self) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.view = Objects.requireNonNull(view, "view");
        this.membership = Objects.requireNonNull(membership, "membership");
        this.self = Objects.requireNonNull(self, "self");
    }

    // endregion

    // region Public methods

    /**
     * Stops the checks.
     */
    @Override
    public void close() {
        runner.shutdownNow();
    }

    // endregion

    // region Package methods

    /**
     * Starts looking now and every {@value #INTERVAL_SECONDS} seconds.
     *
     * @return this
     */
    MemberLinks start() {
        runner.scheduleWithFixedDelay(this::tick, 0, INTERVAL_SECONDS, TimeUnit.SECONDS);
        return this;
    }

    /**
     * One look: publish this computer's card, dial the others'. Nothing here throws out.
     */
    void tick() {
        try {
            if (!view.belongs()) {
                return;
            }
            membership.publishCard(owner.hostCard());
            long now = System.nanoTime();
            view.cards().forEach((node, card) -> {
                if (node.equals(self) || owner.connectedTo(node)) {
                    missingSince.remove(node);
                    return;
                }
                long since = missingSince.computeIfAbsent(node, ignored -> now);
                if (self.compareTo(node) < 0 || now - since > Duration.ofSeconds(FALLBACK_SECONDS).toNanos()) {
                    owner.dialCard(node, card);
                }
            });
        } catch (Exception failure) {
            LOG.log(System.Logger.Level.WARNING, "The members could not all be linked; the next look tries again.", failure);
        }
    }

    // endregion
}
