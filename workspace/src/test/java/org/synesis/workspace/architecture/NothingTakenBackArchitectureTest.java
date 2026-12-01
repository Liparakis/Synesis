package org.synesis.workspace.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

/**
 * The "nothing taken back" fitness function of ADR-0098 step 7: work that leaves an agent's hands is kept in the
 * trash, and the one deletion of kept work is a person emptying it. Only {@code WorkTrash} deletes a trash ref, and
 * only it names the trash refs besides the class that spells them and the server that serves them.
 */
class NothingTakenBackArchitectureTest {

    // region Constants

    /**
     * Matches the argument sequence that deletes a ref through {@code git update-ref -d}.
     */
    private static final Pattern REF_DELETION = Pattern.compile("\"update-ref\",\\s*\"-d\"");

    // endregion

    // region Tests

    /**
     * Proves that only {@code WorkTrash} deletes a trash ref, that only the trash's own classes name a trash ref, and
     * that {@code WorkTrash} deletes in exactly one place.
     */
    @Test
    void onlyWorkTrashDeletesATrashRefAndOnlyWhatMayNameThemDoes() throws Exception {
        Path sources = source();
        List<Path> files;
        try (var walk = Files.walk(sources)) {
            files = walk.filter(path -> path.toString().endsWith(".java")).toList();
        }
        assertFalse(files.isEmpty());
        List<String> naming = List.of("WorkTrash.java", "SnapshotRefs.java", "CodeTransferServer.java", "LogNamedCommits.java", "TrashNotice.java");
        for (Path file : files) {
            String code = withoutComments(Files.readString(file));
            String name = file.getFileName().toString();
            if (code.contains("trashRef(") || code.contains("refs/synesis/trash")) {
                assertTrue(naming.contains(name), "only the trash's own classes may name a trash ref: " + file);
            }
            if (REF_DELETION.matcher(code).find() && code.contains("trashRef(")) {
                assertEquals("WorkTrash.java", name, "a trash ref is deleted only when a person empties it: " + file);
            }
        }
        String workTrash = withoutComments(Files.readString(files.stream().filter(path -> path.getFileName().toString().equals("WorkTrash.java"))
                .findFirst().orElseThrow()));
        assertEquals(1, REF_DELETION.matcher(workTrash).results().count(), "WorkTrash deletes a ref in one place, deleteRef");
    }

    // endregion

    // region Helpers

    /**
     * Finds the main source directory of this module whether the test runs from the module or from the repository
     * root.
     */
    private static Path source() {
        var local = Path.of("src/main/java/org/synesis/workspace");
        return Files.isDirectory(local) ? local : Path.of("workspace/src/main/java/org/synesis/workspace");
    }

    /**
     * Removes block and line comments so that a mention in prose is not mistaken for code naming a trash ref.
     */
    private static String withoutComments(String code) {
        return code.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//.*", "");
    }

    // endregion
}
