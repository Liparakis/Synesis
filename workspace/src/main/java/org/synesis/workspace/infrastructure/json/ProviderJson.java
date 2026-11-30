package org.synesis.workspace.infrastructure.json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Minimal JDK-only JSON parser and writer for provider configuration, hook payloads and control-plane bodies.
 *
 * <p>The parser reads untrusted text, so it enforces the RFC 8259 grammar for escapes and numbers and refuses
 * nesting deeper than {@link #MAX_DEPTH}, which turns a hostile document into an {@link IllegalArgumentException}
 * instead of a {@link StackOverflowError}. Callers bound the size of the text they read. The writer escapes every
 * control character, so its output is valid JSON for any string.
 */
public final class ProviderJson {

    // region Constants

    /**
     * Deepest nesting of objects and arrays the parser accepts. Real provider and control-plane documents stay
     * below ten levels; the bound only keeps recursion within the thread stack.
     */
    static final int MAX_DEPTH = 512;

    /**
     * The JSON number grammar, which refuses forms such as {@code +1}, {@code 01} and {@code 1.} that
     * {@link Long#valueOf} or {@link Double#valueOf} would otherwise accept.
     */
    private static final Pattern NUMBER = Pattern.compile("-?(?:0|[1-9]\\d*)(?:\\.\\d+)?(?:[eE][+-]?\\d+)?");

    /**
     * Characters that may appear in a JSON number, used to find where one ends.
     */
    private static final String NUMBER_CHARACTERS = "-+0123456789.eE";

    /**
     * The four characters JSON allows between tokens.
     */
    private static final String WHITESPACE = " \t\n\r";

    /**
     * The byte order mark some editors put at the start of a file.
     */
    private static final char BYTE_ORDER_MARK = '﻿';

    /**
     * The first character that may appear unescaped in a JSON string.
     */
    private static final char FIRST_PRINTABLE = 0x20;

    /**
     * The number of hexadecimal digits in a {@code \}{@code u} escape.
     */
    private static final int UNICODE_ESCAPE_DIGITS = 4;

    /**
     * The radix of a {@code \}{@code u} escape.
     */
    private static final int HEX = 16;

    // endregion

    // region Constructors

    /**
     * Prevents instantiation of this static utility.
     */
    private ProviderJson() {
    }

    // endregion

    // region Public methods

    /**
     * Parses one JSON document.
     *
     * @param text JSON text, optionally starting with a byte order mark; {@code null} reads as empty
     * @return the JSON value: a map, list, string, {@link Long}, {@link Double}, {@link Boolean} or {@code null}
     * @throws IllegalArgumentException if the JSON is malformed or nested deeper than {@link #MAX_DEPTH}
     */
    public static Object parse(String text) {
        var parser = new Parser(text);
        var value = parser.value(0);
        parser.whitespace();
        if (!parser.end()) {
            throw new IllegalArgumentException("trailing JSON content");
        }

        return value;
    }

    /**
     * Copies a parsed JSON object into its string-keyed representation.
     *
     * @param object parsed object from an untrusted JSON value
     * @return insertion-ordered object fields
     * @throws IllegalArgumentException when an object key is not a string
     */
    public static Map<String, Object> stringKeyedObject(Map<?, ?> object) {
        var fields = new LinkedHashMap<String, Object>();
        for (var entry : object.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new IllegalArgumentException("JSON object key must be text");
            }

            fields.put(key, entry.getValue());
        }

        return fields;
    }

    /**
     * Writes one JSON value.
     *
     * @param value a map, list, string, number, boolean or {@code null}, nested to any depth
     * @return compact JSON
     * @throws IllegalArgumentException when the value contains any other type
     */
    public static String write(Object value) {
        var output = new StringBuilder();
        write(value, output);
        return output.toString();
    }

    // endregion

    // region Writing

    /**
     * Appends one JSON value.
     *
     * @param value  the value
     * @param output the text written so far
     */
    private static void write(Object value, StringBuilder output) {
        switch (value) {
            case null -> output.append("null");
            case String string -> writeString(string, output);
            case Boolean _, Number _ -> output.append(value);
            case Map<?, ?> map -> writeObject(map, output);
            case List<?> list -> writeArray(list, output);
            default -> throw new IllegalArgumentException("unsupported JSON value");
        }
    }

    /**
     * Appends an object, writing each key as a string.
     *
     * @param map    the object
     * @param output the text written so far
     */
    private static void writeObject(Map<?, ?> map, StringBuilder output) {
        output.append('{');
        var first = true;
        for (var entry : map.entrySet()) {
            if (!first) {
                output.append(',');
            }

            first = false;
            writeString(String.valueOf(entry.getKey()), output);
            output.append(':');
            write(entry.getValue(), output);
        }

        output.append('}');
    }

    /**
     * Appends an array.
     *
     * @param list   the array
     * @param output the text written so far
     */
    private static void writeArray(List<?> list, StringBuilder output) {
        output.append('[');
        for (var i = 0; i < list.size(); i++) {
            if (i > 0) {
                output.append(',');
            }

            write(list.get(i), output);
        }

        output.append(']');
    }

    /**
     * Appends a quoted string. Control characters other than the three with short escapes are written as
     * {@code \}{@code u} escapes, because a raw one makes the document invalid for strict readers such as a browser.
     *
     * @param value  the string
     * @param output the text written so far
     */
    private static void writeString(String value, StringBuilder output) {
        output.append('"');
        for (var i = 0; i < value.length(); i++) {
            var c = value.charAt(i);
            switch (c) {
                case '"' -> output.append("\\\"");
                case '\\' -> output.append("\\\\");
                case '\n' -> output.append("\\n");
                case '\r' -> output.append("\\r");
                case '\t' -> output.append("\\t");
                default -> {
                    if (c < FIRST_PRINTABLE) {
                        output.append("\\u%04x".formatted((int) c));
                    } else {
                        output.append(c);
                    }
                }
            }
        }

        output.append('"');
    }

    // endregion

    // region Types

    /**
     * A cursor over one JSON document.
     */
    private static final class Parser {

        // region Fields

        /**
         * The document, without a leading byte order mark.
         */
        private final String text;

        /**
         * The position of the next unread character.
         */
        private int index;

        // endregion

        // region Constructors

        /**
         * Creates a cursor at the start of a document.
         *
         * @param text the document, or {@code null} for an empty one
         */
        private Parser(String text) {
            var clean = text == null ? "" : text;
            this.text = !clean.isEmpty() && clean.charAt(0) == BYTE_ORDER_MARK ? clean.substring(1) : clean;
        }

        // endregion

        // region Helpers

        /**
         * Reports whether the whole document has been read.
         *
         * @return {@code true} at the end of the text
         */
        private boolean end() {
            return index == text.length();
        }

        /**
         * Skips the whitespace JSON allows between tokens.
         */
        private void whitespace() {
            while (!end() && WHITESPACE.indexOf(text.charAt(index)) >= 0) {
                index++;
            }
        }

        /**
         * Reads one value of any type.
         *
         * @param depth the number of objects and arrays that enclose the value
         * @return the value
         */
        private Object value(int depth) {
            whitespace();
            if (end()) {
                throw error("missing value");
            }

            return switch (text.charAt(index)) {
                case '{' -> object(enter(depth));
                case '[' -> array(enter(depth));
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> number();
            };
        }

        /**
         * Accounts for one more level of nesting.
         *
         * @param depth the nesting outside the container about to be read
         * @return the nesting inside it
         */
        private int enter(int depth) {
            if (depth >= MAX_DEPTH) {
                throw error("nesting deeper than " + MAX_DEPTH);
            }

            return depth + 1;
        }

        /**
         * Reads an object, the cursor being on its opening brace. A repeated key keeps its last value.
         *
         * @param depth the nesting inside the object
         * @return the fields in document order
         */
        private Map<String, Object> object(int depth) {
            var result = new LinkedHashMap<String, Object>();
            index++;
            whitespace();
            if (!end() && text.charAt(index) == '}') {
                index++;
                return result;
            }

            while (true) {
                whitespace();
                if (end() || text.charAt(index) != '"') {
                    throw error("object key expected");
                }

                var key = string();
                whitespace();
                if (end() || text.charAt(index++) != ':') {
                    throw error("colon expected");
                }

                result.put(key, value(depth));
                if (closes('}', "object not closed")) {
                    return result;
                }
            }
        }

        /**
         * Reads an array, the cursor being on its opening bracket.
         *
         * @param depth the nesting inside the array
         * @return the elements in document order
         */
        private List<Object> array(int depth) {
            var result = new ArrayList<>();
            index++;
            whitespace();
            if (!end() && text.charAt(index) == ']') {
                index++;
                return result;
            }

            while (true) {
                result.add(value(depth));
                if (closes(']', "array not closed")) {
                    return result;
                }
            }
        }

        /**
         * Reads the separator after a member: the closing character, or a comma before the next member.
         *
         * @param closing      the character that ends the container
         * @param unclosedText the error when the document ends first
         * @return {@code true} when the container ended
         */
        private boolean closes(char closing, String unclosedText) {
            whitespace();
            if (end()) {
                throw error(unclosedText);
            }

            var next = text.charAt(index++);
            if (next == closing) {
                return true;
            }

            if (next != ',') {
                throw error("comma expected");
            }

            return false;
        }

        /**
         * Reads a string, the cursor being on its opening quote.
         *
         * @return the unescaped string
         */
        private String string() {
            if (text.charAt(index++) != '"') {
                throw error("string expected");
            }

            var result = new StringBuilder();
            while (!end()) {
                var c = text.charAt(index++);
                if (c == '"') {
                    return result.toString();
                }

                result.append(c == '\\' ? escape() : c);
            }

            throw error("string not closed");
        }

        /**
         * Reads the character after a backslash and returns what it stands for.
         *
         * @return the escaped character
         */
        private char escape() {
            if (end()) {
                throw error("escape missing");
            }

            return switch (text.charAt(index++)) {
                case '"' -> '"';
                case '\\' -> '\\';
                case '/' -> '/';
                case 'b' -> '\b';
                case 'f' -> '\f';
                case 'n' -> '\n';
                case 'r' -> '\r';
                case 't' -> '\t';
                case 'u' -> unicodeEscape();
                default -> throw error("unsupported escape");
            };
        }

        /**
         * Reads the four hexadecimal digits of a {@code \}{@code u} escape. A surrogate pair arrives as two escapes,
         * each giving one UTF-16 unit, so no pairing is needed here.
         *
         * @return the UTF-16 unit
         */
        private char unicodeEscape() {
            if (index + UNICODE_ESCAPE_DIGITS > text.length()) {
                throw error("unicode escape incomplete");
            }

            var digits = text.substring(index, index + UNICODE_ESCAPE_DIGITS);
            if (!digits.chars().allMatch(digit -> Character.digit(digit, HEX) >= 0)) {
                throw error("unicode escape invalid");
            }

            index += UNICODE_ESCAPE_DIGITS;
            return (char) Integer.parseInt(digits, HEX);
        }

        /**
         * Reads a literal word.
         *
         * @param literal the word expected at the cursor
         * @param value   what the word stands for
         * @return {@code value}
         */
        private Object literal(String literal, Object value) {
            if (!text.startsWith(literal, index)) {
                throw error("invalid literal");
            }

            index += literal.length();
            return value;
        }

        /**
         * Reads a number: a {@link Long} when it has no fraction or exponent, otherwise a {@link Double}.
         *
         * @return the number
         */
        private Number number() {
            var start = index;
            while (!end() && NUMBER_CHARACTERS.indexOf(text.charAt(index)) >= 0) {
                index++;
            }

            var value = text.substring(start, index);
            if (!NUMBER.matcher(value).matches()) {
                throw error("invalid number");
            }

            try {
                // An if rather than a conditional expression, which would promote the Long to a double
                if (value.indexOf('.') < 0 && value.indexOf('e') < 0 && value.indexOf('E') < 0) {
                    return Long.valueOf(value);
                }

                return Double.valueOf(value);
            } catch (NumberFormatException outOfRange) {
                throw error("invalid number");
            }
        }

        /**
         * Creates the failure for malformed input at the cursor.
         *
         * @param message what was wrong
         * @return the failure, for the caller to throw
         */
        private IllegalArgumentException error(String message) {
            return new IllegalArgumentException(message + " at " + index);
        }

        // endregion
    }

    // endregion
}
