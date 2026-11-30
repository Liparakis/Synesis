package org.synesis.cli.terminal;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.charset.Charset;

/**
 * Console-backed terminal using explicitly supplied streams.
 *
 * @since 1.0
 */
public final class ConsoleTerminal implements Terminal {

    // region Fields

    /**
     * The stdout writer.
     */
    private final PrintWriter out;

    /**
     * The stderr writer.
     */
    private final PrintWriter err;

    /**
     * The stdin reader.
     */
    private final BufferedReader input;

    /**
     * The charset stdout encodes with.
     */
    private final Charset outputCharset;

    /**
     * Whether a person is at this terminal.
     */
    private final boolean interactive;

    // endregion

    // region Constructors

    /**
     * Creates a terminal connected to the current process streams.
     */
    public ConsoleTerminal() {
        this(System.out, System.err);
    }

    /**
     * Creates a terminal with injected streams for deterministic tests.
     *
     * @param out stdout stream
     * @param err stderr stream
     */
    public ConsoleTerminal(PrintStream out, PrintStream err) {
        this(out, err, System.in);
    }

    /**
     * Creates a console terminal with injected output and input streams.
     *
     * @param out   stdout stream
     * @param err   stderr stream
     * @param input stdin stream
     */
    public ConsoleTerminal(PrintStream out, PrintStream err, InputStream input) {
        this(out, err, input, false);
    }

    /**
     * Creates a console terminal that says whether a person is at it.
     *
     * @param out         stdout stream
     * @param err         stderr stream
     * @param input       stdin stream
     * @param interactive whether input and output are a terminal and the machine form was not requested
     */
    public ConsoleTerminal(PrintStream out, PrintStream err, InputStream input, boolean interactive) {
        this.interactive = interactive;
        this.outputCharset = out.charset();
        this.out = new PrintWriter(out, true);
        this.err = new PrintWriter(err, true);
        this.input = new BufferedReader(new InputStreamReader(input, Charset.defaultCharset()));
    }

    // endregion

    // region Public methods

    /**
     * Returns the stdout writer.
     *
     * @return stdout writer
     */
    @Override
    public PrintWriter out() {
        return out;
    }

    /**
     * Returns the stderr writer.
     *
     * @return stderr writer
     */
    @Override
    public PrintWriter err() {
        return err;
    }

    /**
     * Returns whether a person is at this terminal.
     *
     * @return {@code true} only when a prompt can be answered
     */
    @Override
    public boolean interactive() {
        return interactive;
    }

    /**
     * Returns whether stdout can encode every character of {@code text}.
     *
     * @param text characters a caller would like to print
     * @return whether all of them can be encoded
     */
    @Override
    public boolean canDisplay(String text) {
        return outputCharset.newEncoder().canEncode(text);
    }

    /**
     * Reads one line of stdin.
     *
     * @return next line, or {@code null} when input is closed
     * @throws IOException if stdin cannot be read
     */
    @Override
    public String readLine() throws IOException {
        return input.readLine();
    }

    // endregion
}
