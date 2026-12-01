package org.synesis.workspace.provider.codex;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Verifies the bounded Codex patch directive parser.
 */
final class CodexApplyPatchParserTest {

    /**
     * Proves that add, update, move and delete directives are all parsed and that an identical repeated change is
     * reported once.
     */
    @Test
    void parsesAllFileOperationsAndDeduplicatesExactChanges() {
        var patch = """
        *** Begin Patch
        *** Add File: src/new.txt
        +new
        *** Update File: src/old.txt
        @@
        -old
        +new
        *** Move to: src/moved.txt
        *** Delete File: src/delete.txt
        *** Update File: src/duplicate.txt
        *** Update File: src/duplicate.txt
        *** End Patch
        """;

        CodexApplyPatchParser.ParseResult result = new CodexApplyPatchParser().parse(patch);

        assertTrue(result.valid());
        assertEquals(List.of(
                        new CodexApplyPatchParser.FileChange(CodexApplyPatchParser.Operation.ADD, "src/new.txt",
                                null),
                        new CodexApplyPatchParser.FileChange(CodexApplyPatchParser.Operation.MOVE,
                                "src/old.txt",
                                "src/moved.txt"),
                        new CodexApplyPatchParser.FileChange(CodexApplyPatchParser.Operation.DELETE,
                                "src/delete.txt", null),
                        new CodexApplyPatchParser.FileChange(CodexApplyPatchParser.Operation.UPDATE,
                                "src/duplicate.txt",
                                null)),
                result.changes());
    }

    /**
     * Proves that a missing end marker, an unsupported directive, a path that escapes the project and a stray move
     * are all refused.
     */
    @Test
    void rejectsMalformedMarkersUnsupportedDirectivesAndTraversal() {
        var parser = new CodexApplyPatchParser();

        assertFalse(parser.parse("*** Begin Patch\n*** Add File: src/a\n")
                .valid());
        assertFalse(parser.parse("*** Begin Patch\n*** Rename File: src/a\n*** End Patch")
                .valid());
        assertFalse(parser.parse("*** Begin Patch\n*** Add File: ../outside\n*** End Patch")
                .valid());
        assertFalse(parser.parse("*** Begin Patch\n*** Move to: src/new\n*** End Patch")
                .valid());
    }

    /**
     * Proves that a move belongs to the update directly above it and that the end-of-file marker is accepted.
     */
    @Test
    void attributesAMoveToTheUpdateDirectlyAboveItAndAcceptsTheEndOfFileMarker() {
        var patch = """
        *** Begin Patch
        *** Update File: src/a.txt
        @@
        -a
        +b
        *** End of File
        *** Update File: src/b.txt
        *** Update File: src/a.txt
        *** Move to: src/c.txt
        *** End Patch
        """;

        CodexApplyPatchParser.ParseResult result = new CodexApplyPatchParser().parse(patch);

        assertTrue(result.valid(), result.errorMessage());
        assertEquals(List.of(new CodexApplyPatchParser.FileChange(CodexApplyPatchParser.Operation.UPDATE, "src/b.txt", null),
                new CodexApplyPatchParser.FileChange(CodexApplyPatchParser.Operation.MOVE, "src/a.txt", "src/c.txt")), result.changes());
    }

    /**
     * Proves that a move that follows a delete rather than an update is refused with an explanatory message.
     */
    @Test
    void refusesAMoveAfterAnotherKindOfDirective() {
        var patch = """
        *** Begin Patch
        *** Update File: src/a.txt
        *** Delete File: src/b.txt
        *** Move to: src/c.txt
        *** End Patch
        """;

        CodexApplyPatchParser.ParseResult result = new CodexApplyPatchParser().parse(patch);

        assertFalse(result.valid());
        assertEquals("Move directive must follow an Update File directive", result.errorMessage());
    }
}
