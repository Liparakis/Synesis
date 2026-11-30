package org.synesis.cli.command.project;

import java.io.IOException;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;

import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.ErrorShape;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.coordination.domain.policy.PolicyEntries.PolicyName;
import org.synesis.link.identity.OperatorKeyException;
import org.synesis.workspace.application.ProjectApplicationService.ProjectApplicationException;
import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.project.ProjectPolicyService;
import org.synesis.workspace.application.project.ProjectPolicyService.AdoptionChoice;
import org.synesis.workspace.application.project.ProjectPolicyService.Decided;

/**
 * What every command that writes an owner decision shares (ADR-0104, Part A): asking a person for the operator key's
 * passphrase at the terminal, signing, and printing what was decided. These commands run in a person's own terminal;
 * none can be run by the MCP server or the daemon, and an agent's command has no terminal to type a passphrase at.
 */
final class OperatorDecisions {

    // region Constants

    /**
     * The fewest characters a new passphrase may have.
     */
    private static final int MINIMUM_PASSPHRASE = 8;

    // endregion

    // region Constructors

    /**
     * Not instantiable.
     */
    private OperatorDecisions() {
    }

    // endregion

    // region Package methods

    /**
     * Signs the decisions, asking the person for the operator key's passphrase.
     *
     * @param runtime   CLI runtime
     * @param location  the project
     * @param decisions what to decide
     * @param choice    which copy of the project file a first decision adopts when they differ
     * @return what was written
     * @throws ProjectApplicationException when the decision is refused
     */
    static Decided sign(CliRuntime runtime, ProjectLocation location, Map<PolicyName, String> decisions, Optional<AdoptionChoice> choice)
            throws ProjectApplicationException {
        return ProjectPolicyService.decide(location, newKey -> askPassphrase(runtime, newKey), decisions, choice);
    }

    /**
     * Prints what a signed decision did, after the command printed the policy it changed.
     *
     * @param runtime CLI runtime
     * @param decided what was written
     */
    static void printDecided(CliRuntime runtime, Decided decided) {
        decided.adopted().ifPresent(adopted -> {
            runtime.terminal().stdout("POLICY_BASELINE=SIGNED");
            // The key the project now trusts for good: check it is the one you just made. A baseline written by anyone
            // else shows another ID in 'synesis project policy show'.
            runtime.terminal().stdout("OPERATOR_KEY=" + decided.operatorKeyId());
            if (!decided.operatorWords().isEmpty()) {
                runtime.terminal().stdout("OPERATOR_WORDS=" + String.join(" ", decided.operatorWords()));
                runtime.terminal().stdout("OPERATOR_WORDS_NOTE=Write these 24 words down now; they are shown once and stored nowhere. "
                        + "'synesis project policy restore-key' puts the operator key back with them if the key file or its passphrase is lost.");
            }
            if (adopted.validation() != null) {
                runtime.terminal().stdout("POLICY_ADOPTED=validation");
            }
            if (adopted.alsoInLane()) {
                runtime.terminal().stdout("POLICY_ADOPTED=validation.alsoInLane");
            }
            if (adopted.reviewMandatory()) {
                runtime.terminal().stdout("POLICY_ADOPTED=review");
            }
        });
        runtime.terminal().stdout("POLICY_REVISION=" + decided.revision());
        if (decided.written() > 0) {
            runtime.terminal().stdout("DECISION_ENTRY=" + decided.entry());
        }
    }

    /**
     * Prints a refusal in the shape of ADR-0103 and returns the exit code.
     *
     * @param runtime CLI runtime
     * @param failure the refusal
     * @return the exit code
     */
    static int refuse(CliRuntime runtime, ProjectApplicationException failure) {
        if (ErrorShape.explains(failure.code())) {
            ErrorShape.print(runtime.terminal()::stderr, failure.code());
            runtime.terminal().stderr("REASON=" + failure.getMessage());
        } else {
            ProjectValidationCommand.printFailure(runtime, failure);
        }
        return ExitCodes.LOCAL_CONFIGURATION;
    }

    /**
     * Prints the refusal of a gate's policy accessor, which is unchecked because every gate reads policy through one
     * door: the signed log cannot be read, or this member has not received the owner's baseline.
     *
     * @param runtime CLI runtime
     * @param failure the refusal
     * @return the exit code
     */
    static int refuse(CliRuntime runtime, IllegalStateException failure) {
        String code = failure instanceof org.synesis.workspace.application.project.PolicyUnavailableException
                ? org.synesis.workspace.application.project.PolicyUnavailableException.CODE : org.synesis.workspace.application.project.PolicyNotReceivedException.CODE;
        ErrorShape.print(runtime.terminal()::stderr, code);
        runtime.terminal().stderr("REASON=" + (failure.getCause() == null ? failure.getMessage() : failure.getCause().getMessage()));
        return ExitCodes.LOCAL_CONFIGURATION;
    }

    /**
     * Restores the operator key from its 24 words, asking the person for the words and a new passphrase at the
     * terminal; the words are read like a passphrase, never from a pipe, an argument or the environment.
     *
     * @param runtime  CLI runtime
     * @param location the project
     * @return the restored key's ID
     * @throws ProjectApplicationException when the restore is refused
     * @throws IOException                 when the terminal cannot be read
     */
    static String restore(CliRuntime runtime, ProjectLocation location) throws ProjectApplicationException, IOException {
        char[] words = runtime.terminal().readSecret("Type the operator key's 24 words on one line: ");
        if (words == null) {
            throw new ProjectApplicationException("OPERATOR_KEY_UNAVAILABLE", "The words must be typed at a terminal, and none could be asked for");
        }

        // The service wipes the words once it has read them
        return ProjectPolicyService.restoreOperatorKey(location, words, newKey -> askPassphrase(runtime, "New passphrase for the restored operator key: ", true));
    }

    // endregion

    // region Helpers

    /**
     * Asks for the operator key's passphrase, explaining the key first when it is new.
     */
    private static char[] askPassphrase(CliRuntime runtime, boolean newKey) throws IOException {
        return askPassphrase(runtime, newKey
                ? "This project has no operator key yet. It signs your decisions about validation, review and the sandbox, and is kept encrypted under a passphrase you type here.\nNew operator key passphrase: "
                : "Operator key passphrase: ", newKey);
    }

    /**
     * Asks for a passphrase, twice for a new key; a refused new one is cleared before the refusal is thrown.
     */
    private static char[] askPassphrase(CliRuntime runtime, String prompt, boolean newKey) throws IOException {
        // The explanation is part of the prompt, so it appears only where a person is there to read it.
        char[] first = runtime.terminal().readSecret(prompt);
        if (first == null || !newKey) {
            return first;
        }
        char[] again = runtime.terminal().readSecret("Repeat the passphrase: ");
        try {
            if (first.length < MINIMUM_PASSPHRASE || again == null || !Arrays.equals(first, again)) {
                Arrays.fill(first, '\0');
                throw new OperatorKeyException(first.length < MINIMUM_PASSPHRASE ? "OPERATOR_PASSPHRASE_TOO_SHORT" : "OPERATOR_PASSPHRASE_MISMATCH");
            }
            return first;
        } finally {
            if (again != null) {
                Arrays.fill(again, '\0');
            }
        }
    }

    // endregion
}
