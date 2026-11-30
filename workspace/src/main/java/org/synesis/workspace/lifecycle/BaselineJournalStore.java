package org.synesis.workspace.lifecycle;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.synesis.workspace.infrastructure.filesystem.AtomicFiles;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.lifecycle.ManagedBaselineTransactionService.BaselineFailure;
import org.synesis.workspace.lifecycle.ManagedBaselineTransactionService.Journal;
import org.synesis.workspace.lifecycle.ManagedBaselineTransactionService.Phase;
import org.synesis.workspace.lifecycle.process.SemanticIndexFingerprint;

/**
 * Owns the persisted form of the baseline transaction journal: one {@code <transactionId>.json} file per transaction
 * under the baseline root. File names, JSON keys, and {@link Phase} names are persisted state and must stay readable
 * by earlier builds.
 *
 * <p>Each write replaces the whole file through a temporary sibling, so a reader sees either the previous phase or the
 * next one, never a torn journal. A requested transaction id is a file name, never a path.</p>
 */
final class BaselineJournalStore {

    // region Constants

    /**
     * File name suffix of a journal.
     */
    private static final String JOURNAL_SUFFIX = ".json";

    /**
     * Suffix of the temporary file a journal is written through.
     */
    private static final String TEMPORARY_SUFFIX = ".tmp";

    /**
     * Shape of every transaction id the service issues ({@code txn_} and hex), and of nothing that names another
     * directory.
     */
    private static final Pattern TRANSACTION_ID = Pattern.compile("[A-Za-z0-9_-]+");

    // region Constructors

    /**
     * Prevents instantiation of this static utility.
     */
    private BaselineJournalStore() {
    }

    // region Store operations

    /**
     * Replaces the journal of one transaction.
     *
     * @param resolution administrative state of the repository
     * @param journal    journal to persist
     * @throws IOException if the journal cannot be written
     */
    static void write(AdministrativeStateLocator.Resolution resolution, Journal journal) throws IOException {
        Files.createDirectories(resolution.baselineRoot());
        var target = resolution.baselineRoot().resolve(journal.transactionId() + JOURNAL_SUFFIX);
        var temp = target.resolveSibling(target.getFileName() + TEMPORARY_SUFFIX);
        Files.writeString(temp, ProviderJson.write(toMap(journal)) + System.lineSeparator(), StandardCharsets.UTF_8);
        AtomicFiles.replaceFromTemporary(temp, target);
    }

    /**
     * Reads the journal of one transaction.
     *
     * @param resolution administrative state of the repository
     * @param id         transaction identity
     * @return the journal
     * @throws IOException     if the file cannot be read
     * @throws BaselineFailure {@code BASELINE_JOURNAL_NOT_FOUND} for a missing journal or an id that is not a file name,
     *                         {@code BASELINE_JOURNAL_INVALID} for a malformed one
     */
    @SuppressWarnings("unchecked")
    static Journal read(AdministrativeStateLocator.Resolution resolution, String id) throws IOException, BaselineFailure {
        // A caller-supplied id such as "../other" used to resolve outside the baseline root
        if (id == null || !TRANSACTION_ID.matcher(id).matches()) {
            throw new BaselineFailure("BASELINE_JOURNAL_NOT_FOUND", id);
        }

        var path = resolution.baselineRoot().resolve(id + JOURNAL_SUFFIX);
        if (!Files.isRegularFile(path)) {
            throw new BaselineFailure("BASELINE_JOURNAL_NOT_FOUND", id);
        }

        if (!(ProviderJson.parse(Files.readString(path)) instanceof Map<?, ?> map)) {
            throw new BaselineFailure("BASELINE_JOURNAL_INVALID", id);
        }

        return fromMap((Map<String, Object>) map);
    }

    /**
     * Lists the transaction identities that have a journal file, in directory order.
     *
     * @param resolution administrative state of the repository
     * @return transaction identities
     * @throws IOException if the baseline root cannot be listed
     */
    static List<String> transactionIds(AdministrativeStateLocator.Resolution resolution) throws IOException {
        if (!Files.isDirectory(resolution.baselineRoot())) {
            return List.of();
        }

        try (var journals = Files.list(resolution.baselineRoot())) {
            return journals.map(path -> path.getFileName().toString())
                    .filter(name -> name.endsWith(JOURNAL_SUFFIX))
                    .map(name -> name.substring(0, name.length() - JOURNAL_SUFFIX.length()))
                    .toList();
        }
    }

    // region Mapping

    /**
     * Reads a journal from its persisted map; journals written before managed-path provenance read with empty maps.
     *
     * @param map persisted journal
     * @return the journal
     * @throws BaselineFailure {@code BASELINE_JOURNAL_INVALID} when a field is missing or malformed
     */
    @SuppressWarnings("unchecked")
    private static Journal fromMap(Map<String, Object> map) throws BaselineFailure {
        try {
            return new Journal(String.valueOf(map.get("transactionId")),
                    String.valueOf(map.get("repositoryIdentity")),
                    String.valueOf(map.get("originalHead")),
                    String.valueOf(map.get("refName")),
                    Phase.valueOf(String.valueOf(map.get("phase"))),
                    SemanticIndexFingerprint.Fingerprint.fromMap((Map<String, Object>) map.get("originalIndex")),
                    String.valueOf(map.get("originalRealIndexDigest")),
                    String.valueOf(map.get("expectedRealIndexDigest")),
                    String.valueOf(map.get("realIndexSyncStatus")),
                    String.valueOf(map.get("realIndexSyncFailure")),
                    String.valueOf(map.get("commit")),
                    stringMap(map.get("managedPathStates")),
                    stringMap(map.get("expectedManagedDigests")));
        } catch (Exception failure) {
            throw new BaselineFailure("BASELINE_JOURNAL_INVALID", failure.getMessage());
        }
    }

    /**
     * Reads a persisted string map, treating anything that is not a map as empty.
     *
     * @param value persisted value
     * @return string map in persisted order
     */
    private static Map<String, String> stringMap(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return Map.of();
        }

        var result = new LinkedHashMap<String, String>();
        map.forEach((key, entry) -> result.put(String.valueOf(key), String.valueOf(entry)));
        return result;
    }

    /**
     * Writes a journal in its persisted key order.
     *
     * @param journal journal to persist
     * @return persisted map
     */
    private static Map<String, Object> toMap(Journal journal) {
        var values = new LinkedHashMap<String, Object>();
        values.put("transactionId", journal.transactionId());
        values.put("repositoryIdentity", journal.repositoryIdentity());
        values.put("originalHead", journal.originalHead());
        values.put("refName", journal.refName());
        values.put("phase", journal.phase().name());
        values.put("originalRealIndexDigest", journal.originalRealIndexDigest());
        values.put("expectedRealIndexDigest", journal.expectedRealIndexDigest());
        values.put("realIndexSyncStatus", journal.realIndexSyncStatus());
        values.put("realIndexSyncFailure", journal.realIndexSyncFailure());
        values.put("commit", journal.commit());
        values.put("originalIndex", journal.originalIndex().toMap());
        values.put("managedPathStates", journal.managedPathStates());
        values.put("expectedManagedDigests", journal.expectedManagedDigests());
        values.put("createdAt", Instant.now().toString());
        return values;
    }
}
