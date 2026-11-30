package org.synesis.workspace.project;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Recognises a command that does nothing but sleep (ADR-0099).
 *
 * <p>Agents told to wait slept instead of ending their turn, through {@code run_command} and through their own shell,
 * for up to fifteen minutes at a time, while the review they waited for was asked of them and went unanswered. A
 * pure sleep has no use in a Synesis project: an agent waits by ending its turn and is woken. A command that sleeps
 * and then does anything else is not one, so nothing that does work is refused by this rule.</p>
 */
public final class SleepCommands {

    // region Constants

    /**
     * A plain number of seconds, as {@code Start-Sleep}, {@code timeout} and {@code ping} take it.
     */
    private static final Pattern NUMBER = Pattern.compile("\\d+(\\.\\d+)?");

    /**
     * A duration as {@code sleep} takes it, with an optional unit.
     */
    private static final Pattern DURATION = Pattern.compile("\\d+(\\.\\d+)?[smhd]?");

    /**
     * A Python statement that only imports {@code time} or sleeps.
     */
    private static final Pattern PYTHON_SLEEP = Pattern.compile("(import time|from time import sleep|(time\\.)?sleep\\(\\s*\\d+(\\.\\d+)?\\s*\\))");

    /**
     * A Node script that only waits on an empty timer.
     */
    private static final Pattern NODE_SLEEP = Pattern.compile("setTimeout\\(\\s*(\\(\\)\\s*=>\\s*\\{\\s*}|function\\s*\\(\\)\\s*\\{\\s*})\\s*,\\s*\\d+\\s*\\);?");

    /**
     * Programs that only say something, which a sleep may be chained with and still be only a sleep.
     */
    private static final Set<String> SAYING = Set.of("echo", "true", ":", "write-output", "write-host");

    /**
     * A Python statement that only prints a literal.
     */
    private static final Pattern PYTHON_PRINT = Pattern.compile("print\\((\"[^\"]*\"|'[^']*')?\\)");

    /**
     * The hosts a {@code ping} may target and still be a sleep.
     */
    private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "localhost", "::1");

    /**
     * Trailing redirections that do not change what a command does.
     */
    private static final Set<String> REDIRECTIONS = Set.of(">", ">>", "nul", "NUL", "/dev/null", ">nul", ">NUL", ">/dev/null", "2>&1", "2>/dev/null", "2>nul", "1>nul");

    /**
     * The flags {@code ping} takes its count with.
     */
    private static final Set<String> PING_COUNT_FLAGS = Set.of("-n", "-c");

    /**
     * The flags {@code node} takes a script with.
     */
    private static final Set<String> NODE_EVAL_FLAGS = Set.of("-e", "--eval");

    /**
     * The flags {@code cmd} takes a command with.
     */
    private static final Set<String> CMD_RUN_FLAGS = Set.of("/c", "/k");

    /**
     * The flags PowerShell takes a command with.
     */
    private static final Set<String> POWERSHELL_RUN_FLAGS = Set.of("-command", "-c");

    /**
     * The executable suffix stripped from a Windows program name.
     */
    private static final String EXE_SUFFIX = ".exe";

    // endregion

    // region Constructors

    /**
     * Prevents instantiation of this static utility.
     */
    private SleepCommands() {
    }

    // endregion

    // region Public methods

    /**
     * Tells whether a shell command line only sleeps: every command it chains with {@code &&}, {@code ;} or a new line
     * is a sleep.
     *
     * @param commandLine command line as a shell tool receives it
     * @return {@code true} when it does nothing but sleep
     */
    public static boolean onlySleeps(String commandLine) {
        if (commandLine == null || commandLine.isBlank()) {
            return false;
        }

        var commands = split(commandLine);
        // "sleep 600 && echo done" is the same wait: saying something afterwards is not work.
        return commands.stream().anyMatch(SleepCommands::onlySleeps) && commands.stream().allMatch(command -> onlySleeps(command) || onlySays(command));
    }

    /**
     * Tells whether an argument vector only sleeps, directly or through a shell that runs a sleep.
     *
     * @param argv program and arguments, as {@code run_command} receives them
     * @return {@code true} when it does nothing but sleep
     */
    public static boolean onlySleeps(List<String> argv) {
        var words = new ArrayList<>(argv);
        while (!words.isEmpty() && REDIRECTIONS.contains(words.getLast())) {
            words.removeLast();
        }

        if (words.isEmpty()) {
            return false;
        }

        var rest = words.subList(1, words.size());
        return switch (program(words.getFirst())) {
            case "sleep" -> !rest.isEmpty() && rest.stream().allMatch(word -> DURATION.matcher(word).matches());
            case "start-sleep" -> rest.stream().anyMatch(word -> NUMBER.matcher(word).matches())
                    && rest.stream().allMatch(word -> NUMBER.matcher(word).matches() || word.startsWith("-"));
            case "timeout" -> rest.stream().anyMatch(word -> NUMBER.matcher(word).matches())
                    && rest.stream().allMatch(word -> NUMBER.matcher(word).matches() || word.equalsIgnoreCase("/t") || word.equalsIgnoreCase("/nobreak"));
            case "ping" -> rest.size() == 3 && PING_COUNT_FLAGS.contains(rest.get(0)) && NUMBER.matcher(rest.get(1)).matches() && LOOPBACK.contains(rest.get(2));
            case "python", "python3", "py" -> rest.size() == 2 && rest.get(0).equals("-c") && pythonOnlySleeps(rest.get(1));
            case "node" -> rest.size() == 2 && NODE_EVAL_FLAGS.contains(rest.get(0)) && NODE_SLEEP.matcher(rest.get(1).trim()).matches();
            case "sh", "bash", "zsh" -> rest.size() == 2 && rest.get(0).equals("-c") && onlySleeps(rest.get(1));
            case "cmd" -> afterFlag(rest, CMD_RUN_FLAGS).map(SleepCommands::onlySleeps).orElse(false);
            case "powershell", "pwsh" -> afterFlag(rest, POWERSHELL_RUN_FLAGS).map(SleepCommands::onlySleeps).orElse(false);
            default -> false;
        };
    }

    // endregion

    // region Recognition

    /**
     * Tells whether a command only says something.
     *
     * @param command program and arguments
     * @return {@code true} for an echo-like program
     */
    private static boolean onlySays(List<String> command) {
        return SAYING.contains(program(command.getFirst()));
    }

    /**
     * Reduces a program word to its lower-case name, without directory or {@code .exe}.
     *
     * @param word the first word of a command
     * @return the program name
     */
    private static String program(String word) {
        var path = word.replace('\\', '/');
        var name = path.substring(path.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        return name.endsWith(EXE_SUFFIX) ? name.substring(0, name.length() - EXE_SUFFIX.length()) : name;
    }

    /**
     * Tells whether Python code only imports {@code time}, prints literals and sleeps, and sleeps at least once.
     *
     * @param code the code given to {@code python -c}
     * @return {@code true} when it only sleeps
     */
    private static boolean pythonOnlySleeps(String code) {
        var sleeps = false;
        for (var statement : code.split("[;\\n]")) {
            var trimmed = statement.trim();
            if (trimmed.isEmpty() || PYTHON_PRINT.matcher(trimmed).matches()) {
                continue;
            }

            if (!PYTHON_SLEEP.matcher(trimmed).matches()) {
                return false;
            }

            sleeps |= trimmed.contains("sleep(");
        }

        return sleeps;
    }

    /**
     * Returns the command a shell is told to run: everything after its run-this flag, joined back into one line.
     *
     * @param arguments the shell's arguments
     * @param flags     the lower-case flags that take a command
     * @return the command, or empty when no flag is followed by one
     */
    private static Optional<String> afterFlag(List<String> arguments, Set<String> flags) {
        for (var index = 0; index < arguments.size(); index++) {
            if (flags.contains(arguments.get(index).toLowerCase(Locale.ROOT))) {
                return index + 1 < arguments.size() ? Optional.of(String.join(" ", arguments.subList(index + 1, arguments.size()))) : Optional.empty();
            }
        }

        return Optional.empty();
    }

    // endregion

    // region Splitting

    /**
     * Splits a command line into its chained commands, each into words; quotes group words and are removed.
     *
     * @param commandLine the command line
     * @return the commands, none of them empty
     */
    private static List<List<String>> split(String commandLine) {
        var commands = new ArrayList<List<String>>();
        var words = new ArrayList<String>();
        var word = new StringBuilder();
        char quote = 0;
        var inWord = false;
        for (var index = 0; index < commandLine.length(); index++) {
            var next = commandLine.charAt(index);
            if (quote != 0) {
                if (next == quote) {
                    quote = 0;
                } else {
                    word.append(next);
                }
            } else if (next == '"' || next == '\'') {
                quote = next;
                inWord = true;
            } else if (Character.isWhitespace(next) && next != '\n') {
                inWord = endWord(words, word, inWord);
            } else if (next == ';' || next == '\n' || (next == '&' && index + 1 < commandLine.length() && commandLine.charAt(index + 1) == '&')) {
                inWord = endWord(words, word, inWord);
                endCommand(commands, words);
                index += next == '&' ? 1 : 0;
            } else {
                word.append(next);
                inWord = true;
            }
        }
        endWord(words, word, inWord);
        endCommand(commands, words);
        return commands;
    }

    /**
     * Ends the word being read, if any.
     *
     * @param words  the words of the current command
     * @param word   the characters of the word being read, cleared
     * @param inWord whether a word is being read
     * @return {@code false}, the new value of {@code inWord}
     */
    private static boolean endWord(List<String> words, StringBuilder word, boolean inWord) {
        if (inWord) {
            words.add(word.toString());
            word.setLength(0);
        }
        return false;
    }

    /**
     * Ends the command being read, if it has any words.
     *
     * @param commands the commands read so far
     * @param words    the words of the current command, cleared
     */
    private static void endCommand(List<List<String>> commands, List<String> words) {
        if (!words.isEmpty()) {
            commands.add(List.copyOf(words));
            words.clear();
        }
    }

    // endregion
}
