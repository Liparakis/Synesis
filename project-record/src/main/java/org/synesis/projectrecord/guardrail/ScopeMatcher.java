package org.synesis.projectrecord.guardrail;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Deterministic, portable repository-relative scope matching.
 *
 * <p>Canonical paths use forward slashes; backslashes are converted. Absolute paths and {@code ..} segments are
 * rejected as invalid input rather than resolved, so a scope or target can never name anything outside the repository.
 * Matching is case-sensitive on every platform: callers must pass the path's true on-disk spelling, which is what
 * makes a scope hold on a case-insensitive filesystem too.</p>
 *
 * <p>In a pattern, {@code **} matches any run of characters across segments (a following {@code /} is absorbed, so
 * {@code a/**}{@code /b} also matches {@code a/b}) and {@code *} matches within one segment.</p>
 *
 * @since 1.0
 */
public final class ScopeMatcher {

    // region Constants

    /**
     * Characters that have a meaning in a regular expression and must be escaped when copied from a pattern.
     */
    private static final String REGEX_METACHARACTERS = "().[]{}?^$\\+|";

    /**
     * Regular expression for {@code **}: anything, including slashes.
     */
    private static final String ANY_PATH = ".*";

    /**
     * Regular expression for {@code *}: anything within one segment.
     */
    private static final String ANY_SEGMENT_TEXT = "[^/]*";

    // endregion

    // region Constructors

    /**
     * Not instantiable; all methods are static.
     */
    private ScopeMatcher() {
    }

    // endregion

    // region Public methods

    /**
     * Normalizes a repository-relative path to canonical representation: forward slashes, no empty or {@code .}
     * segments.
     *
     * @param path raw path string
     * @return normalized repository-relative path
     * @throws NullPointerException     if path is null
     * @throws IllegalArgumentException if path contains NUL, is absolute, or attempts traversal
     */
    public static String normalizePath(String path) {
        Objects.requireNonNull(path, "path");
        if (path.indexOf('\u0000') >= 0) {
            throw new IllegalArgumentException("Path contains null character");
        }

        var unixPath = path.replace('\\', '/');
        if (hasDriveLetter(unixPath)) {
            throw new IllegalArgumentException("Absolute paths with drive letters are not supported: " + path);
        }

        if (unixPath.startsWith("/")) {
            throw new IllegalArgumentException("Absolute paths are not supported: " + path);
        }

        // Splitting and skipping empty segments also collapses repeated slashes
        var normalized = new StringBuilder();
        for (var segment : unixPath.split("/")) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }

            if ("..".equals(segment)) {
                throw new IllegalArgumentException("Directory traversal '..' is forbidden: " + path);
            }

            if (!normalized.isEmpty()) {
                normalized.append('/');
            }
            normalized.append(segment);
        }
        return normalized.toString();
    }

    /**
     * Evaluates whether a target repository-relative path matches a scope pattern.
     *
     * @param pattern scope pattern (e.g. {@code src/protocol/**})
     * @param path    target file or path to test
     * @return true if the path matches the pattern
     * @throws NullPointerException     if pattern or path is null
     * @throws IllegalArgumentException if pattern or path are invalid
     */
    public static boolean matches(String pattern, String path) {
        Objects.requireNonNull(pattern, "pattern");
        Objects.requireNonNull(path, "path");
        var normalizedPath = normalizePath(path);
        return Pattern.compile(globToRegex(normalizePattern(pattern))).matcher(normalizedPath).matches();
    }

    // endregion

    // region Private helpers

    /**
     * Tells whether a slash-converted path starts with a Windows drive letter such as {@code C:}.
     *
     * @param unixPath path with forward slashes
     * @return true for a drive-letter path
     */
    private static boolean hasDriveLetter(String unixPath) {
        return unixPath.length() >= 2 && Character.isLetter(unixPath.charAt(0)) && unixPath.charAt(1) == ':';
    }

    /**
     * Normalizes a pattern without touching its wildcards: forward slashes, single slashes, no leading {@code ./}.
     *
     * @param pattern raw scope pattern
     * @return normalized pattern
     * @throws IllegalArgumentException if the pattern is absolute or contains a {@code ..} segment
     */
    private static String normalizePattern(String pattern) {
        var unixPattern = pattern.replace('\\', '/');
        if (hasDriveLetter(unixPattern) || unixPattern.startsWith("/")) {
            throw new IllegalArgumentException("Absolute pattern paths are not supported: " + pattern);
        }

        for (var segment : unixPattern.split("/")) {
            if ("..".equals(segment)) {
                throw new IllegalArgumentException("Directory traversal '..' in pattern is forbidden: " + pattern);
            }
        }

        while (unixPattern.contains("//")) {
            unixPattern = unixPattern.replace("//", "/");
        }
        return unixPattern.startsWith("./") ? unixPattern.substring(2) : unixPattern;
    }

    /**
     * Translates a normalized glob into an anchored regular expression, escaping every other metacharacter.
     *
     * @param pattern normalized scope pattern
     * @return regular expression source
     */
    private static String globToRegex(String pattern) {
        var regex = new StringBuilder("^");
        var length = pattern.length();
        for (var i = 0; i < length; i++) {
            var c = pattern.charAt(i);
            if (c == '*' && i + 1 < length && pattern.charAt(i + 1) == '*') {
                regex.append(ANY_PATH);
                i++;
                // Absorb the slash after "**" so "a/**/b" also matches "a/b"
                if (i + 1 < length && pattern.charAt(i + 1) == '/') {
                    i++;
                }
            } else if (c == '*') {
                regex.append(ANY_SEGMENT_TEXT);
            } else if (REGEX_METACHARACTERS.indexOf(c) >= 0) {
                regex.append('\\').append(c);
            } else {
                regex.append(c);
            }
        }
        return regex.append('$').toString();
    }

    // endregion
}
