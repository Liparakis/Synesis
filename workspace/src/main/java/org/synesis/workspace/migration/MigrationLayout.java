package org.synesis.workspace.migration;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;

import org.synesis.workspace.infrastructure.json.ProviderJson;

/**
 * Owns where migrations keep their administrative state and how their execution journals are appended.
 *
 * <p>The default root keeps the Windows layout ({@code %LOCALAPPDATA%\Synesis\admin}) on every host; it is not
 * {@code AdministrativeStateLocator.applicationStateRoot()}, which moves state on other hosts. Journals are line
 * oriented: {@code state=...} lines and JSON {@code MIGRATION_TARGET} lines written here, plus {@code outcome=...} and
 * {@code provider=...} lines appended through {@link #appendLine}. {@code DoctorService} classifies them from the
 * outside.
 */
final class MigrationLayout {

    // region Constants

    /**
     * The directory of migration execution journals.
     */
    private static final String EXECUTIONS = "migration-executions";

    /**
     * The directory of update execution journals, written by the launcher.
     */
    private static final String UPDATE_EXECUTIONS = "update-executions";

    /**
     * The directory of prepared plans.
     */
    private static final String PLANS = "migration-plans";

    /**
     * The directory of per-plan backups.
     */
    private static final String BACKUPS = "migration-backups";

    /**
     * The extension of a journal file.
     */
    private static final String JOURNAL_EXTENSION = ".jsonl";

    // endregion

    // region Constructors

    /**
     * Prevents instantiation of this static utility.
     */
    private MigrationLayout() {
    }

    // endregion

    // region Package methods

    /**
     * Returns the default administrative root, {@code %LOCALAPPDATA%\Synesis\admin} or its equivalent under the home
     * directory.
     *
     * @return the root
     */
    static Path defaultAdminRoot() {
        var base = System.getenv("LOCALAPPDATA");
        if (base == null || base.isBlank()) {
            base = Path.of(System.getProperty("user.home"), "AppData", "Local").toString();
        }

        return Path.of(base, "Synesis", "admin");
    }

    /**
     * Returns the journal directories of the default root, or none when no home can be resolved. Update journals are
     * written by the launcher, not by this package.
     *
     * @return the journal directories
     */
    static List<Path> transactionJournalDirectories() {
        var home = System.getProperty("user.home");
        var local = System.getenv("LOCALAPPDATA");
        if ((local == null || local.isBlank()) && (home == null || home.isBlank())) {
            return List.of();
        }

        var admin = defaultAdminRoot();
        return List.of(admin.resolve(UPDATE_EXECUTIONS), admin.resolve(EXECUTIONS));
    }

    /**
     * Returns the directory of prepared plans.
     *
     * @param adminRoot the administrative root
     * @return the directory
     */
    static Path plans(Path adminRoot) {
        return adminRoot.resolve(PLANS);
    }

    /**
     * Returns the backup directory of one plan.
     *
     * @param adminRoot the administrative root
     * @param planId    the plan
     * @return the directory
     */
    static Path backupRoot(Path adminRoot, String planId) {
        return adminRoot.toAbsolutePath().normalize().resolve(BACKUPS).resolve(planId);
    }

    /**
     * Returns the execution journal of one plan.
     *
     * @param adminRoot the administrative root
     * @param planId    the plan
     * @return the journal file
     */
    static Path journal(Path adminRoot, String planId) {
        return adminRoot.toAbsolutePath().normalize().resolve(EXECUTIONS).resolve(planId + JOURNAL_EXTENSION);
    }

    /**
     * Appends one line to a journal.
     *
     * @param journal the journal file
     * @param line    the line, without a terminator
     * @throws IOException when the journal cannot be written
     */
    static void appendLine(Path journal, String line) throws IOException {
        Files.createDirectories(journal.getParent());
        Files.writeString(journal, line + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /**
     * Appends a {@code state=} line.
     *
     * @param journal the journal file
     * @param state   the state reached
     * @throws IOException when the journal cannot be written
     */
    static void appendState(Path journal, String state) throws IOException {
        appendLine(journal, "state=" + state);
    }

    /**
     * Appends the hash a migrated file had, as a JSON line with its fields in a fixed order.
     *
     * @param journal the journal file
     * @param target  the file
     * @param hash    its hash, or a marker when it is missing or unreadable
     * @throws IOException when the journal cannot be written
     */
    static void appendTargetHash(Path journal, Path target, String hash) throws IOException {
        var line = new LinkedHashMap<String, Object>();
        line.put("state", "MIGRATION_TARGET");
        line.put("target", target.toString());
        line.put("hash", hash);
        appendLine(journal, ProviderJson.write(line));
    }

    // endregion
}
