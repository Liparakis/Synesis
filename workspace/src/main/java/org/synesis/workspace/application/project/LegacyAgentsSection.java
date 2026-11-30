package org.synesis.workspace.application.project;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import org.synesis.workspace.infrastructure.filesystem.AtomicFiles;

/**
 * Removes the section earlier versions of Synesis kept in the project root {@code AGENTS.md}.
 *
 * <p>Synesis writes nothing into {@code AGENTS.md} any more: the agent instructions live in the
 * installed {@code synesis-provider-manual} skill, the one place for them (ADR-0103 decision 9).
 * Only the text between the begin and end markers was ever Synesis's; the rest of the file is the
 * user's and is kept, with the line separator the file already uses. A file that holds nothing else
 * is deleted. Anything this class cannot attribute with certainty (a symbolic link, markers that do
 * not pair up) is left exactly as it is, and the section stays for the user to remove.</p>
 */
public final class LegacyAgentsSection {

    // region Constants

    /**
     * Name of the file that carried the section.
     */
    public static final String FILE_NAME = "AGENTS.md";

    /**
     * The marker that opened the managed section.
     */
    private static final String BEGIN = "<!-- SYNESIS-BEGIN -->";

    /**
     * The marker that closed the managed section.
     */
    private static final String END = "<!-- SYNESIS-END -->";

    // endregion

    // region Constructors

    /**
     * Not instantiable: every operation is static.
     */
    private LegacyAgentsSection() {
    }

    // endregion

    // region Public methods

    /**
     * Removes the managed section from the project's {@code AGENTS.md}, keeping the user's text.
     *
     * <p>Idempotent: a file without the section is not touched. The file is replaced atomically, so
     * an interrupted run leaves either the old or the new content.</p>
     *
     * @param root project root
     * @return {@code true} when the file was changed or deleted
     * @throws IOException if the file cannot be read or written
     */
    public static boolean retire(Path root) throws IOException {
        var agents = root.resolve(FILE_NAME);
        if (!Files.isRegularFile(agents, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }

        var existing = Files.readString(agents, StandardCharsets.UTF_8);
        var begin = existing.indexOf(BEGIN);
        var end = existing.indexOf(END);
        if (begin < 0 || end < begin || existing.indexOf(BEGIN, begin + BEGIN.length()) >= 0 || existing.indexOf(END, end + END.length()) >= 0) {
            return false;
        }

        var separator = existing.contains("\r\n") ? "\r\n" : "\n";
        var before = stripTrailingBreaks(existing.substring(0, begin));
        var after = stripLeadingBreaks(existing.substring(end + END.length()));
        if (before.isBlank() && after.isBlank()) {
            Files.delete(agents);
            return true;
        }

        var content = before.isBlank() ? after : after.isBlank() ? before + separator : before + separator + separator + after;
        var temporary = agents.resolveSibling(agents.getFileName() + ".tmp-" + UUID.randomUUID());
        Files.writeString(temporary, content, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        AtomicFiles.replaceFromTemporary(temporary, agents);
        return true;
    }

    // endregion

    // region Helpers

    /**
     * Removes the line breaks a text ends with.
     *
     * @param value the text
     * @return the text without them
     */
    private static String stripTrailingBreaks(String value) {
        var end = value.length();
        while (end > 0 && (value.charAt(end - 1) == '\n' || value.charAt(end - 1) == '\r')) {
            end--;
        }
        return value.substring(0, end);
    }

    /**
     * Removes the line breaks a text starts with.
     *
     * @param value the text
     * @return the text without them
     */
    private static String stripLeadingBreaks(String value) {
        var start = 0;
        while (start < value.length() && (value.charAt(start) == '\n' || value.charAt(start) == '\r')) {
            start++;
        }
        return value.substring(start);
    }

    // endregion
}
