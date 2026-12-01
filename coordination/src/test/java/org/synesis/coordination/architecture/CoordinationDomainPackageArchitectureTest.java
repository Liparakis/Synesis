package org.synesis.coordination.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

/**
 * Verifies that coordination domain ownership remains responsibility-based.
 */
final class CoordinationDomainPackageArchitectureTest {

    // region Constants

    /**
     * The approved responsibility packages directly below the coordination domain package.
     */
    private static final Set<String> RESPONSIBILITIES = Set.of("capability",
            "collaboration",
            "command",
            "contract",
            "membership",
            "trash",
            "conversation",
            "integration",
            "operator",
            "identity",
            "ownership",
            "policy",
            "prediction",
            "speculation",
            "task");

    // endregion

    // region Tests

    /**
     * The domain package holds no source files itself, only responsibility packages.
     */
    @Test
    void domainHasNoFlatProductionTypes() throws Exception {
        var domain = Path.of("src/main/java/org/synesis/coordination/domain");
        try (Stream<Path> files = Files.list(domain)) {
            assertTrue(files.noneMatch(path -> path.toString().endsWith(".java")),
                    "coordination domain must not regain a flat package");
        }
    }

    /**
     * The directories under the domain package are exactly the approved responsibility packages.
     */
    @Test
    void approvedResponsibilityPackagesExist() throws Exception {
        var domain = Path.of("src/main/java/org/synesis/coordination/domain");
        Set<String> packages;
        try (Stream<Path> paths = Files.list(domain)) {
            packages = paths.filter(Files::isDirectory).map(path -> path.getFileName().toString())
                    .collect(Collectors.toSet());
        }
        assertEquals(RESPONSIBILITIES, packages);
    }

    // endregion
}
