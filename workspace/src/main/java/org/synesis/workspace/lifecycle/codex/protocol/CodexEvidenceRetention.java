package org.synesis.workspace.lifecycle.codex.protocol;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Bounded cleanup for closed Codex connection-generation evidence.
 *
 * <p>Only closed generations with durable manifests are candidates. The newest eight unreferenced generations are
 * retained; any file whose name is referenced by project state, an acceptance report, or a checkpoint is preserved.
 * Cleanup is best effort and never changes lifecycle state.</p>
 *
 * <p>References are searched in one pass over the project, outside the evidence directory and {@code .git}, for every
 * candidate at once. A file that cannot be read counts as referencing every candidate, so doubt keeps evidence.</p>
 *
 * @since 1.0
 */
public final class CodexEvidenceRetention {

    // region Constants

    /**
     * Maximum unreferenced closed generations retained for one binding.
     */
    static final int MAX_UNREFERENCED_GENERATIONS = 8;

    /**
     * File name of a generation journal.
     */
    private static final Pattern GENERATION = Pattern.compile("generation-(\\d+)\\.jsonl");

    /**
     * Suffix of a journal's manifest.
     */
    private static final String MANIFEST_SUFFIX = ".manifest.json";

    /**
     * Largest file searched for references; larger ones are not state or reports.
     */
    private static final long MAX_REFERENCING_FILE_BYTES = 1_048_576L;

    // region Constructors

    /**
     * Prevents instantiation of this static utility.
     */
    private CodexEvidenceRetention() {
    }

    // region Public methods

    /**
     * Cleans old unreferenced generation journals after manifests are durable.
     *
     * @param evidenceDirectory binding evidence directory
     * @param activeGeneration  generation referenced by the active checkpoint
     * @param projectRoot       project root used to find durable references
     * @return bounded cleanup result
     */
    public static CleanupResult cleanup(Path evidenceDirectory, long activeGeneration, Path projectRoot) {
        Objects.requireNonNull(evidenceDirectory, "evidenceDirectory");
        Objects.requireNonNull(projectRoot, "projectRoot");
        if (!Files.isDirectory(evidenceDirectory)) {
            return new CleanupResult(0, 0, 0);
        }

        try {
            List<Path> journals;
            try (var stream = Files.list(evidenceDirectory)) {
                journals = stream.filter(Files::isRegularFile).filter(path -> GENERATION.matcher(path.getFileName().toString()).matches()).sorted(Comparator.comparingLong(CodexEvidenceRetention::generation).reversed())
                        .toList();
            }

            var candidates = new ArrayList<Path>();
            var names = new HashSet<String>();
            for (var journal : journals) {
                if (Files.isRegularFile(manifest(journal)) && generation(journal) != activeGeneration) {
                    candidates.add(journal);
                    names.add(journal.getFileName().toString());
                    names.add(manifest(journal).getFileName().toString());
                }
            }

            // Each journal and each manifest used to walk and read the whole project, .git included, and a binary file
            // read as "referenced", so cleanup was slow and in most repositories deleted nothing
            var referenced = candidates.isEmpty() ? Set.<String>of() : referencedNames(projectRoot, evidenceDirectory, names);
            var retained = journals.size() - candidates.size();
            var unreferenced = 0;
            var deleted = 0;
            var failures = 0;
            for (var journal : candidates) {
                if (referenced.contains(journal.getFileName().toString()) || referenced.contains(manifest(journal).getFileName().toString()) || unreferenced++ < MAX_UNREFERENCED_GENERATIONS) {
                    retained++;
                    continue;
                }

                try {
                    Files.deleteIfExists(journal);
                    Files.deleteIfExists(manifest(journal));
                    deleted++;
                } catch (IOException failure) {
                    failures++;
                }
            }

            return new CleanupResult(deleted, retained, failures);
        } catch (IOException failure) {
            return new CleanupResult(0, 0, 1);
        }
    }

    // region Reference search

    /**
     * Finds which names any project file outside the evidence directory and {@code .git} mentions.
     *
     * @param root              project root
     * @param evidenceDirectory evidence directory, not searched
     * @param names             candidate file names
     * @return the names found; every name when the project cannot be searched
     */
    private static Set<String> referencedNames(Path root, Path evidenceDirectory, Set<String> names) {
        var evidence = evidenceDirectory.toAbsolutePath().normalize();
        var gitDirectory = root.toAbsolutePath().normalize().resolve(".git");
        var found = new HashSet<String>();
        try (var stream = Files.walk(root)) {
            var files = stream.filter(Files::isRegularFile).map(path -> path.toAbsolutePath().normalize()).filter(path -> !path.startsWith(evidence) && !path.startsWith(gitDirectory)).iterator();
            while (files.hasNext() && found.size() < names.size()) {
                addMentioned(files.next(), names, found);
            }
        } catch (IOException | RuntimeException failure) {
            return names;
        }

        return found;
    }

    /**
     * Adds the names a file mentions; an unreadable file mentions them all.
     *
     * @param file  file to search
     * @param names candidate names
     * @param found names found so far
     */
    private static void addMentioned(Path file, Set<String> names, Set<String> found) {
        try {
            if (Files.size(file) > MAX_REFERENCING_FILE_BYTES) {
                return;
            }

            // The names are ASCII, and Latin-1 decodes any bytes, so a binary file is searched instead of failing
            var text = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
            names.stream().filter(text::contains).forEach(found::add);
        } catch (IOException | RuntimeException unreadable) {
            found.addAll(names);
        }
    }

    /**
     * Locates a journal's manifest.
     *
     * @param journal journal file
     * @return its manifest
     */
    private static Path manifest(Path journal) {
        return journal.resolveSibling(journal.getFileName() + MANIFEST_SUFFIX);
    }

    /**
     * Reads a journal's generation number.
     *
     * @param path journal file
     * @return generation, or {@link Long#MIN_VALUE} for another name
     */
    private static long generation(Path path) {
        var matcher = GENERATION.matcher(path.getFileName().toString());
        return matcher.matches() ? Long.parseLong(matcher.group(1)) : Long.MIN_VALUE;
    }

    // region Nested types

    /**
     * Result of one deterministic cleanup attempt.
     *
     * @param deleted  generations deleted
     * @param retained generations retained
     * @param failures delete or discovery failures
     */
    public record CleanupResult(int deleted, int retained, int failures) {

        /**
         * Returns whether cleanup completed without delete failures.
         *
         * @return success state
         */
        public boolean successful() {
            return failures == 0;
        }
    }
}
