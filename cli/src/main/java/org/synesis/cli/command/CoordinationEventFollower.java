package org.synesis.cli.command;

import java.io.Serial;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.transport.http.CoordinationHttpClient;

/**
 * Shared durable-cursor SSE follower for supervisor and events commands.
 *
 * <p>The cursor is written after each event, with an atomic replace where the file system allows it, so a restart
 * resumes after the last event handled. A bounded follow runs the stream on its own thread, because the stream's own
 * timeout ends only the wait for its first response.</p>
 */
public final class CoordinationEventFollower {

    // region Constants

    /**
     * How long a bounded follow waits for its stream to stop once interrupted.
     */
    private static final long STOP_WAIT_MILLIS = 2_000L;

    // endregion

    // region Constructors

    /**
     * Not instantiable.
     */
    private CoordinationEventFollower() {
    }

    // endregion

    // region Public methods

    /**
     * Follows the coordination event stream for the requested duration.
     *
     * @param endpoint        coordination HTTP endpoint
     * @param cursorPath      durable cursor path
     * @param durationSeconds maximum follow duration, or zero or less to follow until the stream ends
     * @param consumer        event consumer
     * @throws Exception if following fails, with the stream's own failure
     */
    public static void follow(URI endpoint, Path cursorPath, int durationSeconds, Consumer<PredictionEvent> consumer) throws Exception {
        var initial = readCursor(cursorPath);
        Runnable stream = () -> {
            try {
                new CoordinationHttpClient(endpoint).follow(initial, 0, event -> {
                    consumer.accept(event);
                    writeCursor(cursorPath, event.sequence());
                });
            } catch (Exception failure) {
                if (!Thread.currentThread().isInterrupted()) {
                    throw new StreamFailure(failure);
                }
            }
        };
        if (durationSeconds <= 0) {
            try {
                stream.run();
            } catch (StreamFailure failure) {
                // Unwrapped as on the bounded path, so the caller reports the stream's message rather than none
                throw failure.cause;
            }

            return;
        }

        var failure = new AtomicReference<Throwable>();
        var follower = Thread.ofPlatform().name("synesis-coordination-follow").daemon().start(() -> {
            try {
                stream.run();
            } catch (Throwable error) {
                failure.set(error);
            }
        });
        follower.join(durationSeconds * 1000L);
        if (follower.isAlive()) {
            follower.interrupt();
            follower.join(STOP_WAIT_MILLIS);
        }

        var error = failure.get();
        if (error instanceof StreamFailure streamFailure) {
            throw streamFailure.cause;
        }

        if (error instanceof Exception exception) {
            throw exception;
        }
    }

    /**
     * Reads a durable event cursor, defaulting to zero when absent.
     *
     * @param path durable cursor path
     * @return cursor sequence
     * @throws Exception if the cursor cannot be read
     */
    public static long readCursor(Path path) throws Exception {
        if (Files.notExists(path)) {
            return 0;
        }

        return Long.parseLong(Files.readString(path, StandardCharsets.US_ASCII).trim());
    }

    // endregion

    // region Helpers

    /**
     * Replaces the cursor file with {@code cursor}.
     */
    private static void writeCursor(Path path, long cursor) {
        try {
            Files.createDirectories(path.toAbsolutePath().normalize().getParent());
            var temp = path.resolveSibling(path.getFileName() + ".tmp");
            Files.writeString(temp, Long.toString(cursor), StandardCharsets.US_ASCII);
            try {
                Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception failure) {
            throw new IllegalStateException("CURSOR_WRITE_FAILED", failure);
        }
    }

    // endregion

    /**
     * Carries a stream failure out of the {@link Runnable} that runs the stream, to be unwrapped for the caller.
     */
    private static final class StreamFailure extends RuntimeException {

        /**
         * Serialization version of this exception.
         */
        @Serial
        private static final long serialVersionUID = 1L;

        /**
         * The stream's own failure.
         */
        private final Exception cause;

        /**
         * Wraps a stream failure.
         */
        private StreamFailure(Exception cause) {
            this.cause = cause;
        }
    }
}
