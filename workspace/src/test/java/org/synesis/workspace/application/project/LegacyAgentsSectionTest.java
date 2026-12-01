package org.synesis.workspace.application.project;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Pins what retiring the section earlier versions kept in {@code AGENTS.md} may and may not touch
 * (ADR-0103 decision 9): only the marked section goes; the user's text stays.
 */
class LegacyAgentsSectionTest {

    // region Constants

    /**
     * The Synesis section an older release wrote into an agent instructions file.
     */
    private static final String SECTION = "<!-- SYNESIS-BEGIN -->\n## Synesis\n\nold rules\n<!-- SYNESIS-END -->";

    // endregion

    // region Fields

    /**
     * The temporary directory that serves as the project root.
     */
    @TempDir
    Path root;

    // endregion

    // region Tests

    /**
     * A missing instructions file is left missing.
     */
    @Test
    void aMissingFileIsLeftMissing() throws Exception {
        assertFalse(LegacyAgentsSection.retire(root));
        assertFalse(Files.exists(root.resolve("AGENTS.md")));
    }

    /**
     * A file without the Synesis section is not touched.
     */
    @Test
    void aFileWithoutTheSectionIsNotTouched() throws Exception {
        Path file = agents("# Mine\n\nno markers here\n");

        assertFalse(LegacyAgentsSection.retire(root));
        assertEquals("# Mine\n\nno markers here\n", Files.readString(file));
    }

    /**
     * The user's text before and after the section stays, with one blank line between, and a second run changes
     * nothing.
     */
    @Test
    void userTextBeforeAndAfterTheSectionStaysWithOneBlankLineBetween() throws Exception {
        Path file = agents("# Mine\n\nkeep\n\n" + SECTION + "\n\n# After\n");

        assertTrue(LegacyAgentsSection.retire(root));
        assertEquals("# Mine\n\nkeep\n\n# After\n", Files.readString(file));
        assertFalse(LegacyAgentsSection.retire(root), "a second run changes nothing");
    }

    /**
     * A section appended after the user's text is removed and leaves exactly that text.
     */
    @Test
    void aSectionAppendedAfterUserTextLeavesExactlyTheUserText() throws Exception {
        Path file = agents("# Mine\n\nkeep\n\n" + SECTION + "\n");

        assertTrue(LegacyAgentsSection.retire(root));
        assertEquals("# Mine\n\nkeep\n", Files.readString(file));
    }

    /**
     * The line separator the file already uses is kept.
     */
    @Test
    void theLineSeparatorTheFileAlreadyUsesIsKept() throws Exception {
        Path file = agents("# Mine\r\n\r\nkeep\r\n\r\n" + SECTION.replace("\n", "\r\n") + "\r\n\r\n# After\r\n");

        assertTrue(LegacyAgentsSection.retire(root));
        assertEquals("# Mine\r\n\r\nkeep\r\n\r\n# After\r\n", Files.readString(file));
    }

    /**
     * A file that holds nothing but the section is deleted.
     */
    @Test
    void aFileHoldingNothingElseIsDeleted() throws Exception {
        Path file = agents(SECTION + "\n");

        assertTrue(LegacyAgentsSection.retire(root));
        assertFalse(Files.exists(file));
    }

    /**
     * Markers that do not pair up leave the file exactly as it is.
     */
    @Test
    void markersThatDoNotPairUpLeaveTheFileExactlyAsItIs() throws Exception {
        for (String content : new String[] {
            "User\n<!-- SYNESIS-BEGIN -->\nunclosed\n",
            "User\n<!-- SYNESIS-END -->\n<!-- SYNESIS-BEGIN -->\n",
            SECTION + "\nmiddle\n" + SECTION + "\n",
            "<!-- SYNESIS-BEGIN -->\n<!-- SYNESIS-BEGIN -->\n<!-- SYNESIS-END -->\n"
        }) {
            Path file = agents(content);

            assertFalse(LegacyAgentsSection.retire(root), content);
            assertEquals(content, Files.readString(file));
        }
    }

    /**
     * A symbolic link is never followed, so the file it names is left alone.
     */
    @Test
    void aSymbolicLinkIsNeverFollowed() throws Exception {
        Path target = Files.writeString(root.resolve("elsewhere.md"), SECTION + "\n");
        try {
            Files.createSymbolicLink(root.resolve("AGENTS.md"), target);
        } catch (UnsupportedOperationException | java.io.IOException notAllowed) {
            return;
        }

        assertFalse(LegacyAgentsSection.retire(root));
        assertEquals(SECTION + "\n", Files.readString(target));
    }

    // endregion

    // region Helpers

    /**
     * Writes the agent instructions file with the content and returns its path.
     */
    private Path agents(String content) throws Exception {
        return Files.writeString(root.resolve("AGENTS.md"), content);
    }

    // endregion
}
