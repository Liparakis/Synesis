package org.synesis.cli.daemon;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.synesis.workspace.infrastructure.json.ProviderJson;

/**
 * Bounded wire contract for the installation daemon's authenticated local requests.
 *
 * <p>The protocol is deliberately smaller than a general RPC system. It is a single JSON object per line and carries
 * no project authority material. Every field is bounded in length, and a field an operation needs is required before
 * the request reaches the daemon.</p>
 */
final class DaemonProtocol {

    // region Constants

    /**
     * Maximum UTF-8 bytes accepted for one request line.
     */
    static final int MAX_REQUEST_BYTES = 8 * 1024;

    /**
     * Maximum characters accepted for the IPC bearer.
     */
    static final int MAX_TOKEN_CHARS = 256;

    /**
     * Maximum characters accepted for an operation name.
     */
    private static final int MAX_OPERATION_CHARS = 32;

    /**
     * Maximum characters accepted for a project path.
     */
    private static final int MAX_PROJECT_CHARS = 4 * 1024;

    /**
     * Maximum characters accepted for a deep-link URI.
     */
    private static final int MAX_URI_CHARS = 64 * 1024;

    /**
     * Maximum characters accepted for a UUID field.
     */
    private static final int MAX_ID_CHARS = 64;

    // endregion

    // region Constructors

    /**
     * Not instantiable.
     */
    private DaemonProtocol() {
    }

    // endregion

    // region Public methods

    /**
     * Parses and validates one request line.
     *
     * @param line request line without its transport newline
     * @return validated request
     * @throws IOException when the line is malformed, oversized, or unsupported
     */
    static Request parse(String line) throws IOException {
        Objects.requireNonNull(line, "line");
        if (line.isBlank() || line.getBytes(StandardCharsets.UTF_8).length > MAX_REQUEST_BYTES) {
            throw new IOException("daemon request is empty or oversized");
        }

        Object value;
        try {
            value = ProviderJson.parse(line);
        } catch (RuntimeException failure) {
            throw new IOException("daemon request is malformed", failure);
        }

        if (!(value instanceof Map<?, ?> map)) {
            throw new IOException("daemon request must be an object");
        }

        var token = boundedText(map, "token", MAX_TOKEN_CHARS, true);
        Operation operation;
        try {
            operation = Operation.valueOf(boundedText(map, "operation", MAX_OPERATION_CHARS, true));
        } catch (IllegalArgumentException failure) {
            throw new IOException("daemon operation is unsupported", failure);
        }

        var project = boundedText(map, "project", MAX_PROJECT_CHARS, operation.needsProject);
        var uri = boundedText(map, "uri", MAX_URI_CHARS, operation == Operation.OPEN_URI);
        var selectionId = uuidText(map, "selectionId", operation.needsSelection);
        var projectId = uuidText(map, "projectId", operation == Operation.SELECT_PROJECT);
        var openBrowser = map.get("openBrowser");
        if (openBrowser != null && !(openBrowser instanceof Boolean)) {
            throw new IOException("openBrowser is invalid");
        }

        return new Request(token, operation, project, uri, selectionId, projectId, !Boolean.FALSE.equals(openBrowser));
    }

    /**
     * Serializes a request for tests and the local client.
     *
     * @param values JSON-compatible request values
     * @return one request line
     */
    static String writeRequest(Map<String, Object> values) {
        return ProviderJson.write(Objects.requireNonNull(values, "values"));
    }

    // endregion

    // region Helpers

    /**
     * Reads a non-blank text field of at most {@code limit} characters.
     *
     * @return the text, or {@code null} when the field is absent and optional
     */
    private static String boundedText(Map<?, ?> map, String field, int limit, boolean required) throws IOException {
        var value = map.get(field);
        if (value == null) {
            if (required) {
                throw new IOException(field + " is required");
            }

            return null;
        }

        if (!(value instanceof String text) || text.isBlank() || text.length() > limit) {
            throw new IOException(field + " is invalid or oversized");
        }

        return text;
    }

    /**
     * Reads a UUID text field.
     *
     * @return the text, or {@code null} when the field is absent and optional
     */
    private static String uuidText(Map<?, ?> map, String field, boolean required) throws IOException {
        var text = boundedText(map, field, MAX_ID_CHARS, required);
        if (text == null) {
            return null;
        }

        try {
            UUID.fromString(text);
            return text;
        } catch (IllegalArgumentException malformed) {
            throw new IOException(field + " is invalid", malformed);
        }
    }

    // endregion

    // region Types

    /**
     * Supported local daemon operations.
     */
    enum Operation {
        /**
         * Open the browser UI through the daemon: on the named project, or, without one, on a project the installation
         * already knows.
         */
        OPEN_UI(false, false),
        /**
         * Open a selected project through the daemon.
         */
        OPEN_PROJECT(true, false),
        /**
         * Start, if needed, the project's runtime and return its endpoint and runtime command token, so a command line
         * client can drive the project's control plane (link invite and join).
         */
        PROJECT_RUNTIME(true, false),
        /**
         * Stop the project's runtime if the daemon holds one, so that it starts again with the project's current
         * replication role. Nothing is started when none runs.
         */
        STOP_PROJECT_RUNTIME(true, false),
        /**
         * Hand a bounded Synesis URI to the daemon.
         */
        OPEN_URI(false, false),
        /**
         * Return non-secret daemon status.
         */
        STATUS(false, false),
        /**
         * Stop the daemon and the project runtimes it started. The installer sends this before it replaces or removes
         * the files the daemon runs from.
         */
        SHUTDOWN(false, false),
        /**
         * Read the safe projection of a pending local project selection.
         */
        GET_SELECTION(false, true),
        /**
         * Claim a pending local project selection.
         */
        SELECT_PROJECT(false, true);

        /**
         * Whether the request must name a project.
         */
        private final boolean needsProject;

        /**
         * Whether the request must name a selection.
         */
        private final boolean needsSelection;

        /**
         * Declares an operation and the fields it requires.
         */
        Operation(boolean needsProject, boolean needsSelection) {
            this.needsProject = needsProject;
            this.needsSelection = needsSelection;
        }
    }

    /**
     * Immutable parsed daemon request.
     *
     * @param token       authenticated local bearer; safe only inside the daemon call
     * @param operation   supported installation operation
     * @param project     normalized project path when the operation targets a project
     * @param uri         bounded Synesis URI when the operation hands off a deep link
     * @param selectionId pending selection identifier, when applicable
     * @param projectId   selected project identifier, when applicable
     * @param openBrowser whether the daemon may open the default browser
     */
    record Request(String token, Operation operation, String project, String uri, String selectionId, String projectId, boolean openBrowser) {

    }

    // endregion
}
