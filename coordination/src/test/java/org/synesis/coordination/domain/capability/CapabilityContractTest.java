package org.synesis.coordination.domain.capability;


import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Exercises capability contract bounds, encoding, and compatibility.
 */
class CapabilityContractTest {

    // region Constants

    /**
     * The inputs text of the example product-lookup contract.
     */
    private static final String PRODUCT_INPUT = "UUID productId";

    /**
     * The output text of the example product-lookup contract.
     */
    private static final String PRODUCT_OUTPUT = "Optional<Product>";

    /**
     * A required behavior of the example contract.
     */
    private static final String EXACT_MATCH_BEHAVIOR = "Return exact matching product";

    /**
     * An acceptance test of the example contract.
     */
    private static final String EXISTING_PRODUCT_TEST = "existing product returned";

    // endregion

    // region Tests

    /**
     * A contract within bounds exposes its inputs, output, behaviors and acceptance tests unchanged.
     */
    @Test
    void acceptsValidBoundedContract() {
        var contract = new CapabilityContract(PRODUCT_INPUT,
                PRODUCT_OUTPUT,
                List.of(EXACT_MATCH_BEHAVIOR, "Return empty when missing"),
                List.of(EXISTING_PRODUCT_TEST, "missing product returns empty"));

        assertEquals(PRODUCT_INPUT, contract.inputs());
        assertEquals(PRODUCT_OUTPUT, contract.output());
        assertEquals(2, contract.requiredBehavior().size());
        assertEquals(2, contract.acceptanceTests().size());
    }

    /**
     * Contracts with the same content are equivalent, one with different inputs is not, and nothing is equivalent to
     * null.
     */
    @Test
    void testsContractEquivalence() {
        var c1 = new CapabilityContract(PRODUCT_INPUT,
                PRODUCT_OUTPUT,
                List.of(EXACT_MATCH_BEHAVIOR),
                List.of(EXISTING_PRODUCT_TEST));
        var c2 = new CapabilityContract(PRODUCT_INPUT,
                PRODUCT_OUTPUT,
                List.of(EXACT_MATCH_BEHAVIOR),
                List.of(EXISTING_PRODUCT_TEST));
        var c3 = new CapabilityContract("String productId",
                PRODUCT_OUTPUT,
                List.of(EXACT_MATCH_BEHAVIOR),
                List.of(EXISTING_PRODUCT_TEST));

        assertTrue(c1.isEquivalent(c2));
        assertFalse(c1.isEquivalent(c3));
        assertFalse(c1.isEquivalent(null));
    }

    /**
     * A blank inputs text or a blank output text is refused.
     */
    @Test
    void rejectsBlankInputsOrOutput() {
        assertThrows(IllegalArgumentException.class,
                () -> new CapabilityContract("", PRODUCT_OUTPUT, List.of(), List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new CapabilityContract(PRODUCT_INPUT, "   ", List.of(), List.of()));
    }

    /**
     * An inputs text of 2001 characters is refused.
     */
    @Test
    void rejectsOversizedInputsOrOutput() {
        var longText = "a".repeat(2001);
        assertThrows(IllegalArgumentException.class,
                () -> new CapabilityContract(longText, PRODUCT_OUTPUT, List.of(), List.of()));
    }

    /**
     * A behavior list of 17 items is refused.
     */
    @Test
    void rejectsTooManyListItems() {
        List<String> items = Collections.nCopies(17, "item");
        assertThrows(IllegalArgumentException.class,
                () -> new CapabilityContract("UUID id", "Optional<P>", items, List.of()));
    }

    // endregion
}
