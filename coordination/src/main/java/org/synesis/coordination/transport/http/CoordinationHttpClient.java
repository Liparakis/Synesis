package org.synesis.coordination.transport.http;

import java.io.IOException;
import java.io.Serial;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.synesis.coordination.domain.command.CoordinationCommand;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.exception.CoordinationNullException;

/**
 * Minimal JDK HTTP client of one coordinator's loopback routes: it submits signed commands and replays or follows
 * the event stream. A non-200 answer is always an {@link IOException}, so a caller never mistakes a refusal for an
 * applied command.
 */
public final class CoordinationHttpClient {

    // region Constants

    /**
     * How long a connection to the coordinator may take to open.
     */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);

    /**
     * How long a command or a replay may take to be answered.
     */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

    /**
     * Timeout of a stream followed without a duration, long enough to never end one that is in use.
     */
    private static final Duration UNBOUNDED_STREAM = Duration.ofDays(1);

    /**
     * Attempts of a replay, which a coordinator that is just starting can refuse at the connection.
     */
    private static final int REPLAY_ATTEMPTS = 3;

    /**
     * Pause between replay attempts.
     */
    private static final long REPLAY_RETRY_MILLIS = 50L;

    // region Fields

    /**
     * The coordinator base URI, ending in {@code /}.
     */
    private final URI endpoint;

    /**
     * The JDK client every request goes through.
     */
    private final HttpClient client;

    // region Constructors

    /**
     * Creates a client for one coordinator endpoint.
     *
     * @param endpoint coordinator base URI
     */
    public CoordinationHttpClient(URI endpoint) {
        this.endpoint = CoordinationNullException.requireNonNull(endpoint, "endpoint").resolve("/");
        this.client = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    }

    // region Public methods

    /**
     * Submits one already signed command.
     *
     * @param command command envelope
     * @return coordinator event
     * @throws IOException          transport or coordinator failure
     * @throws InterruptedException interrupted request
     */
    public PredictionEvent submit(CoordinationCommand command) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(endpoint.resolve("command"))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofByteArray(command.encoded()))
                .build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) {
            throw new CoordinationException("coordination command rejected: " + new String(response.body(), StandardCharsets.UTF_8));
        }

        return PredictionEvent.decode(response.body());
    }

    /**
     * Replays durable events after an exclusive sequence cursor.
     *
     * @param after exclusive sequence cursor
     * @return ordered events
     * @throws IOException          transport or malformed-event failure
     * @throws InterruptedException interrupted request
     */
    public List<PredictionEvent> replayAfter(long after) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(endpoint + "events?after=" + after + "&once=true")).timeout(REQUEST_TIMEOUT).GET().build();
        var response = sendWithRetry(request);
        if (response.statusCode() != 200) {
            throw new CoordinationException("event replay failed: " + response.statusCode());
        }

        List<PredictionEvent> result = new ArrayList<>();
        for (var line : response.body().split("\\R")) {
            var event = EventFrames.decode(line);
            if (event != null) {
                result.add(event);
            }
        }
        return result;
    }

    /**
     * Follows the live event stream with an optional bounded duration.
     *
     * @param after           exclusive sequence cursor
     * @param durationSeconds maximum stream duration, or zero for a long-lived stream
     * @param consumer        ordered event consumer
     * @throws IOException          transport or malformed-event failure
     * @throws InterruptedException interrupted stream
     */
    public void follow(long after, int durationSeconds, Consumer<PredictionEvent> consumer) throws IOException, InterruptedException {
        CoordinationNullException.requireNonNull(consumer, "consumer");
        // One second over the duration, so the server's own end of a bounded stream is seen before the timeout
        var timeout = durationSeconds > 0 ? Duration.ofSeconds(durationSeconds + 1L) : UNBOUNDED_STREAM;
        var request = HttpRequest.newBuilder(URI.create(endpoint + "events?after=" + after)).timeout(timeout).GET().build();
        HttpResponse<java.util.stream.Stream<String>> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofLines());
        } catch (HttpTimeoutException timedOut) {
            if (durationSeconds > 0) {
                return;
            }

            throw timedOut;
        }

        if (response.statusCode() != 200) {
            throw new CoordinationException("event stream failed: " + response.statusCode());
        }

        try (var lines = response.body()) {
            lines.forEach(line -> {
                try {
                    var event = EventFrames.decode(line);
                    if (event != null) {
                        consumer.accept(event);
                    }
                } catch (IOException malformed) {
                    throw new EventStreamFailure(malformed);
                }
            });
        } catch (EventStreamFailure failure) {
            throw failure.cause;
        }
    }

    // region Private helpers

    /**
     * Sends a replay request, trying again after a failed connection up to {@link #REPLAY_ATTEMPTS} times.
     *
     * @param request the replay request
     * @return the response of the first attempt that reached the coordinator
     * @throws IOException          the failure of the last attempt
     * @throws InterruptedException interrupted while waiting to try again
     */
    private HttpResponse<String> sendWithRetry(HttpRequest request) throws IOException, InterruptedException {
        IOException last = null;
        for (var attempt = 0; attempt < REPLAY_ATTEMPTS; attempt++) {
            try {
                return client.send(request, HttpResponse.BodyHandlers.ofString());
            } catch (IOException failure) {
                last = failure;
                Thread.sleep(REPLAY_RETRY_MILLIS);
            }
        }
        throw last;
    }

    /**
     * Carries a malformed-event failure out of the line consumer, which cannot throw a checked exception.
     */
    private static final class EventStreamFailure extends RuntimeException {

        /**
         * Serialization version of this never-serialized carrier.
         */
        @Serial
        private static final long serialVersionUID = 1L;

        /**
         * The failure rethrown to the caller of {@link #follow}.
         */
        private final IOException cause;

        /**
         * Wraps one failure.
         *
         * @param cause the failure to carry
         */
        private EventStreamFailure(IOException cause) {
            this.cause = cause;
        }
    }
}
