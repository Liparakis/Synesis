package org.synesis.cli.command.link;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

import org.synesis.cli.daemon.CliChildJvm;

/**
 * Checks the Windows Firewall rule the installer adds so that another computer can dial this one (ADR-0096). The rule
 * names one version's {@code java.exe}, and an update that does not add it again leaves it naming the old one, which
 * silently stops this computer from hosting. Reading the rule needs no administrator rights; changing it does, so the
 * check only says what to run, as {@code FIX=}: Synesis never elevates by itself (ADR-0103, "Trust").
 */
public final class LinkFirewallRule {

    // region Constants

    /**
     * The name of the rule the installer adds.
     */
    static final String NAME = "Synesis Link";

    /**
     * A Windows program path in netsh's output. netsh translates its labels, so a program is found by the shape of a
     * path.
     */
    private static final Pattern PROGRAM = Pattern.compile("[A-Za-z]:\\\\.*\\S");

    /**
     * The start of the line that says what to run. Changing a firewall rule needs the person's administrator rights, so
     * Synesis prints the command and never runs it.
     */
    private static final String FIX = "FIX=in an administrator terminal, run: ";

    /**
     * The way to connect that needs no rule, named in every note.
     */
    private static final String ANSWER = "the other computer can still connect if you paste the answer link it prints into 'synesis link answer' here";

    /**
     * The key of the line that names the problem.
     */
    private static final String PROBLEM_KEY = "LINK_FIREWALL=";

    /**
     * How many trailing folders of a program path are compared: from the version folder on.
     */
    private static final int COMPARED_PATH_PARTS = 4;

    /**
     * The folder Windows is installed in when the environment does not say.
     */
    private static final String DEFAULT_SYSTEM_ROOT = "C:\\Windows";

    // endregion

    // region Constructors

    /**
     * Not instantiable.
     */
    private LinkFirewallRule() {
    }

    // endregion

    // region Public methods

    /**
     * What {@code synesis doctor} reports about the rule.
     *
     * @return {@code MISSING} or {@code STALE}, or empty when the rule is right or cannot be read
     */
    public static Optional<String> problem() {
        return notes().stream().filter(line -> line.startsWith(PROBLEM_KEY)).map(line -> line.substring(PROBLEM_KEY.length())).findFirst();
    }

    // endregion

    // region Package helpers

    /**
     * Returns the lines to print before this computer invites another.
     *
     * @return the lines, empty when it is not Windows, the rule names the runtime this command runs on, or the rules
     *     cannot be read
     */
    static List<String> notes() {
        if (!CliChildJvm.onWindows()) {
            return List.of();
        }

        return notes(Path.of(System.getProperty("java.home"), "bin", "java.exe").toString(), LinkFirewallRule::netsh);
    }

    /**
     * Returns the lines to print about the rules {@code show} reads.
     *
     * @param program the Windows path of the {@code java.exe} that listens
     * @param show    reads the rules
     * @return the lines to print, empty when the rule names {@code program} or the rules cannot be read
     */
    static List<String> notes(String program, Show show) {
        Optional<String> rules;
        try {
            rules = show.rules();
        } catch (IOException unreadable) {
            return List.of();
        }

        if (rules.isEmpty()) {
            return List.of(PROBLEM_KEY + "MISSING", "NOTE=Windows Firewall has no \"" + NAME + "\" rule, so the other computer cannot dial this one; "
                    + ANSWER + ". To let it dial, run the Synesis installer with \"Let other computers connect to this one\" ticked, or run the FIX command",
                    FIX + "netsh advfirewall firewall add rule name=\"" + NAME + "\" dir=in action=allow protocol=UDP profile=any program=\"" + program + "\"");
        }

        var programs = PROGRAM.matcher(rules.get()).results().map(MatchResult::group).toList();
        // netsh prints the folders above the version folder in the console's code page, or as short 8.3 names
        var names = program.split("\\\\");
        var tail = ("\\" + String.join("\\", Arrays.copyOfRange(names, Math.max(0, names.length - COMPARED_PATH_PARTS), names.length))).toLowerCase(Locale.ROOT);
        if (programs.isEmpty() || programs.stream().anyMatch(named -> named.toLowerCase(Locale.ROOT).endsWith(tail))) {
            return List.of();
        }

        return List.of(PROBLEM_KEY + "STALE", "LINK_FIREWALL_RULE_PROGRAM=" + programs.getFirst(),
                "NOTE=the Windows Firewall rule \"" + NAME + "\" names another version's java.exe, so the other computer cannot dial this one; "
                        + ANSWER + ". To fix it, run the Synesis installer again with \"Let other computers connect to this one\" ticked, or run the FIX command",
                FIX + "netsh advfirewall firewall set rule name=\"" + NAME + "\" new program=\"" + program + "\"");
    }

    /**
     * Returns the system's own {@code netsh.exe}. A bare {@code netsh} would be looked up in the current directory
     * first, which is the person's project, so a {@code netsh.exe} committed there would run instead.
     *
     * @param systemRoot the {@code SystemRoot} environment variable, or {@code null}
     * @return the absolute path of netsh
     */
    static String netshPath(String systemRoot) {
        var root = systemRoot == null || systemRoot.isBlank() ? DEFAULT_SYSTEM_ROOT : systemRoot;
        return Path.of(root, "System32", "netsh.exe").toString();
    }

    // endregion

    // region Helpers

    /**
     * Reads the rules named {@link #NAME} with netsh.
     */
    private static Optional<String> netsh() throws IOException {
        var process = new ProcessBuilder(netshPath(System.getenv("SystemRoot")), "advfirewall", "firewall", "show", "rule", "name=" + NAME, "verbose").redirectErrorStream(true).start();
        process.getOutputStream().close();
        var output = new String(process.getInputStream().readAllBytes(), Charset.defaultCharset());
        try {
            // netsh fails when no rule matches
            return process.waitFor() == 0 ? Optional.of(output) : Optional.empty();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while reading the firewall rule", interrupted);
        }
    }

    // endregion

    /**
     * Shows the rules named {@link #NAME}.
     */
    @FunctionalInterface
    interface Show {

        /**
         * Reads the rules.
         *
         * @return netsh's description of the rules, or empty when there is none
         * @throws IOException when the rules cannot be read
         */
        Optional<String> rules() throws IOException;
    }
}
