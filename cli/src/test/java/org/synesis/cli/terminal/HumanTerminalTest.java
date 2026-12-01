package org.synesis.cli.terminal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Verifies that readable output is a presentation of the machine contract, never a change to it.
 */
final class HumanTerminalTest {

    // region Tests

    /**
     * Proves that KEY=value lines become aligned human labels while the values are printed verbatim.
     */
    @Test
    void statusFactsBecomeAlignedLabelsWhileValuesStayVerbatim() {
        var capture = new Capture(StandardCharsets.US_ASCII);
        var terminal = new HumanTerminal(capture.terminal, false);

        terminal.stdout("PROJECT_ROOT=C:\\work\\demo");
        terminal.stdout("PROVIDER_1_ID=codex");
        terminal.stdout("MCP_HEALTH=PASSED");

        assertEquals(List.of("  Project root              C:\\work\\demo", "  Provider 1 ID             codex", "  MCP health                PASSED"), capture.outLines());
    }

    /**
     * Proves that result lines start with a marker for their outcome, plain in ASCII and coloured with a check mark in
     * a Unicode terminal.
     */
    @Test
    void resultFactsLeadWithAnOutcomeMarker() {
        var ascii = new Capture(StandardCharsets.US_ASCII);
        var plain = new HumanTerminal(ascii.terminal, false);
        plain.stdout("INIT_RESULT=SUCCESS");
        plain.stdout("DOCTOR_RESULT=DEGRADED");
        plain.stdout("INIT_RESULT=CONFLICT");
        plain.stdout("SCAN_RESULT=NO_OPINION");
        assertEquals(List.of("[ok] Init: SUCCESS", "[!] Doctor: DEGRADED", "[x] Init: CONFLICT", "- Scan: NO_OPINION"), ascii.outLines());

        var unicode = new Capture(StandardCharsets.UTF_8);
        new HumanTerminal(unicode.terminal, true).stdout("INIT_RESULT=SUCCESS");
        assertEquals(List.of("\u001B[32m\u2713 Init: SUCCESS\u001B[0m"), unicode.outLines());
    }

    /**
     * Proves that progress events go to standard output and error facts to standard error, each as a label.
     */
    @Test
    void progressEventsAndErrorsAreLabelledOnTheirOwnStreams() {
        var capture = new Capture(StandardCharsets.US_ASCII);
        var terminal = new HumanTerminal(capture.terminal, false);

        terminal.stdout("IDENTITY_CREATED");
        terminal.stderr("ERROR_CODE=CONTROL_CHECKOUT_DIRTY");
        terminal.stderr("REASON=Managed baseline transaction failed: a.txt");

        assertEquals(List.of("  - Identity created"), capture.outLines());
        assertEquals(List.of("  Error code                CONTROL_CHECKOUT_DIRTY", "  Reason                    Managed baseline transaction failed: a.txt"), capture.errLines());
    }

    /**
     * Proves that usage text, JSON, lower-case keys, blank lines and raw frames pass through untouched.
     */
    @Test
    void anythingThatIsNotAStatusFactPassesThroughUnchanged() {
        var capture = new Capture(StandardCharsets.US_ASCII);
        var terminal = new HumanTerminal(capture.terminal, true);

        terminal.stdout("Usage: synesis [-hV] [COMMAND]");
        terminal.stdout("{\"jsonrpc\":\"2.0\",\"id\":1}");
        terminal.stdout("lower_case=value");
        terminal.stdout("");
        terminal.stdoutRaw("RAW_FRAME=untouched\n");
        terminal.out().println("WRITER_LINE=untouched");
        terminal.out().flush();

        assertEquals(List.of("Usage: synesis [-hV] [COMMAND]", "{\"jsonrpc\":\"2.0\",\"id\":1}", "lower_case=value", "", "RAW_FRAME=untouched", "WRITER_LINE=untouched"), capture.outLines());
    }

    /**
     * Proves that a value that contains an equals sign, or is empty, is kept whole.
     */
    @Test
    void valuesContainingEqualsSignsAndLineBreaksAreKeptWhole() {
        var capture = new Capture(StandardCharsets.US_ASCII);
        var terminal = new HumanTerminal(capture.terminal, false);

        terminal.stdout("NEXT_COMMAND=synesis link join abc=");
        terminal.stdout("EMPTY_VALUE=");

        assertEquals(List.of("  Next command              synesis link join abc=", "  Empty value               "), capture.outLines());
    }

    /**
     * Proves that control characters in a value are replaced rather than passed to the terminal.
     */
    @Test
    void anEscapeSequenceInAValueIsShownRatherThanObeyed() {
        var capture = new Capture(StandardCharsets.US_ASCII);
        var terminal = new HumanTerminal(capture.terminal, false);

        terminal.stdout("MEMBER_NAME=bob\u001B[2J\u001B]0;owned\u0007");

        assertEquals(List.of("  Member name               bob?[2J?]0;owned?"), capture.outLines(), "a name from another computer must not clear or retitle the person's terminal");
    }

    /**
     * Proves that readable output is chosen for an interactive terminal or on request, and that the porcelain flag
     * outranks the environment.
     */
    @Test
    void readableOutputIsOnlyChosenForAnInteractiveTerminalUnlessRequested() {
        assertTrue(HumanTerminal.selected(List.of("init"), true, null));
        assertFalse(HumanTerminal.selected(List.of("init"), false, null), "pipes and scripts keep the machine contract by default");
        assertFalse(HumanTerminal.selected(List.of("init", "--porcelain"), true, null));
        assertFalse(HumanTerminal.selected(List.of("init"), true, "porcelain"));
        assertTrue(HumanTerminal.selected(List.of("init"), false, " Human "));
        assertFalse(HumanTerminal.selected(List.of("init", "--porcelain"), false, "human"), "the flag outranks the environment");
        assertTrue(HumanTerminal.selected(List.of("init"), true, "unrecognised"));
    }

    /**
     * Proves that colour is enabled by WT_SESSION or a capable TERM, and disabled by a dumb terminal, no signal or
     * NO_COLOR.
     */
    @Test
    void colourFollowsTheConventionalEnvironmentSignals() {
        assertTrue(HumanTerminal.colorSupported(Map.of("WT_SESSION", "1")));
        assertTrue(HumanTerminal.colorSupported(Map.of("TERM", "xterm-256color")));
        assertFalse(HumanTerminal.colorSupported(Map.of("TERM", "dumb")));
        assertFalse(HumanTerminal.colorSupported(Map.of()));
        assertFalse(HumanTerminal.colorSupported(Map.of("WT_SESSION", "1", "NO_COLOR", "")));
    }

    // endregion

    // region Types

    /**
     * A console terminal whose output and error are captured as text in a given charset.
     */
    private static final class Capture {

        /**
         * The charset the streams encode with and the text is decoded with.
         */
        private final Charset charset;

        /**
         * What was written to standard output.
         */
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        /**
         * What was written to standard error.
         */
        private final ByteArrayOutputStream err = new ByteArrayOutputStream();

        /**
         * The terminal that writes to the captured streams.
         */
        private final ConsoleTerminal terminal;

        /**
         * Creates a capture that encodes with the given charset.
         */
        private Capture(Charset charset) {
            this.charset = charset;
            this.terminal = new ConsoleTerminal(new PrintStream(out, true, charset), new PrintStream(err, true, charset));
        }

        /**
         * Returns the lines written to standard output.
         */
        private List<String> outLines() {
            return lines(out);
        }

        /**
         * Returns the lines written to standard error.
         */
        private List<String> errLines() {
            return lines(err);
        }

        /**
         * Splits captured text into its terminated lines, dropping the empty remainder after the last line break.
         */
        private List<String> lines(ByteArrayOutputStream stream) {
            var text = stream.toString(charset);
            return text.isEmpty() ? List.of() : List.of(text.split("\\R", -1)).subList(0, text.split("\\R", -1).length - 1);
        }
    }

    // endregion
}
