package org.synesis.cli.command.link;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

/**
 * Before this computer invites another, the Windows Firewall rule is checked against the runtime that listens
 * (ADR-0096): a missing rule or one left naming an earlier version's {@code java.exe} is reported with the command that
 * fixes it.
 */
class LinkFirewallRuleTest {

    // region Constants

    /**
     * The java.exe of the runtime that listens, as the check receives it.
     */
    private static final String PROGRAM = "C:\\Users\\Λίπαρος\\AppData\\Local\\Synesis\\versions\\0.1.0-b-2222\\runtime\\bin\\java.exe";

    // endregion

    // region Helpers

    /**
     * Builds the output of a netsh rule listing, with German labels, for a rule naming the given program.
     */
    private static String rule(String program) {
        // netsh's labels are translated; these are German
        return "\r\nRegelname:                            Synesis Link\r\n"
            + "----------------------------------------------------------------------\r\n"
            + "Programm:                             " + program + "   \r\n"
            + "Aktion:                               Zulassen\r\nOK.\r\n";
    }

    /**
     * Runs the firewall check for the listening runtime against a canned rule listing, or against none when the
     * argument is null.
     */
    private static List<String> notes(String rules) {
        return LinkFirewallRule.notes(PROGRAM, () -> Optional.ofNullable(rules));
    }

    // endregion

    // region Tests

    /**
     * Proves that a rule naming an earlier version is reported as stale, with the command that points it at this
     * version.
     */
    @Test
    void aRuleThatNamesAnEarlierVersionIsReportedWithTheCommandThatPointsItAtThisOne() {
        var old = "C:\\Users\\Λίπαρος\\AppData\\Local\\Synesis\\versions\\0.1.0-a-1111\\runtime\\bin\\java.exe";

        var notes = notes(rule(old));

        assertEquals("LINK_FIREWALL=STALE", notes.get(0), notes.toString());
        assertEquals("LINK_FIREWALL_RULE_PROGRAM=" + old, notes.get(1), notes.toString());
        assertTrue(notes.get(2).startsWith("NOTE=the Windows Firewall rule \"Synesis Link\" names another version's java.exe"), notes.toString());
        assertTrue(notes.get(2).contains("'synesis link answer'"), notes.toString());
        assertEquals("FIX=in an administrator terminal, run: netsh advfirewall firewall set rule name=\"Synesis Link\" new program=\"" + PROGRAM + "\"", notes.get(3), notes.toString());
        assertEquals(4, notes.size(), notes.toString());
    }

    /**
     * Proves that a missing rule is reported with the command that adds one.
     */
    @Test
    void noRuleIsReportedWithTheCommandThatAddsOne() {
        var notes = notes(null);

        assertEquals("LINK_FIREWALL=MISSING", notes.get(0), notes.toString());
        assertEquals("FIX=in an administrator terminal, run: netsh advfirewall firewall add rule name=\"Synesis Link\" dir=in action=allow protocol=UDP profile=any program=\"" + PROGRAM + "\"", notes.get(2), notes.toString());
        assertEquals(3, notes.size(), notes.toString());
    }

    /**
     * Proves that a rule for this runtime is current even when netsh spells the folders above the version in another
     * case or in short form.
     */
    @Test
    void aRuleForThisRuntimeIsCurrentHoweverNetshSpellsTheFoldersAboveTheVersion() {
        assertEquals(List.of(), notes(rule("C:\\Users\\????~1\\APPDATA\\LOCAL\\SYNESIS\\VERSIONS\\0.1.0-B-2222\\RUNTIME\\BIN\\JAVA.EXE")));
    }

    /**
     * Proves that unreadable rules, or a rule that names no program, produce no notes.
     */
    @Test
    void nothingIsClaimedWhenTheRulesCannotBeReadOrNameNoProgram() {
        assertEquals(List.of(), LinkFirewallRule.notes(PROGRAM, () -> {
            throw new IOException("netsh is missing");
        }));
        assertEquals(List.of(), notes(rule("Any")));
    }

    /**
     * Proves that the netsh path is derived from the system root, with a fixed fallback, and never from the current
     * folder.
     */
    @Test
    void netshIsTheSystemsOwnSoANetshExeInTheProjectIsNeverRun() {
        assertEquals(java.nio.file.Path.of("D:", "Win", "System32", "netsh.exe").toString(), LinkFirewallRule.netshPath(java.nio.file.Path.of("D:", "Win").toString()));
        assertTrue(LinkFirewallRule.netshPath(null).startsWith("C:"), "a bare name would be looked up in the current folder first");
        assertTrue(LinkFirewallRule.netshPath(" ").endsWith("netsh.exe"));
    }

    // endregion
}
