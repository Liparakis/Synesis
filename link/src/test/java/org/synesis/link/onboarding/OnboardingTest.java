package org.synesis.link.onboarding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Verifies the Link onboarding faÃ§ade event and failure boundary.
 */
final class OnboardingTest {

    /**
     * Proves that showing the identity reports that it was created, then its node ID, which carries the sl1- prefix.
     */
    @Test
    void identityShowEmitsTypedIdentityFacts() throws Exception {
        Path profile = Files.createTempDirectory("synesis-onboarding");
        List<OnboardingEvent> events = new ArrayList<>();
        String nodeId = new Onboarding(profile, events::add).showIdentity();
        assertTrue(nodeId.startsWith("sl1-"));
        assertEquals(OnboardingEventType.IDENTITY_CREATED, events.get(0).type());
        assertEquals(OnboardingEventType.NODE_ID, events.get(1).type());
        assertEquals(nodeId, events.get(1).value());
    }

    /**
     * Proves that joining with an invalid invitation fails as an invalid invitation and the error message does not
     * contain the link.
     */
    @Test
    void invalidJoinIsClassifiedWithoutEchoingTheLink() throws Exception {
        Path profile = Files.createTempDirectory("synesis-onboarding");
        String link = "synesis://join/not-a-valid-invitation";
        OnboardingFailure failure = org.junit.jupiter.api.Assertions.assertThrows(OnboardingFailure.class, () -> new Onboarding(profile, _ -> {
        }).join(link));
        assertEquals(OnboardingFailureCode.INVITE_INVALID, failure.code());
        assertFalse(failure.getMessage().contains(link));
    }
}
