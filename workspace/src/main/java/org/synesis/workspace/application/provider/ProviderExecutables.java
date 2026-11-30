package org.synesis.workspace.application.provider;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Finds a provider's executable on a search path and turns a command into something the platform
 * can start. Starting an agent and discovering one must resolve the executable the same way, or
 * Synesis would report an agent as found that it then cannot start.
 *
 * <p>On Windows a script shim is started through {@code cmd.exe}, which reads its line as a command of its own. An
 * argument the interpreter would expand or split even inside quotes is refused rather than escaped, so no argument
 * can change what the line runs.</p>
 */
public final class ProviderExecutables {

    // region Constants

    /**
     * Characters that make {@code cmd.exe} treat an unquoted argument as more than one, or as an operator.
     */
    private static final Pattern CMD_QUOTED = Pattern.compile("[\\s<>&|^]");

    /**
     * Characters {@code cmd.exe} acts on even inside quotes: a quote ends the quoting, a percent sign expands a
     * variable, and a line break ends the command.
     */
    private static final Pattern CMD_UNSAFE = Pattern.compile("[\"%\\r\\n]");

    /**
     * The extensions Windows starts by bare name, in the order they are tried. Provider tools are also shipped as
     * {@code .cmd} shims.
     */
    private static final List<String> WINDOWS_EXTENSIONS = List.of(".exe", ".cmd", ".bat");

    /**
     * The one extension of a Windows binary, which starts without the interpreter.
     */
    private static final String WINDOWS_BINARY = ".exe";

    /**
     * The interpreter and its switches: no AutoRun commands, strip only the outer quotes, run the line.
     */
    private static final List<String> CMD_PREFIX = List.of("cmd.exe", "/d", "/s", "/c");

    // endregion

    // region Constructors

    /**
     * Not instantiable: every operation is static.
     */
    private ProviderExecutables() {
    }

    // endregion

    // region Public operations

    /**
     * Finds an executable by name on a search path.
     *
     * <p>Windows starts only {@code .exe} files by bare name and provider tools are also shipped as
     * {@code .cmd} shims, so those extensions are tried in that order. Elsewhere the file must be
     * executable. Nothing is read from the file.</p>
     *
     * @param name         executable name without extension
     * @param pathVariable the search path, separated by the platform's path separator; may be {@code null}
     * @param windows      whether to resolve as Windows does
     * @return the first match in search-path order, or empty
     */
    public static Optional<Path> find(String name, String pathVariable, boolean windows) {
        if (pathVariable == null) {
            return Optional.empty();
        }

        for (var directory : pathVariable.split(File.pathSeparator)) {
            if (directory.isBlank()) {
                continue;
            }

            for (var extension : windows ? WINDOWS_EXTENSIONS : List.of("")) {
                try {
                    var candidate = Path.of(directory, name + extension);
                    if (Files.isRegularFile(candidate) && (windows || Files.isExecutable(candidate))) {
                        return Optional.of(candidate);
                    }
                } catch (InvalidPathException ignored) {
                    // A malformed search-path entry cannot hold the executable
                }
            }
        }

        return Optional.empty();
    }

    /**
     * Resolves a command's executable so a script shim can be started as reliably as a binary.
     *
     * <p>The arguments passed to the command interpreter are built by Synesis from validated tokens and
     * paths, never from a prompt. Other platforms start the command as it is.</p>
     *
     * @param command      argv whose first element is the executable name
     * @param pathVariable the search path; may be {@code null}
     * @param windows      whether to resolve as Windows does
     * @return argv that can be given to a process builder
     * @throws IOException when the executable is not on the search path or an argument cannot be quoted safely
     */
    public static List<String> command(List<String> command, String pathVariable, boolean windows) throws IOException {
        if (!windows) {
            return command;
        }

        var name = command.getFirst();
        var found = find(name, pathVariable, true).orElseThrow(() -> new IOException("provider executable not found on PATH: " + name));
        var resolved = new ArrayList<>(command);
        resolved.set(0, found.toAbsolutePath().toString());
        if (found.getFileName().toString().endsWith(WINDOWS_BINARY)) {
            return resolved;
        }

        var shim = new ArrayList<>(CMD_PREFIX);
        shim.add(interpreterLine(resolved));
        return List.copyOf(shim);
    }

    // endregion

    // region Helpers

    /**
     * Builds the one line {@code cmd.exe} runs. The interpreter reads {@code < > & | ^} outside quotes as its own
     * operators (a Codex hook's trust key holds {@code <} and {@code >}), and {@code /c} alone strips the first and
     * last quote of a line that starts with one, which breaks a shim in a folder with a space. So the line goes as one
     * argument under {@code /s}, which strips only the quotes around it, with each argument that holds a space or an
     * operator quoted inside it.
     *
     * @param arguments the resolved argv
     * @return the quoted line
     * @throws IOException when an argument holds a character the interpreter acts on even inside quotes
     */
    private static String interpreterLine(List<String> arguments) throws IOException {
        var line = new StringBuilder("\"");
        for (var argument : arguments) {
            if (argument.contains("\"")) {
                throw new IOException("a provider argument holds a quote: " + argument);
            }

            if (CMD_UNSAFE.matcher(argument).find()) {
                throw new IOException("a provider argument holds a character the command interpreter expands: " + argument);
            }

            line.append(line.length() == 1 ? "" : " ").append(CMD_QUOTED.matcher(argument).find() ? "\"" + argument + "\"" : argument);
        }
        return line.append('"').toString();
    }

    // endregion
}
