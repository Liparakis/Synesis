package org.synesis.workspace.provider.claude;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.link.identity.IdentityBootstrap;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.projectrecord.domain.DecisionRecord;
import org.synesis.projectrecord.domain.ProjectConfig;
import org.synesis.projectrecord.domain.ProjectConstraint;
import org.synesis.projectrecord.persistence.DecisionStore;

/**
 * Exercises Claude Code hook parsing and fail-closed provider behavior.
 */
final class ClaudeCodeHookAdapterTest {

    // region Tests

    /**
     * Proves that an edit of a protected file is blocked with the official {@code PreToolUse} deny response naming
     * the constraint and leaves the file unchanged, while an edit elsewhere is allowed with an empty response.
     */
    @Test
    void blocksEditOnConstrainedScopeWithOfficialPreToolUseContract() throws Exception {
        Path tempDir = Files.createTempDirectory("hook-test-official-");
        try {
            // Setup profile
            NodeIdentity identity = new IdentityBootstrap(tempDir.resolve("link")).loadOrCreate()
                    .identity();
            var projectId = UUID.randomUUID();
            var config = new ProjectConfig(projectId,
                    java.util.Set.of("sl1-" + "1".repeat(64)));
            config.save(tempDir.resolve("project.conf"));

            // Create protected file on disk
            Path protectedFile = tempDir.resolve("src/protocol/RecordMessage.java");
            Files.createDirectories(protectedFile.getParent());
            var initialContent = "package org.synesis.protocol;\npublic class RecordMessage {}";
            Files.writeString(protectedFile, initialContent);

            // Add active typed constraint for src/protocol/**
            DecisionRecord constraintRecord = ProjectConstraint.createTypedRecord(projectId,
                    UUID.randomUUID(),
                    identity.nodeId(), ProjectConstraint.Effect.BLOCK, "src/protocol/**",
                    "Lock protocol wire format", "Protocol formats frozen.", identity);

            var store = new DecisionStore(tempDir.resolve("records"), projectId);
            assertEquals(DecisionStore.SaveResult.APPLIED, store.save(constraintRecord, null));

            // Test Official PreToolUse Event targeting protected file with absolute path
            var adapter = new ClaudeCodeHookAdapter(tempDir);
            var preToolEventJson = """
          {
            "hook_event_name": "PreToolUse",
            "cwd": "%s",
            "tool_name": "Edit",
            "tool_input": {
              "file_path": "%s",
              "old_string": "RecordMessage",
              "new_string": "TamperedMessage"
            },
            "tool_use_id": "toolu_01ABC123"
          }
          """.formatted(escape(tempDir.toString()), escape(protectedFile.toString()));

            ClaudeCodeHookAdapter.Result result = adapter.processJson(preToolEventJson);

            assertEquals(ClaudeCodeHookAdapter.Outcome.BLOCKED, result.outcome());
            assertTrue(result.responseJson()
                    .contains("\"hookEventName\": \"PreToolUse\""), result.responseJson());
            assertTrue(result.responseJson()
                    .contains("\"permissionDecision\": \"deny\""), result.responseJson());
            assertTrue(result.responseJson()
                    .contains("Lock protocol wire format"), result.responseJson());

            // Prove target file content remains completely unchanged
            assertEquals(initialContent, Files.readString(protectedFile));

            // Test PreToolUse Event targeting unconstrained scope -> ALLOWED ({})
            Path unconstrainedFile = tempDir.resolve("src/ui/Component.java");
            var unconstrainedJson = """
          {
            "hook_event_name": "PreToolUse",
            "cwd": "%s",
            "tool_name": "Edit",
            "tool_input": {
              "file_path": "%s"
            },
            "tool_use_id": "toolu_02DEF456"
          }
          """.formatted(escape(tempDir.toString()), escape(unconstrainedFile.toString()));

            ClaudeCodeHookAdapter.Result allowedResult = adapter.processJson(unconstrainedJson);
            assertEquals(ClaudeCodeHookAdapter.Outcome.ALLOWED, allowedResult.outcome());
            assertEquals("{}",
                    allowedResult.responseJson()
                            .trim());

        } finally {
            cleanup(tempDir);
        }
    }

    /**
     * Proves that absolute and relative paths inside the root resolve to the same relative path and that a path
     * outside the root is refused.
     */
    @Test
    void absoluteToRelativePathResolutionAndBoundaryRejection() {
        var root = Path.of(System.getProperty("java.io.tmpdir"), "synesis-demo")
                .toAbsolutePath();
        Path inside = root.resolve("src/protocol/RecordMessage.java");
        Path outside = root.resolveSibling("other-project")
                .resolve("src/protocol/RecordMessage.java");

        // Absolute path inside project root -> normalized relative path
        String resolvedInside = ClaudeCodeHookAdapter.resolveRelativePath(root, inside.toString());
        assertEquals("src/protocol/RecordMessage.java", resolvedInside);

        // Relative path -> normalized relative path
        String resolvedRel = ClaudeCodeHookAdapter.resolveRelativePath(root,
                "src/protocol/RecordMessage.java");
        assertEquals("src/protocol/RecordMessage.java", resolvedRel);

        // Absolute path outside project root -> IllegalArgumentException
        assertThrows(IllegalArgumentException.class, () ->
                ClaudeCodeHookAdapter.resolveRelativePath(root, outside.toString()));
    }

    /**
     * On a case-insensitive filesystem a differently cased path resolves to its on-disk spelling, so a case-sensitive
     * scope still matches it, for an existing file and for a new one.
     *
     * @param root project root
     * @throws Exception if the fixture cannot be created
     */
    @Test
    void caseVariantResolvesToItsOnDiskSpelling(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("src/protocol"));
        Files.writeString(root.resolve("src/protocol/Foo.java"), "class Foo {}");
        assumeTrue(Files.exists(root.resolve("SRC/protocol")), "filesystem is case-sensitive");

        assertEquals("src/protocol/Foo.java", ClaudeCodeHookAdapter.resolveRelativePath(root, "SRC/protocol/Foo.java"));
        assertEquals("src/protocol/Foo.java", ClaudeCodeHookAdapter.resolveRelativePath(root, root.resolve("SRC/Protocol/FOO.java").toString()));
        assertEquals("src/protocol/New.java", ClaudeCodeHookAdapter.resolveRelativePath(root, "SRC/PROTOCOL/New.java"));
    }

    /**
     * A link to a protected directory resolves to the directory it names, and a link out of the project is refused.
     *
     * @param root    project root
     * @param outside directory outside the project
     * @throws Exception if the fixture cannot be created
     */
    @Test
    void symbolicLinkResolvesToItsTarget(@TempDir Path root, @TempDir Path outside) throws Exception {
        Files.createDirectories(root.resolve("src/protocol"));
        Files.writeString(root.resolve("src/protocol/Foo.java"), "class Foo {}");
        try {
            Files.createSymbolicLink(root.resolve("alias"), root.resolve("src/protocol"));
            Files.createSymbolicLink(root.resolve("escape"), outside);
        } catch (UnsupportedOperationException | java.io.IOException unavailable) {
            assumeTrue(false, "symbolic links are unavailable: " + unavailable);
        }

        assertEquals("src/protocol/Foo.java", ClaudeCodeHookAdapter.resolveRelativePath(root, "alias/Foo.java"));
        assertEquals("src/protocol/New.java", ClaudeCodeHookAdapter.resolveRelativePath(root, "alias/New.java"));
        assertThrows(IllegalArgumentException.class, () -> ClaudeCodeHookAdapter.resolveRelativePath(root, "escape/Foo.java"));
    }

    /**
     * Proves that a constraint that another constraint supersedes is dropped from the effective set.
     */
    @Test
    void supersessionExcludesSupersededConstraintFromActionCheck() {
        var idA = UUID.randomUUID();
        var idB = UUID.randomUUID();

        var constraintA = new ProjectConstraint(idA, "Old Block", "Old rationale",
                ProjectConstraint.ConstraintStatus.ACTIVE, ProjectConstraint.Effect.BLOCK,
                List.of("src/protocol/**"), List.of());

        var constraintB = new ProjectConstraint(idB, "New Warn", "New rationale",
                ProjectConstraint.ConstraintStatus.ACTIVE, ProjectConstraint.Effect.WARN,
                List.of("src/protocol/**"), List.of(idA)); // Explicitly supersedes A

        List<ProjectConstraint> effective = ProjectConstraint.filterEffectiveActive(
                List.of(constraintA, constraintB));
        assertEquals(1, effective.size());
        assertEquals(idB,
                effective.getFirst()
                        .recordId());
        assertEquals(ProjectConstraint.Effect.WARN,
                effective.getFirst()
                        .effect());
    }

    /**
     * Proves that the target path is read from the parsed tool input, so an escaped quote or a decoy field inside the
     * content cannot hide a path outside the root, and that invalid JSON is refused.
     */
    @Test
    void readsTheTargetFromTheParsedToolInputNotFromTextThatLooksLikeIt(@TempDir Path root) {
        var adapter = new ClaudeCodeHookAdapter(root);
        // The old text search stopped at the escaped quote and judged "src/ok\" while the edit lands outside the root
        var quoted = """
                {"cwd":"%s","tool_name":"Write","tool_input":{"file_path":"src/ok\\"/../../../outside.txt","content":"x"}}
                """.formatted(escape(root.toString()));
        // A field name inside the content must not be read as the target
        var decoy = """
                {"cwd":"%s","tool_name":"Write","tool_input":{"content":"{\\"file_path\\":\\"src/ok.txt\\"}","file_path":"../outside.txt"}}
                """.formatted(escape(root.toString()));

        assertEquals(ClaudeCodeHookAdapter.Outcome.INVALID_INPUT, adapter.processJson(quoted).outcome());
        assertEquals(ClaudeCodeHookAdapter.Outcome.INVALID_INPUT, adapter.processJson(decoy).outcome());
        assertEquals(ClaudeCodeHookAdapter.Outcome.INVALID_INPUT, adapter.processJson("not json").outcome());
    }

    // endregion

    // region Helpers

    /**
     * Doubles every backslash so that a path can be embedded in a JSON string.
     */
    private static String escape(String s) {
        return s.replace("\\", "\\\\");
    }

    /**
     * Deletes the directory tree, ignoring any file that cannot be removed.
     */
    private static void cleanup(Path directory) {
        try (var stream = Files.walk(directory)) {
            stream.sorted(java.util.Comparator.reverseOrder())
                    .forEach(p -> {
                        try {
                            Files.delete(p);
                        } catch (Exception ignored) {
                        }
                    });
        } catch (Exception ignored) {
        }
    }

    // endregion
}
