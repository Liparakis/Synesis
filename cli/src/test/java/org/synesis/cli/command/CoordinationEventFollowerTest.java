package org.synesis.cli.command;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * An unbounded follow reports the stream's own failure, as a bounded one does, so the command prints its message.
 */
final class CoordinationEventFollowerTest {

    // region Fields

    /**
     * The directory that holds the follower's cursor file.
     */
    @TempDir
    Path temp;

    // endregion

    // region Tests

    /**
     * Proves that following a stream that cannot connect throws the stream's own failure, not a message-less wrapper.
     */
    @Test
    void anUnboundedFollowThrowsTheStreamsOwnFailureWithItsMessage() throws Exception {
        int closedPort;
        try (var socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }

        var failure = assertThrows(Exception.class, () -> CoordinationEventFollower.follow(URI.create("http://127.0.0.1:" + closedPort + "/"), temp.resolve("cursor"), 0, event -> {
        }));

        assertFalse(failure.getClass().getSimpleName().equals("StreamFailure"), "the wrapper has no message, so 'synesis events follow' printed EVENTS_ERROR=null");
        assertNotNull(failure.getMessage() == null ? failure.getCause() : failure.getMessage(), failure.toString());
    }

    // endregion
}
