package org.synesis.link.overlay;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.UUID;

/**
 * Bounded expiring duplicate guard for hop-local logical frames.
 *
 * <p>A frame is the same frame when its project, message ID and inner-record digest match. Entries are kept in the
 * order they were recorded, each with an expiry a fixed lifetime later, so the oldest entry always expires first:
 * pruning stops at the first live entry instead of scanning the whole guard on every frame. When the guard is full,
 * the oldest entry is forgotten.</p>
 */
public final class OverlayDuplicateGuard {

    // region Constants

    /**
     * How long a frame is remembered when no lifetime is given.
     */
    private static final Duration DEFAULT_LIFETIME = Duration.ofMinutes(10);

    // endregion

    // region Fields

    /**
     * The most frame keys remembered at once.
     */
    private final int maxEntries;

    /**
     * How long one frame key is remembered.
     */
    private final Duration lifetime;

    /**
     * Remembered frame keys and their expiry, oldest first.
     */
    private final LinkedHashMap<Key, Instant> entries = new LinkedHashMap<>();

    // endregion

    // region Constructors

    /**
     * Creates a duplicate guard with a bounded 10-minute cache.
     *
     * @param maxEntries maximum remembered frame keys
     * @throws IllegalArgumentException when {@code maxEntries} is not positive
     */
    public OverlayDuplicateGuard(int maxEntries) {
        this(maxEntries, DEFAULT_LIFETIME);
    }

    /**
     * Creates a duplicate guard.
     *
     * @param maxEntries maximum remembered frame keys
     * @param lifetime   duration for one remembered key
     * @throws IllegalArgumentException when {@code maxEntries} or {@code lifetime} is not positive
     */
    public OverlayDuplicateGuard(int maxEntries, Duration lifetime) {
        if (maxEntries < 1) {
            throw new IllegalArgumentException("duplicate guard bound must be positive");
        }

        Objects.requireNonNull(lifetime, "lifetime");
        if (lifetime.isZero() || lifetime.isNegative()) {
            throw new IllegalArgumentException("duplicate guard lifetime must be positive");
        }

        this.maxEntries = maxEntries;
        this.lifetime = lifetime;
    }

    // endregion

    // region Public methods

    /**
     * Returns the number of remembered frame keys.
     *
     * @return retained entry count
     */
    public synchronized int size() {
        return entries.size();
    }

    // endregion

    // region Package-private

    /**
     * Records a frame if it has not been seen during the bounded lifetime.
     *
     * @param frame forwarding frame
     * @param now   current time
     * @return true for a first observation, false for a duplicate
     */
    synchronized boolean firstSeen(OverlayForwardingFrame frame, Instant now) {
        Objects.requireNonNull(frame, "frame");
        Objects.requireNonNull(now, "now");
        pruneExpired(now);
        var key = new Key(frame.projectId(), frame.messageId(), OverlayCodecSupport.sha256(frame.innerRecord()));
        var expiry = entries.get(key);
        // The expiry is checked here as well, because a clock that steps back can leave expired entries behind the head
        if (expiry != null && expiry.isAfter(now)) {
            return false;
        }

        // Removed first so the key moves to the end and the map stays in expiry order
        entries.remove(key);
        entries.put(key, expiryAt(now));
        while (entries.size() > maxEntries) {
            entries.pollFirstEntry();
        }
        return true;
    }

    // endregion

    // region Private helpers

    /**
     * Forgets expired entries from the oldest end, stopping at the first live one.
     *
     * @param now current time
     */
    private void pruneExpired(Instant now) {
        var iterator = entries.values().iterator();
        while (iterator.hasNext() && !iterator.next().isAfter(now)) {
            iterator.remove();
        }
    }

    /**
     * Returns when a key recorded now expires, saturating at {@link Instant#MAX}.
     *
     * @param now current time
     * @return the expiry
     */
    private Instant expiryAt(Instant now) {
        try {
            return now.plus(lifetime);
        } catch (RuntimeException overflow) {
            return Instant.MAX;
        }
    }

    /**
     * The identity of one logical frame.
     *
     * @param projectId project namespace
     * @param messageId logical message ID
     * @param digest    SHA-256 of the inner record, compared by content
     */
    private record Key(UUID projectId, UUID messageId, byte[] digest) {

        /**
         * Copies the digest so the key cannot change while it is in the map.
         */
        private Key {
            digest = digest.clone();
        }

        /**
         * Compares by project, message ID and digest content.
         *
         * @param other the other object
         * @return whether it names the same frame
         */
        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && projectId.equals(key.projectId) && messageId.equals(key.messageId) && Arrays.equals(digest, key.digest);
        }

        /**
         * Hashes by project, message ID and digest content.
         *
         * @return the hash
         */
        @Override
        public int hashCode() {
            return 31 * (31 * projectId.hashCode() + messageId.hashCode()) + Arrays.hashCode(digest);
        }
    }

    // endregion
}
