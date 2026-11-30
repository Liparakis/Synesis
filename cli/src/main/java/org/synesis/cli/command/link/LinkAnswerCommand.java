package org.synesis.cli.command.link;

import java.io.IOException;
import java.util.Map;

import org.synesis.cli.bootstrap.CliRuntime;

import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

/**
 * Gives a waiting invitation the answer of the computer that joined it, which is needed when the two computers are on
 * different networks and cannot find each other from the invitation alone.
 */
@Command(name = "answer", description = "Give a waiting invitation the joining computer's answer link.", mixinStandardHelpOptions = true)
public final class LinkAnswerCommand extends LinkOperationCommand {

    // region Fields

    /**
     * OPERATION_ID printed by 'synesis link invite'.
     */
    @Parameters(index = "0", arity = "1", description = "OPERATION_ID printed by 'synesis link invite'.")
    private String operation;

    /**
     * The synesis://answer/... link printed by 'synesis link join' on the other computer.
     */
    @Parameters(index = "1", arity = "1", description = "The synesis://answer/... link printed by 'synesis link join' on the other computer.")
    private String answer;

    // endregion

    // region Constructors

    /**
     * Creates the command.
     *
     * @param runtime composed runtime
     */
    public LinkAnswerCommand(CliRuntime runtime) {
        super(runtime);
    }

    /**
     * Creates the command with its collaborators given, so a test can replace them.
     *
     * @param runtime composed CLI runtime
     * @param source opens the project runtime's control plane
     * @param pollMillis time between polls of the runtime
     */
    LinkAnswerCommand(CliRuntime runtime, RuntimeControl.Source source, long pollMillis) {
        super(runtime, source, pollMillis);
    }

    // endregion

    // region Package methods

    /**
     * Hands the answer link to the runtime.
     *
     * @param control the runtime's control plane
     * @return the operation to wait for
     * @throws IOException when the runtime cannot be reached
     * @throws RuntimeControl.Rejected when the runtime refuses the answer
     */
    @Override
    String begin(RuntimeControl control) throws IOException, RuntimeControl.Rejected {
        try {
            control.command("answer", Map.of("operationId", operation, "answerUri", answer));
        } catch (RuntimeControl.Rejected unknown) {
            // An answer pasted after the invitation ended is told why it ended, not only that the operation is gone.
            if (!"OPERATION_NOT_FOUND".equals(unknown.code()) || endedOperation(control, operation) == null) {
                throw unknown;
            }
        }
        runtime.terminal().stdout("OPERATION_ID=" + operation);
        return operation;
    }

    // endregion
}
