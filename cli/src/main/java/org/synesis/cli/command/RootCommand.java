package org.synesis.cli.command;

import org.synesis.cli.daemon.BuildInfo;
import picocli.CommandLine.Command;
import picocli.CommandLine.IVersionProvider;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ScopeType;
import picocli.CommandLine.Spec;

/**
 * Root Picocli command; no arguments prints help.
 */
@Command(name = "synesis", mixinStandardHelpOptions = true, versionProvider = RootCommand.class,
        description = "Coordinate people and coding agents working on one Git project.",
        footer = {"", "Run 'synesis <command> --help' for details on a command."})
public final class RootCommand implements Runnable, IVersionProvider {

    // region Fields

    /**
     * This command's specification, used to print its usage.
     */
    @Spec
    private CommandSpec spec;

    /**
     * Print stable KEY=VALUE lines for scripts. This is already the default when output is not a terminal.
     *
     * <p>Declared here so every command accepts and documents the flag; the output mode itself is chosen before
     * parsing, because it decides which terminal the commands are given.</p>
     */
    @Option(names = "--porcelain", scope = ScopeType.INHERIT,
            description = "Print stable KEY=VALUE lines for scripts. This is already the default when output is not a terminal.")
    private boolean porcelain;

    /**
     * With --help or help: list every command, grouped, not only the everyday ones.
     */
    @Option(names = "--all", description = "With --help or help: list every command, grouped, not only the everyday ones.")
    private boolean all;

    // endregion

    // region Constructors

    /**
     * Creates the root command.
     */
    public RootCommand() {
    }

    // endregion

    // region Public methods

    /**
     * Makes this command's help list every command instead of the everyday ones.
     */
    public void listEveryCommand() {
        all = true;
    }

    /**
     * Whether this command's help lists every command.
     *
     * @return true after {@code --all} or {@code help --all}
     */
    public boolean listsEveryCommand() {
        return all;
    }

    /**
     * Prints root help for an empty invocation.
     */
    @Override
    public void run() {
        spec.commandLine()
                .usage(spec.commandLine()
                        .getOut());
    }

    /**
     * Returns the line {@code --version} prints.
     *
     * @return the version line
     */
    @Override
    public String[] getVersion() {
        return new String[]{"synesis " + BuildInfo.version()};
    }

    // endregion
}
