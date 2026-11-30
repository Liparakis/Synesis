package org.synesis.workspace.lifecycle;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import org.synesis.workspace.infrastructure.json.ProviderJson;

/**
 * The shared mechanics of the cleanup, reconciliation, and repair execution journals: one {@code <execution-id>.jsonl}
 * file per run in the journal directory of its kind, one JSON object per line, appended and never rewritten.
 *
 * <p>Each journal keeps its own record-to-map conversion and key names, which are persisted. Replay reads each line
 * on its own, so a line torn by a crash in the middle of an append costs only that line.</p>
 *
 * @since 1.0
 */
public final class AdministrativeJournal {

    // region Constants

    /**
     * File name suffix of a journal.
     */
    private static final String JOURNAL_SUFFIX = ".jsonl";

    // region Fields

    /**
     * The journal file of this execution.
     */
    private final Path journalFile;

    // region Constructors

    /**
     * Opens the journal of one execution, creating its directory.
     *
     * @param directory   journal directory of the execution kind
     * @param executionId execution run identifier
     * @throws IOException if the directory cannot be created
     */
    public AdministrativeJournal(Path directory, String executionId) throws IOException {
        Files.createDirectories(directory);
        this.journalFile = directory.resolve(executionId + JOURNAL_SUFFIX);
    }

    // region Public methods

    /**
     * Appends one entry as a JSON line.
     *
     * @param entry the entry's keys in persisted order
     * @throws IOException if writing fails
     */
    public synchronized void append(Map<String, Object> entry) throws IOException {
        Objects.requireNonNull(entry, "entry");
        Files.writeString(journalFile, ProviderJson.write(entry) + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /**
     * Reads every journal of a kind to find the entries a plan already completed.
     *
     * <p>A journal that cannot be read, or a line that cannot be parsed, is skipped, so damage reads as "not completed"
     * and the entry may run again.</p>
     *
     * @param controlRoot    control project root path
     * @param directoryOf    resolves the journal directory of the execution kind
     * @param planId         plan identifier
     * @param idKey          journal key holding the plan entry identifier
     * @param completedState value of the {@code state} key that marks an entry completed
     * @return identifiers of the entries completed for the plan
     */
    public static Set<String> completedIds(Path controlRoot, Function<Path, Path> directoryOf, String planId, String idKey, String completedState) {
        Objects.requireNonNull(controlRoot, "controlRoot");
        Objects.requireNonNull(planId, "planId");

        var completed = new HashSet<String>();
        try {
            var directory = directoryOf.apply(controlRoot.toAbsolutePath().normalize());
            if (!Files.isDirectory(directory)) {
                return completed;
            }

            try (var stream = Files.list(directory)) {
                for (var file : stream.filter(path -> path.getFileName().toString().endsWith(JOURNAL_SUFFIX)).toList()) {
                    readCompletedIds(file, planId, idKey, completedState, completed);
                }
            }
        } catch (IOException | RuntimeException unreadable) {
            // An unreadable journal directory reads as nothing completed, as documented above
        }

        return completed;
    }

    // region Replay helpers

    /**
     * Adds the completed entries one journal file records; an unreadable file adds nothing.
     *
     * @param file           journal file
     * @param planId         plan identifier
     * @param idKey          key holding the entry identifier
     * @param completedState state value that marks completion
     * @param completed      set to add to
     */
    private static void readCompletedIds(Path file, String planId, String idKey, String completedState, Set<String> completed) {
        try {
            for (var line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                completedId(line, planId, idKey, completedState).ifPresent(completed::add);
            }
        } catch (IOException | RuntimeException unreadable) {
            // One unreadable journal must not hide the completions the others record
        }
    }

    /**
     * Reads the entry identifier from one journal line when it records a completed entry of the plan. Only this line is
     * skipped when it is damaged, where a torn line used to discard every completed entry of its whole file.
     *
     * @param line           one journal line
     * @param planId         plan identifier
     * @param idKey          key holding the entry identifier
     * @param completedState state value that marks completion
     * @return the completed entry's identifier, or empty for any other or damaged line
     */
    private static Optional<String> completedId(String line, String planId, String idKey, String completedState) {
        if (line.isBlank()) {
            return Optional.empty();
        }

        try {
            if (ProviderJson.parse(line) instanceof Map<?, ?> map && planId.equals(map.get("planId")) && completedState.equals(map.get("state")) && map.get(idKey) instanceof String id) {
                return Optional.of(id);
            }
        } catch (RuntimeException damaged) {
            // A torn line from an interrupted append is the expected damage
        }

        return Optional.empty();
    }
}
