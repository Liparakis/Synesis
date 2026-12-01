package org.synesis.workspace.application.collaboration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Pins the identifiers {@link WorkspaceCollaborationService} derives deterministically, because
 * they are persisted in events and must be reproduced by every later run.
 */
class DerivedIdentifierTest {

    // region Constants

    /**
     * The identifier of the lane that recovery continues.
     */
    private static final UUID SOURCE_INTENT = UUID.fromString("00000000-0000-4000-8000-000000000001");

    // endregion

    // region Tests

    /**
     * A participant handle is a fixed prefix plus the name-based UUID of the connection instance.
     */
    @Test
    void participantHandleIsAgtPlusNameUuidOfTheConnectionInstance() {
        assertEquals(
                "agt_0c5c52b9-9b16-3b31-8d40-8dcd55006804",
                WorkspaceCollaborationService.participantHandle("connection-1"));
    }

    /**
     * A connection UUID is the name-based UUID of the connection instance.
     */
    @Test
    void connectionUuidIsTheNameUuidOfTheConnectionInstance() {
        assertEquals(
                UUID.fromString("0c5c52b9-9b16-3b31-8d40-8dcd55006804"),
                LaneIdentities.connectionUuid("connection-1"));
    }

    /**
     * A session's lane identifier is the name-based UUID of the provider and the session.
     */
    @Test
    void sessionIntentIdIsNameUuidOfProviderColonSession() {
        assertEquals(
                UUID.fromString("2968f4a9-dc86-3785-b281-59b12e69b8d6"),
                LaneIdentities.sessionIntentId("codex", "session-1"));
    }

    /**
     * The default work group identifier is the name-based UUID of the project and the computer.
     */
    @Test
    void defaultWorkGroupIdIsNameUuidOfTheProjectAndTheComputer() {
        assertEquals(
                UUID.nameUUIDFromBytes(
                        "default-work-group:00000000-0000-4000-8000-00000000000a:sl1-a"
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                WorkIntentAnnouncement.defaultWorkGroupId(
                        UUID.fromString("00000000-0000-4000-8000-00000000000a"), "sl1-a"));
    }

    /**
     * s5-run6: the PC and the VM, apart, each opened "the" default group of the project; the PC
     * completed it, and the VM's held lane in it could never be continued.
     */
    @Test
    void twoComputersApartNeverOpenTheSameDefaultWorkGroup() {
        var project = UUID.fromString("00000000-0000-4000-8000-00000000000a");
        assertNotEquals(
                WorkIntentAnnouncement.defaultWorkGroupId(project, "sl1-80ed"),
                WorkIntentAnnouncement.defaultWorkGroupId(project, "sl1-5479"));
    }

    /**
     * A repair join lane identifier is the name-based UUID of the repaired lane and the session.
     */
    @Test
    void repairJoinIntentIdIsNameUuidOfRepairIntentAndSession() {
        assertEquals(
                UUID.fromString("d484c4dd-4bd0-392b-bd44-60aff76084fe"),
                WorkIntentAnnouncement.repairJoinIntentId(
                        UUID.fromString("00000000-0000-4000-8000-00000000000b"), "session-1"));
    }

    /**
     * A review validation event identifier is the name-based UUID of the grant and the snapshot.
     */
    @Test
    void reviewValidationEventId() {
        assertEquals(
                UUID.fromString("47d642f9-a14b-3d46-ae0e-166e3e681ac6"),
                ReviewValidationService.validationEventId(
                        UUID.fromString("00000000-0000-4000-8000-00000000000d"), "snap-1"));
    }

    /**
     * A recovery continuation lane identifier is the name-based UUID of the source lane, the target participant and the
     * epoch.
     */
    @Test
    void recoveryContinuationIntentId() {
        assertEquals(
                UUID.fromString("7761a2fa-b5ff-3884-b088-dd4dd993ac8e"),
                WorkspaceCollaborationService.recoveryContinuationIntentId(SOURCE_INTENT, "agt_target", 4L));
    }

    /**
     * A recovery continuation grant identifier is the name-based UUID of the source lane, the target participant and
     * the epoch.
     */
    @Test
    void recoveryContinuationGrantId() {
        assertEquals(
                UUID.fromString("d286baa2-83a9-366e-b5e7-824dade0afec"),
                WorkspaceCollaborationService.recoveryContinuationGrantId(SOURCE_INTENT, "agt_target", 4L));
    }

    // endregion
}
