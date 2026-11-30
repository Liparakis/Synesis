package org.synesis.projectrecord.guardrail;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Exercises deterministic path-scope matching and traversal rejection.
 */
final class ScopeMatcherTest {

    /**
     * Backslashes become slashes, and empty and {@code .} segments disappear.
     */
    @Test
    void normalizesPathSeparatorsAndDots() {
        assertEquals("src/protocol/RecordMessage.java", ScopeMatcher.normalizePath("src\\protocol\\RecordMessage.java"));
        assertEquals("src/protocol/RecordMessage.java", ScopeMatcher.normalizePath("./src//protocol/./RecordMessage.java"));
        assertEquals("src/protocol/RecordMessage.java", ScopeMatcher.normalizePath("src///protocol/RecordMessage.java"));
        assertEquals("file.java", ScopeMatcher.normalizePath("file.java"));
    }

    /**
     * Absolute paths, drive letters and {@code ..} segments are refused.
     */
    @Test
    void rejectsAbsolutePathsAndDirectoryTraversal() {
        assertThrows(IllegalArgumentException.class, () -> ScopeMatcher.normalizePath("/src/protocol/File.java"));
        assertThrows(IllegalArgumentException.class, () -> ScopeMatcher.normalizePath("../src/protocol/File.java"));
        assertThrows(IllegalArgumentException.class, () -> ScopeMatcher.normalizePath("src/../protocol/File.java"));
        assertThrows(IllegalArgumentException.class, () -> ScopeMatcher.normalizePath("C:\\project\\src\\protocol\\File.java"));
        assertThrows(IllegalArgumentException.class, () -> ScopeMatcher.normalizePath("D:/project/src/protocol/File.java"));
    }

    /**
     * {@code **} crosses segments but not a sibling directory with a longer name.
     */
    @Test
    void matchesWildcardDoubleAsterisk() {
        assertTrue(ScopeMatcher.matches("src/protocol/**", "src/protocol/RecordMessage.java"));
        assertTrue(ScopeMatcher.matches("src/protocol/**", "src/protocol/internal/Codec.java"));
        assertTrue(ScopeMatcher.matches("src//protocol/**", "src/protocol/Codec.java"));
        assertFalse(ScopeMatcher.matches("src/protocol/**", "src/protocol-old/Codec.java"));
    }

    /**
     * {@code *} stays within one segment.
     */
    @Test
    void matchesSingleAsteriskWithinSegment() {
        assertTrue(ScopeMatcher.matches("src/*/Codec.java", "src/protocol/Codec.java"));
        assertFalse(ScopeMatcher.matches("src/*/Codec.java", "src/protocol/internal/Codec.java"));
    }

    /**
     * A literal pattern matches only the identical path, case included, and regex metacharacters are literal.
     */
    @Test
    void matchingIsCaseSensitiveAndExact() {
        assertTrue(ScopeMatcher.matches("src/protocol/RecordMessage.java", "src/protocol/RecordMessage.java"));
        assertTrue(ScopeMatcher.matches("docs/a+b (1).md", "docs/a+b (1).md"));
        assertFalse(ScopeMatcher.matches("docs/a+b.md", "docs/aab.md"));
        assertFalse(ScopeMatcher.matches("src/protocol/RecordMessage.java", "src/Protocol/RecordMessage.java"));
        assertFalse(ScopeMatcher.matches("src/protocol/RecordMessage.java", "src/protocol/OtherMessage.java"));
    }
}
