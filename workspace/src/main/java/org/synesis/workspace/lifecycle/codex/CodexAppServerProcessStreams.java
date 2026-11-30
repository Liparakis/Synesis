package org.synesis.workspace.lifecycle.codex;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.synesis.workspace.lifecycle.codex.CodexAppServerLifecycleService.AppServerProcess;
import org.synesis.workspace.lifecycle.codex.protocol.CodexEvidenceJournal;

import static org.synesis.workspace.lifecycle.codex.CodexAppServerPayloadReader.diagnostic;

/**
 * Stateless stream handling for an App Server process: draining stderr into the evidence journal
 * and closing the stdio streams once ownership was lost.
 *
 * <p>Kept apart from {@link CodexAppServerLifecycleService} because both operations act only on
 * the process or journal passed in and never on lifecycle state.
 */
final class CodexAppServerProcessStreams {

    // region Constants

    /**
     * Most stderr text kept before a line ends; older text is dropped so a peer that never ends a line cannot grow it.
     */
    private static final int MAX_PENDING_CHARS = 64 * 1024;

    /**
     * Size of the stderr read buffer.
     */
    private static final int READ_BUFFER_BYTES = 4096;

    // region Constructors

    /**
     * Prevents instantiation of this static utility.
     */
    private CodexAppServerProcessStreams() {
    }

    // region Stream handling

    /**
     * Closes the process's stdout and stdin, ignoring failures, once ownership was lost.
     *
     * @param process the App Server process
     */
    static void closeStreams(AppServerProcess process) {
        try {
            process.process().getInputStream().close();
        } catch (IOException ignored) {
            // Best effort after ownership was lost
        }

        try {
            process.process().getOutputStream().close();
        } catch (IOException ignored) {
            // Best effort after ownership was lost
        }
    }

    /**
     * Drains stderr on a daemon thread to its end, so the child never blocks on a full pipe, offering each batch of
     * complete lines to the journal.
     *
     * @param stderr  process stderr, closed by the drain
     * @param journal evidence journal
     */
    static void drainStderr(InputStream stderr, CodexEvidenceJournal journal) {
        var thread = new Thread(() -> {
            try (stderr) {
                var buffer = new byte[READ_BUFFER_BYTES];
                int read;
                var text = new StringBuilder();
                while ((read = stderr.read(buffer)) >= 0) {
                    text.append(new String(buffer, 0, read, StandardCharsets.UTF_8));
                    if (text.length() > MAX_PENDING_CHARS) {
                        text.delete(0, text.length() - MAX_PENDING_CHARS);
                    }

                    if (text.indexOf("\n") >= 0) {
                        journal.offer("process_stderr", Map.of("text", text.toString()), false);
                        text.setLength(0);
                    }
                }

                if (!text.isEmpty()) {
                    journal.offer("process_stderr", Map.of("text", text.toString()), false);
                }
            } catch (IOException failure) {
                journal.offer("process_stderr_failure", Map.of("diagnostic", diagnostic(failure)), true);
            }
        }, "synesis-codex-stderr-reader");
        thread.setDaemon(true);
        thread.start();
    }
}
