package org.synesis.cli.terminal;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Presents the stable {@code KEY=VALUE} status contract as aligned, labelled lines for a person reading a terminal.
 *
 * <p>Commands keep emitting the machine contract; this terminal only changes how those lines are shown. Each line is
 * rendered as it arrives, so long-running commands still report progress immediately. Anything that is not a status
 * fact (usage text, protocol frames, free prose) passes through untouched, and the raw writers are never wrapped, so a
 * stream used as a protocol channel cannot be reformatted by accident. A fact's value can come from another computer
 * or an agent, so its control characters other than line breaks and tabs are shown as a question mark:
 * an escape sequence in it could otherwise rewrite what the person sees.</p>
 */
public final class HumanTerminal implements Terminal {

    // region Constants

    /**
     * Command-line flag that keeps the machine contract even on an interactive terminal.
     */
    static final String PORCELAIN_FLAG = "--porcelain";

    /**
     * Environment variable that selects {@code human} or {@code porcelain} output explicitly.
     */
    public static final String OUTPUT_VARIABLE = "SYNESIS_OUTPUT";

    /**
     * A status fact: an upper-case key, optionally with a value that may hold anything, line breaks included.
     */
    private static final Pattern FACT = Pattern.compile("([A-Z][A-Z0-9]*(?:_[A-Z0-9]+)*)(?:=(.*))?", Pattern.DOTALL);

    /**
     * The key suffix of an outcome, which leads with a marker instead of a label.
     */
    private static final String RESULT_SUFFIX = "_RESULT";

    /**
     * The column values are aligned to.
     */
    private static final int LABEL_WIDTH = 26;

    /**
     * The least space between a label and its value.
     */
    private static final int MIN_PADDING = 2;

    /**
     * Key words kept upper case in a label.
     */
    private static final Set<String> ACRONYMS = Set.of("ID", "IDS", "MCP", "URI", "URL", "UI", "SHA", "PID", "HTTP", "CLI", "TTL");

    /**
     * Values by the tone they are shown in; a value in none is neutral.
     */
    private static final Map<Tone, Set<String>> TONE_WORDS = Map.of(
            Tone.GOOD, Set.of("SUCCESS", "PASSED", "OK", "INSTALLED", "BOUND", "VERIFIED", "ATTESTED", "ASSIGNED", "RECORDED", "COMPLETE", "COMPLETED", "HEALTHY", "READY", "ALLOW", "ALREADY_INITIALIZED"),
            Tone.CAUTION, Set.of("DEGRADED", "UNPROVEN", "REVIEW_REQUIRED", "NOT_COMPLETED", "NOT_INSTALLED", "UNKNOWN", "FALLBACK", "EXPERIMENTAL", "PARTIAL", "WAITING", "PENDING", "WORKSPACE_UNVERIFIED"),
            Tone.BAD, Set.of("CONFLICT", "FAILED", "FAILURE", "ERROR", "BLOCKED", "DENY", "DENIED", "REJECTED", "CRITICAL", "MALFORMED", "UNAVAILABLE", "INTERNAL"));

    /**
     * The symbols used when the console can show them.
     */
    private static final String SYMBOLS = "✓▲✗•";

    /**
     * What a control character in a value is shown as.
     */
    private static final char CONTROL_REPLACEMENT = '?';

    /**
     * The ANSI sequence that ends a colour.
     */
    private static final String RESET = "\u001B[0m";

    // endregion

    // region Fields

    /**
     * The terminal that owns the real streams.
     */
    private final Terminal delegate;

    /**
     * Whether ANSI colour sequences may be written.
     */
    private final boolean color;

    /**
     * Whether the console can show {@link #SYMBOLS}.
     */
    private final boolean symbols;

    // endregion

    // region Constructors

    /**
     * Wraps a terminal.
     *
     * @param delegate terminal that owns the real streams
     * @param color    whether ANSI colour sequences may be written
     */
    public HumanTerminal(Terminal delegate, boolean color) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.color = color;
        this.symbols = delegate.canDisplay(SYMBOLS);
    }

    // endregion

    // region Public methods

    /**
     * Decides whether an invocation should be presented for a person.
     *
     * <p>An explicit request always wins. Without one, only an interactive terminal gets the readable form, so pipes,
     * files, provider hooks, and existing scripts keep receiving the machine contract without having to opt out.</p>
     *
     * @param arguments   process arguments
     * @param interactive whether standard output is attached to a terminal
     * @param configured  value of {@link #OUTPUT_VARIABLE}, or {@code null}
     * @return {@code true} when readable output should be used
     */
    public static boolean selected(List<String> arguments, boolean interactive, String configured) {
        if (arguments.contains(PORCELAIN_FLAG)) {
            return false;
        }

        var mode = configured == null ? "" : configured.trim().toLowerCase(Locale.ROOT);
        return switch (mode) {
            case "porcelain" -> false;
            case "human" -> true;
            default -> interactive;
        };
    }

    /**
     * Decides whether colour is appropriate from the conventional environment signals.
     *
     * @param environment process environment
     * @return {@code true} when the terminal is known to interpret ANSI colour
     */
    public static boolean colorSupported(Map<String, String> environment) {
        if (environment.get("NO_COLOR") != null) {
            return false;
        }

        var term = environment.getOrDefault("TERM", "");
        return environment.get("WT_SESSION") != null || environment.get("TERM_PROGRAM") != null || "ON".equalsIgnoreCase(environment.get("ConEmuANSI")) || (!term.isBlank() && !"dumb".equals(term));
    }

    /**
     * Returns the delegate's stdout writer, never wrapped.
     *
     * @return stdout writer
     */
    @Override
    public PrintWriter out() {
        return delegate.out();
    }

    /**
     * Returns the delegate's stderr writer, never wrapped.
     *
     * @return stderr writer
     */
    @Override
    public PrintWriter err() {
        return delegate.err();
    }

    /**
     * Writes one line to stdout, rendered for a person.
     *
     * @param line line content
     */
    @Override
    public void stdout(String line) {
        delegate.stdout(render(line));
    }

    /**
     * Writes stdout text as it is.
     *
     * @param text text content
     */
    @Override
    public void stdoutRaw(String text) {
        delegate.stdoutRaw(text);
    }

    /**
     * Writes one line to stderr, rendered for a person.
     *
     * @param line line content
     */
    @Override
    public void stderr(String line) {
        delegate.stderr(render(line));
    }

    /**
     * Reads one line from the delegate.
     *
     * @return next line, or {@code null} when input is closed
     * @throws IOException if the input channel cannot be read
     */
    @Override
    public String readLine() throws IOException {
        return delegate.readLine();
    }

    /**
     * Reads a secret through the delegate.
     *
     * @param prompt what to ask
     * @return the typed characters, which the caller clears, or {@code null} when no person is at a terminal
     * @throws IOException if the console cannot be read
     */
    @Override
    public char[] readSecret(String prompt) throws IOException {
        return delegate.readSecret(prompt);
    }

    /**
     * Returns whether the delegate may be asked a question.
     *
     * @return {@code true} only when a prompt can be answered
     */
    @Override
    public boolean interactive() {
        return delegate.interactive();
    }

    // endregion

    // region Rendering

    /**
     * Renders one line: a fact as a label and its value, an outcome with a marker, anything else unchanged.
     *
     * @param line the machine-contract line
     * @return the line as a person sees it
     */
    String render(String line) {
        var fact = line == null ? null : FACT.matcher(line);
        if (fact == null || !fact.matches()) {
            return line;
        }

        var key = fact.group(1);
        if (fact.group(2) == null) {
            // A bare key is a progress event, such as a completed onboarding step
            return "  " + bullet() + " " + label(key);
        }

        var value = withoutControls(fact.group(2));
        var tone = tone(value);
        if (key.endsWith(RESULT_SUFFIX) && key.length() > RESULT_SUFFIX.length()) {
            var subject = label(key.substring(0, key.length() - RESULT_SUFFIX.length()));
            return paint(tone, marker(tone) + " " + subject + ": " + value);
        }

        var name = label(key);
        return "  " + name + " ".repeat(Math.max(MIN_PADDING, LABEL_WIDTH - name.length())) + paint(tone, value);
    }

    /**
     * Turns a key into words: acronyms upper case, the first word capitalised, the rest lower case.
     */
    private static String label(String key) {
        var text = new StringBuilder();
        for (var word : key.split("_")) {
            if (!text.isEmpty()) {
                text.append(' ');
            }

            if (ACRONYMS.contains(word)) {
                text.append(word);
            } else {
                var lower = word.toLowerCase(Locale.ROOT);
                text.append(text.isEmpty() ? Character.toUpperCase(lower.charAt(0)) + lower.substring(1) : lower);
            }
        }

        return text.toString();
    }

    /**
     * Replaces the control characters of a value, other than line breaks and tabs, with {@link #CONTROL_REPLACEMENT}.
     */
    private static String withoutControls(String value) {
        var text = new StringBuilder(value.length());
        value.chars().forEach(c -> text.append(Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t' ? CONTROL_REPLACEMENT : (char) c));
        return text.toString();
    }

    /**
     * Returns the tone a value is shown in.
     */
    private static Tone tone(String value) {
        return TONE_WORDS.entrySet().stream().filter(words -> words.getValue().contains(value)).map(Map.Entry::getKey).findFirst().orElse(Tone.NEUTRAL);
    }

    /**
     * Returns the marker an outcome of a tone leads with.
     */
    private String marker(Tone tone) {
        return switch (tone) {
            case GOOD -> symbols ? "✓" : "[ok]";
            case CAUTION -> symbols ? "▲" : "[!]";
            case BAD -> symbols ? "✗" : "[x]";
            case NEUTRAL -> bullet();
        };
    }

    /**
     * Returns the bullet of a progress event.
     */
    private String bullet() {
        return symbols ? "•" : "-";
    }

    /**
     * Colours text in its tone when colour is allowed.
     */
    private String paint(Tone tone, String text) {
        if (!color || tone == Tone.NEUTRAL) {
            return text;
        }

        var code = switch (tone) {
            case GOOD -> "32";
            case CAUTION -> "33";
            default -> "31";
        };
        return "\u001B[" + code + "m" + text + RESET;
    }

    // endregion

    /**
     * How a status value should read at a glance.
     */
    private enum Tone {
        /**
         * Done, healthy or allowed.
         */
        GOOD,
        /**
         * Needs attention but is not a failure.
         */
        CAUTION,
        /**
         * Failed or refused.
         */
        BAD,
        /**
         * Carries no judgement.
         */
        NEUTRAL
    }
}
