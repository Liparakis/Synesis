package org.synesis.workspace.transport.control;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import org.synesis.link.onboarding.OnboardingEvent;

/**
 * Bounded in-process event fan-out for safe onboarding lifecycle facts.
 *
 * <p>Secret-bearing share-link values are intentionally discarded before an event enters a subscriber queue: only the
 * types listed in {@link #safeValue} keep their value. A slow subscriber is marked for refresh instead of causing the
 * publisher to block or retaining unbounded state.
 */
public final class ControlPlaneEventHub {

    // region Constants

    /**
     * Events one subscriber may have queued before it is marked for refresh.
     */
    private static final int QUEUE_CAPACITY = 256;

    // endregion

    // region Fields

    /**
     * The sequence stamped on each published event.
     */
    private final AtomicLong sequence = new AtomicLong();

    /**
     * The open subscriptions.
     */
    private final CopyOnWriteArrayList<Subscription> subscribers = new CopyOnWriteArrayList<>();

    // endregion

    // region Constructors

    /**
     * Creates an empty bounded event hub.
     */
    public ControlPlaneEventHub() {
    }

    // endregion

    // region Public methods

    /**
     * Publishes one onboarding fact after redacting secret-bearing values.
     *
     * @param event onboarding event
     */
    public void publish(OnboardingEvent event) {
        var safe = new Event(sequence.incrementAndGet(), event.type(), safeValue(event));
        subscribers.forEach(subscription -> subscription.offer(safe));
    }

    // endregion

    // region Package methods

    /**
     * Opens a bounded live subscription.
     *
     * @return event subscription
     */
    Subscription subscribe() {
        var subscription = new Subscription(new ArrayBlockingQueue<>(QUEUE_CAPACITY), subscribers);
        subscribers.add(subscription);
        return subscription;
    }

    // endregion

    // region Redaction

    /**
     * Keeps an event's value only for the types whose value is known to hold no secret; every other value, share and
     * answer links among them, is dropped.
     *
     * @param event the event
     * @return the value, or the empty string
     */
    private static String safeValue(OnboardingEvent event) {
        return switch (event.type()) {
            case CANDIDATES_GATHERED, PATH_SELECTED, WORK_RESULT, NODE_ID, PEER_IDENTITY_VERIFIED, LIVENESS -> event.value();
            default -> "";
        };
    }

    // endregion

    // region Types

    /**
     * Closeable bounded event subscription.
     */
    static final class Subscription implements AutoCloseable {

        /**
         * The events not yet polled.
         */
        private final ArrayBlockingQueue<Event> queue;

        /**
         * The hub's subscription list, which this one leaves when closed.
         */
        private final CopyOnWriteArrayList<Subscription> owners;

        /**
         * Set once an event was dropped because the queue was full.
         */
        private volatile boolean overflowed;

        /**
         * Creates a subscription.
         *
         * @param queue  the bounded queue
         * @param owners the hub's subscription list
         */
        private Subscription(ArrayBlockingQueue<Event> queue, CopyOnWriteArrayList<Subscription> owners) {
            this.queue = queue;
            this.owners = owners;
        }

        /**
         * Queues an event, or marks the subscription for refresh when the queue is full.
         *
         * @param event the event
         */
        private void offer(Event event) {
            if (!queue.offer(event)) {
                overflowed = true;
            }
        }

        /**
         * Polls one already-queued event.
         *
         * @return event, or {@code null} when no event is queued
         */
        Event poll() {
            return queue.poll();
        }

        /**
         * Returns whether the subscriber must refresh its snapshot.
         *
         * @return true when an event was dropped due to backpressure
         */
        boolean overflowed() {
            return overflowed;
        }

        /**
         * Removes this subscription from the fan-out.
         */
        @Override
        public void close() {
            owners.remove(this);
        }
    }

    // endregion
}
