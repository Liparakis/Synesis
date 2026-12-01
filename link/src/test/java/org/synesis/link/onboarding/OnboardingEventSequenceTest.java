package org.synesis.link.onboarding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Pins the order of {@link OnboardingEventType}s that onboarding emits.
 */
@Timeout(120)
final class OnboardingEventSequenceTest {

    // region Constants

    /**
     * The host prepared.
     */
    private static final List<OnboardingEventType> HOST_PREPARED = List.of(OnboardingEventType.IDENTITY_CREATED,
            OnboardingEventType.SESSION_CREATED,
            OnboardingEventType.LISTENER_READY,
            OnboardingEventType.CANDIDATES_GATHERED,
            OnboardingEventType.DESCRIPTOR_CREATED,
            OnboardingEventType.INVITE_CREATED,
            OnboardingEventType.SHARE_LINK);

    /**
     * The session facts.
     */
    private static final List<OnboardingEventType> SESSION_FACTS = List.of(OnboardingEventType.PEER_CONNECTED, OnboardingEventType.PEER_IDENTITY_VERIFIED, OnboardingEventType.CONTROL_READY, OnboardingEventType.LIVENESS);

    // endregion

    // region Fields

    /**
     * The host events.
     */
    private final List<OnboardingEvent> hostEvents = new CopyOnWriteArrayList<>();

    /**
     * The join events.
     */
    private final List<OnboardingEvent> joinEvents = new CopyOnWriteArrayList<>();

    // endregion

    // region Tests

    /**
     * Proves that a compact host and a joiner each report their events in the documented order, from preparing the
     * invitation to closing the session.
     */
    @Test
    void compactHostAndJoinEmitTheirEventsInOrder() throws Exception {
        Onboarding host = onboarding(hostEvents);
        CompletableFuture<Void> hostDone = CompletableFuture.runAsync(() -> {
            try (Onboarding.PreparedHost prepared = host.createCompactInvitation(null)) {
                prepared.awaitConnection();
            } catch (OnboardingFailure failure) {
                throw new IllegalStateException(failure);
            }
        });
        String link = awaitShareLink();
        assertNotNull(link);
        try (Onboarding.PreparedJoin join = onboarding(joinEvents).importInvitation(link, null, _ -> {
        })) {
            join.connect();
        }
        hostDone.get(60, TimeUnit.SECONDS);

        assertEquals(sequence(List.of(HOST_PREPARED, List.of(OnboardingEventType.DESCRIPTORS_EXCHANGED), SESSION_FACTS, List.of(OnboardingEventType.SESSION_CLOSED))), types(hostEvents));
        assertEquals(sequence(List.of(List.of(OnboardingEventType.INVITE_PARSED,
                OnboardingEventType.INVITE_VERIFIED,
                OnboardingEventType.IDENTITY_CREATED,
                OnboardingEventType.HOST_IDENTITY_PINNED,
                OnboardingEventType.LOCAL_DESCRIPTOR_CREATED,
                OnboardingEventType.CANDIDATES_GATHERED,
                OnboardingEventType.ANSWER_LINK,
                OnboardingEventType.TRAVERSAL_STARTED,
                OnboardingEventType.DESCRIPTORS_EXCHANGED,
                OnboardingEventType.PATH_SELECTED), SESSION_FACTS, List.of(OnboardingEventType.SESSION_CLOSED))), types(joinEvents));
    }

    // endregion

    // region Helpers

    /**
     * Returns the onboarding.
     */
    private static Onboarding onboarding(List<OnboardingEvent> events) throws Exception {
        return new Onboarding(Files.createTempDirectory("synesis-event-sequence"), events::add);
    }

    /**
     * Awaits the share link.
     */
    private String awaitShareLink() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            for (OnboardingEvent event : hostEvents) {
                if (event.type() == OnboardingEventType.SHARE_LINK) {
                    return event.value();
                }
            }
            Thread.sleep(20);
        }
        return null;
    }

    /**
     * Returns the types.
     */
    private static List<OnboardingEventType> types(List<OnboardingEvent> events) {
        return events.stream().map(OnboardingEvent::type).toList();
    }

    /**
     * Returns the sequence.
     */
    private static List<OnboardingEventType> sequence(List<List<OnboardingEventType>> parts) {
        return parts.stream().flatMap(List::stream).toList();
    }

    // endregion
}
