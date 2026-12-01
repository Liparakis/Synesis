package org.synesis.mcp.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.agent.session.AgentSessionService;
import org.synesis.workspace.application.provider.ProviderManualService;
import org.synesis.workspace.application.provider.ProviderSessionBindingService;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.lifecycle.process.GitProcessRunner;

/**
 * Proves that a JSON-RPC notification is never answered nor run as a tool call, and that an internal error answers a
 * fixed message whose correlation token leads to the detail on standard error.
 */
final class McpProtocolHandlerProposalFixTest {

    /**
     * The provider the project is set up for.
     */
    private static final String PROVIDER = "codex";

    /**
     * An internal-error answer: the fixed text and a UUID, nothing from the failure.
     */
    private static final Pattern INTERNAL_ERROR = Pattern.compile("Internal error, reference ([0-9a-f-]{36})");

    /**
     * A {@code tools/call} without an ID gets no answer and binds no session, while the same call with an ID does.
     *
     * @param temp the temporary directory
     * @throws Exception when the project cannot be set up
     */
    @Test
    void toolCallNotificationIsNeitherAnsweredNorRun(@TempDir Path temp) throws Exception {
        var previousUserHome = System.getProperty("user.home");
        System.setProperty("user.home", temp.resolve("home").toString());
        try {
            var project = Files.createDirectories(temp.resolve("project"));
            GitProcessRunner.run(project, "init");
            GitProcessRunner.run(project, "config", "user.name", "Notification Test");
            GitProcessRunner.run(project, "config", "user.email", "notification@example.test");
            Files.writeString(project.resolve("README.md"), "# Notification\n");
            GitProcessRunner.run(project, "add", ".");
            GitProcessRunner.run(project, "commit", "-m", "baseline");
            var location = new ProjectApplicationService().init(project).location();
            McpProviderTestSupport.install(location, PROVIDER);
            new ProviderManualService().install(PROVIDER);
            var connection = "notification-connection";
            var handler = new McpProtocolHandler(new AgentSessionService(), project, PROVIDER, connection);
            var call = "\"method\":\"tools/call\",\"params\":{\"name\":\"ensure_session\",\"arguments\":{}}";

            assertNull(handler.handleMessage("{\"jsonrpc\":\"2.0\"," + call + "}"));
            assertTrue(new ProviderSessionBindingService().find(location, PROVIDER, connection).isEmpty());

            assertNotNull(handler.handleMessage("{\"jsonrpc\":\"2.0\",\"id\":1," + call + "}"));
            assertTrue(new ProviderSessionBindingService().find(location, PROVIDER, connection).isPresent());
        } finally {
            if (previousUserHome == null) {
                System.clearProperty("user.home");
            } else {
                System.setProperty("user.home", previousUserHome);
            }
        }
    }

    /**
     * A handler failure answers the fixed text and a token, and the failure's own message appears only on standard error,
     * next to that token.
     *
     * @param temp the temporary directory
     */
    @Test
    @SuppressWarnings("unchecked")
    void internalErrorAnswersFixedMessageAndLogsDetailUnderItsToken(@TempDir Path temp) {
        var handler = new McpProtocolHandler(new AgentSessionService(), temp, PROVIDER, "internal-error-connection");
        var log = new ByteArrayOutputStream();
        var previousErr = System.err;
        String response;
        System.setErr(new PrintStream(log, true, StandardCharsets.UTF_8));
        try {
            // Initialize parameters that are not an object fail inside the handler
            response = handler.handleMessage("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"initialize\",\"params\":\"not-an-object\"}");
        } finally {
            System.setErr(previousErr);
        }

        var error = (Map<String, Object>) ((Map<String, Object>) ProviderJson.parse(response)).get("error");
        var message = (String) error.get("message");
        var matcher = INTERNAL_ERROR.matcher(message);
        assertTrue(matcher.matches(), message);
        var logged = log.toString(StandardCharsets.UTF_8);
        assertTrue(logged.contains("reference " + matcher.group(1) + ": java.lang.ClassCastException"), logged);
        assertFalse(message.contains("ClassCastException"), message);
        assertEquals(-32603, ((Number) error.get("code")).intValue());
    }
}
