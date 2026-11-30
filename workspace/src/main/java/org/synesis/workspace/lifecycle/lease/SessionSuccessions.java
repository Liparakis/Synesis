package org.synesis.workspace.lifecycle.lease;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Which session of a connection replaced which: the lineage that proves two sessions are one agent's. A connection has
 * one binding and one lease at a time, so a fresh session overwrites both and nothing else says whose predecessor it
 * was. Written by the binding service at the moment it replaces a connection's session, one line per replacement, and
 * read when a decision must carry an obligation or a bar from one session of an agent to its next: a review owed to the
 * old session goes to the new one, and the new session of a snapshot's author is still its author.
 *
 * <p>Local to this computer, like the leases: the log knows sessions only as participants, and a session no entry of
 * this computer introduced has no other record. A line is written before the binding it describes, so a crash between
 * the two leaves a line naming a session that never ran, which proves nothing about anyone. For the same reason a
 * final line cut off by a crash in the middle of its write is read as absent, and the next line starts on a line of
 * its own rather than run on from it.</p>
 */
public final class SessionSuccessions {

    // region Constants

    /**
     * File of successor and predecessor session pairs.
     */
    private static final String FILE = "successions.txt";

    /**
     * File of new and earlier connection pairs.
     */
    private static final String CONTINUATIONS = "continuations.txt";

    // region Constructors

    /**
     * Prevents instantiation of this static utility.
     */
    private SessionSuccessions() {
    }

    // region Public methods

    /**
     * Records that {@code successor} replaced {@code predecessor} on the same connection.
     *
     * @param controlRoot control project root path
     * @param predecessor the session ID that was replaced
     * @param successor   the session ID that replaced it
     * @throws IOException when the line cannot be written
     */
    public static void record(Path controlRoot, String predecessor, String successor) throws IOException {
        Objects.requireNonNull(predecessor, "predecessor");
        Objects.requireNonNull(successor, "successor");
        appendPair(controlRoot, FILE, successor, predecessor);
    }

    /**
     * Reads every recorded replacement.
     *
     * @param controlRoot control project root path
     * @return each successor session ID with the session ID it replaced; none recorded gives an empty map, and a file
     *         that cannot be read, or holds a complete line that is not a pair, gives empty, since a lineage that may be
     *         missing proves nothing
     */
    public static Optional<Map<String, String>> predecessors(Path controlRoot) {
        var file = leasesDirectory(controlRoot).resolve(FILE);
        if (!Files.exists(file)) {
            return Optional.of(Map.of());
        }

        var predecessors = new HashMap<String, String>();
        try {
            for (var line : completeLines(file)) {
                if (line.isBlank()) {
                    continue;
                }

                var pair = line.trim().split(" ");
                if (pair.length != 2) {
                    return Optional.empty();
                }

                predecessors.put(pair[0], pair[1]);
            }
        } catch (IOException unreadable) {
            return Optional.empty();
        }

        return Optional.of(Map.copyOf(predecessors));
    }

    /**
     * Records that an agent a run controller starts on a new connection is the one that had the earlier connection.
     * The controller ends the connection of an agent with nothing to come back to and resumes it on a new one, which
     * gets a session of its own at a new path, so no replacement at one path ({@link #record}) says whose agent it is;
     * the binding service turns this line into a succession when it creates that session.
     *
     * @param controlRoot control project root path
     * @param connection  the new connection
     * @param earlier     the connection the same agent had before
     * @throws IOException when the line cannot be written
     */
    public static void continueConnection(Path controlRoot, String connection, String earlier) throws IOException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(earlier, "earlier");
        appendPair(controlRoot, CONTINUATIONS, connection, earlier);
    }

    /**
     * Returns the connection a connection continues, when {@link #continueConnection} recorded one. A missing or
     * unreadable record names none: the session is then no one's successor, which only keeps the exclusions of a
     * review from reaching it.
     *
     * @param controlRoot control project root path
     * @param connection  the connection
     * @return the earlier connection of the same agent, or empty
     */
    public static Optional<String> continuedFrom(Path controlRoot, String connection) {
        var file = leasesDirectory(controlRoot).resolve(CONTINUATIONS);
        try {
            return completeLines(file).stream().map(line -> line.trim().split(" ")).filter(pair -> pair.length == 2 && pair[0].equals(connection)).map(pair -> pair[1]).findFirst();
        } catch (IOException missing) {
            return Optional.empty();
        }
    }

    // region File helpers

    /**
     * Appends one {@code first second} line, first ending a line a crash left unterminated so the two never merge.
     *
     * @param controlRoot control project root path
     * @param name        file name in the leases directory
     * @param first       first token
     * @param second      second token
     * @throws IOException when the line cannot be written
     */
    private static void appendPair(Path controlRoot, String name, String first, String second) throws IOException {
        var directory = leasesDirectory(controlRoot);
        Files.createDirectories(directory);
        var file = directory.resolve(name);
        // A line appended after a torn one used to run on from it and record a session that never existed
        var separator = endsUnterminated(file) ? System.lineSeparator() : "";
        Files.writeString(file, separator + first + " " + second + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /**
     * Tells whether a file is non-empty and its last byte is not a line feed.
     *
     * @param file the file
     * @return whether its last line is unterminated
     * @throws IOException if the file exists but cannot be read
     */
    private static boolean endsUnterminated(Path file) throws IOException {
        if (!Files.exists(file)) {
            return false;
        }

        try (var access = new RandomAccessFile(file.toFile(), "r")) {
            var length = access.length();
            if (length == 0) {
                return false;
            }

            access.seek(length - 1);
            return access.read() != '\n';
        }
    }

    /**
     * Reads the lines of a file, leaving out a final line without its terminator, which is a write a crash cut off.
     *
     * @param file the file
     * @return the complete lines
     * @throws IOException if the file cannot be read
     */
    private static List<String> completeLines(Path file) throws IOException {
        var content = Files.readString(file, StandardCharsets.UTF_8);
        var end = content.lastIndexOf('\n');
        return content.substring(0, end + 1).lines().toList();
    }

    /**
     * Locates the leases directory, where these files live.
     *
     * @param controlRoot control project root path
     * @return leases directory
     */
    private static Path leasesDirectory(Path controlRoot) {
        return SessionLeaseStore.resolveLeasesDirectory(controlRoot.toAbsolutePath().normalize());
    }
}
