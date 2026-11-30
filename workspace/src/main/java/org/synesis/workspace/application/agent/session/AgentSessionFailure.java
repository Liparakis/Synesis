package org.synesis.workspace.application.agent.session;

import java.io.Serial;
import org.synesis.workspace.agent.AgentResponse;
import org.synesis.workspace.agent.AgentStatus;
import org.synesis.workspace.application.workspace.ReadinessResult;

/**
 * A refusal raised while resolving a session context that {@link AgentSessionService#ensureSession}
 * reports with its own public reason.
 *
 * <p>It stays an {@link IllegalStateException} with the historical message because callers outside
 * this package read that message.</p>
 */
final class AgentSessionFailure extends IllegalStateException {

    // region Constants

    /**
     * Serialization version of this exception type.
     */
    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * The message prefix of a readiness refusal, followed by the readiness service's internal reason.
     */
    private static final String READINESS_PREFIX = "Workspace readiness failed: ";

    /**
     * The shape a readiness reason must have to be shown as the diagnostic: a bounded upper-case code, never free text.
     */
    private static final String DIAGNOSTIC_CODE = "[A-Z][A-Z0-9_]{2,63}";

    /**
     * The diagnostic shown in place of a readiness reason that is not code-shaped.
     */
    private static final String UNVERIFIED = "WORKSPACE_UNVERIFIED";

    // endregion

    // region Fields

    /**
     * The public reason of this refusal.
     */
    private final Code code;

    /**
     * The code-shaped diagnostic to show, or {@code null} for none.
     */
    private final String diagnostic;

    /**
     * The readiness answer to return as it is, or {@code null} to build one from the code. Transient because a
     * response is not serializable and is only read in the process that raised this.
     */
    private final transient AgentResponse answer;

    // endregion

    // region Constructors

    /**
     * Creates a refusal.
     *
     * @param code       public reason
     * @param message    historical exception message
     * @param diagnostic code-shaped diagnostic, or {@code null}
     * @param answer     readiness answer to return as it is, or {@code null}
     */
    private AgentSessionFailure(Code code, String message, String diagnostic, AgentResponse answer) {
        super(message);
        this.code = code;
        this.diagnostic = diagnostic;
        this.answer = answer;
    }

    // endregion

    // region Package methods

    /**
     * Creates a refusal whose message is the code's name.
     *
     * @param code public reason
     * @return the refusal
     */
    static AgentSessionFailure of(Code code) {
        return new AgentSessionFailure(code, code.name(), null, null);
    }

    /**
     * The workspace is not ready for a reason other than provider configuration. Only a code-shaped
     * reason is surfaced as the diagnostic. A readiness answer that asks for a person ({@code blocked})
     * is kept whole, so that ensuring the session says what every other operation says.
     *
     * @param readiness the failed readiness result
     * @return the refusal
     */
    static AgentSessionFailure workspaceNotReady(ReadinessResult readiness) {
        var internalReason = readiness.internalReason();
        var diagnostic = internalReason.matches(DIAGNOSTIC_CODE) ? internalReason : UNVERIFIED;
        var answer = readiness.response().status() == AgentStatus.BLOCKED ? readiness.response() : null;
        return new AgentSessionFailure(Code.WORKSPACE_NOT_READY, READINESS_PREFIX + internalReason, diagnostic, answer);
    }

    /**
     * Returns the public reason.
     *
     * @return the code
     */
    Code code() {
        return code;
    }

    /**
     * Returns the diagnostic to show.
     *
     * @return the code-shaped diagnostic, or {@code null}
     */
    String diagnostic() {
        return diagnostic;
    }

    /**
     * Returns the readiness answer to return as it is.
     *
     * @return the answer, or {@code null} to build one from the diagnostic
     */
    AgentResponse answer() {
        return answer;
    }

    // endregion

    // region Types

    /**
     * Refusals with a public reason of their own.
     */
    enum Code {

        /**
         * The repository cannot be checked out into an isolated worktree.
         */
        REPOSITORY_NOT_PORTABLE,

        /**
         * The provider is not admitted to work in this project.
         */
        PROVIDER_INTEGRATION_REQUIRED,

        /**
         * The provider's configuration conflicts with what the project expects.
         */
        PROVIDER_CONFIGURATION_CONFLICT,

        /**
         * The assigned workspace failed readiness for another reason.
         */
        WORKSPACE_NOT_READY
    }

    // endregion
}
