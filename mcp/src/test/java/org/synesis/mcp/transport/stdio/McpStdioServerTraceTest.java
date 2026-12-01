package org.synesis.mcp.transport.stdio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.mcp.application.McpProtocolHandler;
import org.synesis.workspace.application.agent.session.AgentSessionService;

/**
 * The opt-in trace records how long Synesis held each answered request, so the onboarding measurement (ADR-0103) can
 * separate it from the model's time, without recording what was asked or answered.
 */
class McpStdioServerTraceTest {

    // region Constants

    /**
     * Matches one well-formed trace line: the method, the tool, a millisecond start time and a microsecond duration.
     */
    private static final Pattern CALL = Pattern.compile("mcp_call method=(\\S+) tool=(\\S+) started_epoch_ms=\\d{13} duration_micros=\\d+");

    // endregion

    // region Fields

    /**
     * The temporary directory that holds the trace file and serves as the project root.
     */
    @TempDir
    Path tmp;

    // endregion

    // region Tests

    /**
     * Proves that every answered request is traced with its method and tool, a notification is not, and no argument
     * value is recorded.
     */
    @Test
    void everyAnsweredRequestIsTracedWithItsMethodAndToolAndNothingElse() throws Exception {
        Path trace = tmp.resolve("trace.log");
        String input = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}\n"
                + "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"no_such_tool\",\"arguments\":{\"secret\":\"do-not-trace\"}}}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"bad name\\nwith newline\"}}\n";

        run(input, trace);

        List<String> calls = Files.readAllLines(trace).stream().filter(line -> line.startsWith("mcp_call ")).toList();
        assertEquals(4, calls.size(), "the notification has no answer, so it has no line: " + calls);
        calls.forEach(line -> assertTrue(CALL.matcher(line).matches(), line));
        assertTrue(calls.get(0).contains("method=initialize tool=?"), calls.get(0));
        assertTrue(calls.get(1).contains("method=tools/list tool=?"), calls.get(1));
        assertTrue(calls.get(2).contains("method=tools/call tool=no_such_tool "), calls.get(2));
        assertTrue(calls.get(3).contains("method=tools/call tool=? "), "a tool name that is not a plain identifier is not copied: " + calls.get(3));
        assertFalse(Files.readString(trace).contains("do-not-trace"));
    }

    /**
     * Proves that a method containing a newline is traced as unknown, so a request cannot forge a trace line.
     */
    @Test
    void aMethodThatIsNotAPlainNameIsNotCopiedIntoTheTrace() throws Exception {
        Path trace = tmp.resolve("trace.log");

        run("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"x\\nmcp_call method=forged\"}\n", trace);

        List<String> calls = Files.readAllLines(trace).stream().filter(line -> line.startsWith("mcp_call ")).toList();
        assertEquals(1, calls.size(), "a newline in the method must not start a line of its own: " + calls);
        assertTrue(calls.get(0).startsWith("mcp_call method=? tool=? "), calls.get(0));
    }

    /**
     * Proves that no trace file is created when tracing is not enabled.
     */
    @Test
    void withoutATraceFileNothingIsWritten() throws Exception {
        run("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}\n", null);

        assertFalse(Files.exists(tmp.resolve("trace.log")));
    }

    // endregion

    // region Helpers

    /**
     * Runs the stdio server over the given input and checks that it exits cleanly and answers.
     */
    private void run(String input, Path trace) {
        var handler = new McpProtocolHandler(new AgentSessionService(), tmp, "codex", "conn-trace", false, null);
        var out = new ByteArrayOutputStream();
        var server = new McpStdioServer(handler, new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream()), trace);
        assertEquals(0, server.run());
        assertTrue(out.size() > 0);
    }

    // endregion
}
