package org.synesis.projectrecord.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.synesis.link.identity.NodeIdentity;

/**
 * Exercises project-constraint creation, extraction, scope matching and supersession rules.
 */
final class ProjectConstraintTest {

    /**
     * A created constraint verifies, extracts with its effect and scope, and matches only that scope.
     *
     * @throws Exception if signing fails
     */
    @Test
    void typedConstraintCreationAndExtraction() throws Exception {
        var signer = NodeIdentity.generate();
        var record = ProjectConstraint.createTypedRecord(UUID.randomUUID(), UUID.randomUUID(), signer.nodeId(), ProjectConstraint.Effect.BLOCK, "src/protocol/**", "Lock protocol wire format",
                "Protocol formats frozen.", signer);

        assertTrue(record.verify());
        assertEquals(DecisionRecord.RecordType.PROJECT_CONSTRAINT, record.recordType());

        var constraint = ProjectConstraint.fromRecord(record);
        assertNotNull(constraint);
        assertEquals(ProjectConstraint.Effect.BLOCK, constraint.effect());
        assertEquals(ProjectConstraint.ConstraintStatus.ACTIVE, constraint.status());
        assertEquals(List.of("src/protocol/**"), constraint.scopes());

        assertTrue(constraint.appliesTo("src/protocol/RecordMessage.java"));
        assertFalse(constraint.appliesTo("src/ui/Component.java"));
    }

    /**
     * An ordinary decision record never becomes a constraint, whatever it says.
     *
     * @throws Exception if decoding fails
     */
    @Test
    void ordinaryDecisionIsNotTreatedAsConstraint() throws Exception {
        var decision = DecisionRecord.decode(HexFormat.of().parseHex(DecisionRecordWireTest.DECISION));

        assertEquals(DecisionRecord.RecordType.DECISION, decision.recordType());
        assertNull(ProjectConstraint.fromRecord(decision));
    }

    /**
     * A constraint cannot supersede itself.
     */
    @Test
    void rejectsSelfSupersession() {
        var id = UUID.randomUUID();
        assertThrows(IllegalArgumentException.class,
                () -> new ProjectConstraint(id, "Title", "Rat", ProjectConstraint.ConstraintStatus.ACTIVE, ProjectConstraint.Effect.BLOCK, List.of("src/**"), List.of(id)));
    }
}
