package org.synesis.workspace.application.provider.continuity;

import java.util.Objects;

/**
 * Adapter-private durable managed attachment metadata.
 *
 * <p>Only the SHA-256 proof hash is stored. The record references the existing
 * binding and exact provider thread; it is not a replacement coordination identity.</p>
 *
 * @param schemaVersion        durable record schema version
 * @param projectId            existing Synesis project identity
 * @param provider             canonical provider identifier
 * @param mode                 provider continuity mode
 * @param bindingSessionId     existing provider binding session
 * @param threadId             exact provider thread, or {@code null} while a first generation is
 *                             pending
 * @param generation           attachment generation fence
 * @param proofHash            SHA-256 hash of the attachment proof
 * @param runtimeHomeId        opaque isolated runtime-home identity
 * @param status               attachment lifecycle state
 * @param revision             adapter-private record revision
 * @param updatedAtEpochMillis record update time
 */
public record ManagedAttachmentRecord(int schemaVersion, String projectId, String provider, ProviderContinuityMode mode, String bindingSessionId, String threadId, long generation, String proofHash, String runtimeHomeId,
                                      Status status, long revision, long updatedAtEpochMillis) {

    // region Constants

    /**
     * Current durable record format.
     */
    public static final int CURRENT_SCHEMA_VERSION = 1;

    // endregion

    // region Constructors

    /**
     * Validates the durable format and bounded fields.
     */
    public ManagedAttachmentRecord {
        if (schemaVersion != CURRENT_SCHEMA_VERSION) {
            throw new IllegalArgumentException("unsupported managed attachment format");
        }

        requireText(projectId, "projectId");
        requireText(provider, "provider");
        Objects.requireNonNull(mode, "mode");
        requireText(bindingSessionId, "bindingSessionId");
        if (threadId == null && status != Status.PENDING_ACTIVATION) {
            throw new IllegalArgumentException("threadId is required outside pending activation");
        }

        if (threadId != null) {
            requireText(threadId, "threadId");
        }
        if (generation < 1) {
            throw new IllegalArgumentException("generation must be positive");
        }

        requireHex(proofHash);
        requireText(runtimeHomeId, "runtimeHomeId");
        Objects.requireNonNull(status, "status");
        if (revision < 1 || updatedAtEpochMillis <= 0) {
            throw new IllegalArgumentException("invalid managed attachment revision");
        }
    }

    // endregion

    // region Package methods

    /**
     * Returns the next revision with another lifecycle state.
     *
     * @param next new lifecycle state
     * @return updated record
     */
    ManagedAttachmentRecord withStatus(Status next) {
        return new ManagedAttachmentRecord(schemaVersion, projectId, provider, mode, bindingSessionId, threadId, generation, proofHash, runtimeHomeId, next, revision + 1L, System.currentTimeMillis());
    }

    /**
     * Returns the next revision bound to the provider thread the managed App Server created.
     *
     * @param boundThreadId exact provider thread
     * @return updated record
     */
    ManagedAttachmentRecord withThread(String boundThreadId) {
        return new ManagedAttachmentRecord(schemaVersion, projectId, provider, mode, bindingSessionId, boundThreadId, generation, proofHash, runtimeHomeId, status, revision + 1L, System.currentTimeMillis());
    }

    /**
     * Returns the next generation, which carries a new proof, runtime home, and state.
     *
     * @param nextThreadId  provider thread of the new generation
     * @param nextProofHash hash of the new generation's proof
     * @param nextHomeId    runtime home of the new generation
     * @param next          lifecycle state of the new generation
     * @return updated record
     */
    ManagedAttachmentRecord nextGeneration(String nextThreadId, String nextProofHash, String nextHomeId, Status next) {
        return new ManagedAttachmentRecord(CURRENT_SCHEMA_VERSION, projectId, provider, mode, bindingSessionId, nextThreadId, generation + 1L, nextProofHash, nextHomeId, next, revision + 1L,
                System.currentTimeMillis());
    }

    // endregion

    // region Helpers

    /**
     * Refuses a missing, blank or oversized text component.
     *
     * @param value the value
     * @param label its name in the refusal
     * @throws IllegalArgumentException when the value is not usable
     */
    private static void requireText(String value, String label) {
        Objects.requireNonNull(value, label);
        if (value.isBlank() || value.length() > 8_192) {
            throw new IllegalArgumentException(label + " is invalid");
        }
    }

    /**
     * Refuses a proof hash that is not a SHA-256 hex digest, so a raw proof can never be stored in its place.
     *
     * @param value the hash
     * @throws IllegalArgumentException when it is not a digest
     */
    private static void requireHex(String value) {
        requireText(value, "proofHash");
        if (!value.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException("proofHash is not a SHA-256 digest");
        }
    }

    // endregion

    // region Types

    /**
     * Durable attachment lifecycle states.
     */
    public enum Status {
        /**
         * Current attachment is accepted.
         */
        ACTIVE,
        /**
         * Proof exists but the trusted provider-thread join is not complete.
         */
        PENDING_ACTIVATION,
        /**
         * No current process is attached, but replacement may be authenticated.
         */
        DISCONNECTED,
        /**
         * Binding or logical session is terminal and cannot be revived.
         */
        TERMINAL
    }

    // endregion
}
