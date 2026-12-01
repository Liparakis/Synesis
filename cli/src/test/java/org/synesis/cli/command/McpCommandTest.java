package org.synesis.cli.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.cli.daemon.ProjectRuntime;
import org.synesis.cli.terminal.ConsoleTerminal;
import org.synesis.coordination.persistence.ReplicationSettings;
import org.synesis.workspace.application.ProjectApplicationService;

/**
 * An interactive agent's MCP server starts the runtime of a project shared with another computer, which nothing else
 * starts after a reboot, and leaves a single computer's project alone.
 */
final class McpCommandTest {

    // region Constants

    /**
     * The project-relative directory that holds the replication settings of the coordination store.
     */
    private static final String COORDINATION_DIRECTORY = ".synesis/coordination";

    // endregion

    // region Fields

    /**
     * The directory that holds the project.
     */
    @TempDir
    Path tmp;

    /**
     * The root of the initialized project.
     */
    private Path root;

    /**
     * The projects whose runtime the command asked to start.
     */
    private final List<Path> ensured = new ArrayList<>();

    /**
     * What the command printed on standard output, which belongs to the MCP protocol.
     */
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    /**
     * What the command printed on standard error.
     */
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    /**
     * The terminal that writes to the captured streams.
     */
    private final ConsoleTerminal terminal = new ConsoleTerminal(new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));

    // endregion

    // region Setup

    /**
     * Initializes a project before each test.
     */
    @BeforeEach
    void project() throws Exception {
        root = Files.createDirectories(tmp.resolve("project"));
        new ProjectApplicationService().init(root);
    }

    // endregion

    // region Tests

    /**
     * Proves that a shared project's runtime is started from a nested directory, for the project root, with nothing
     * printed.
     */
    @Test
    void aStoppedRuntimeOfASharedProjectIsStartedFromAnyDirectoryInsideIt() throws Exception {
        ReplicationSettings.leader(Set.of("member-node")).write(Files.createDirectories(root.resolve(COORDINATION_DIRECTORY)));
        var inside = Files.createDirectories(root.resolve("src/deep"));

        assertTrue(McpCommand.ensureSharedRuntime(new ProjectApplicationService(), inside, ensured::add, terminal));

        assertEquals(List.of(root.toRealPath()), ensured.stream().map(path -> realPath(path)).toList());
        assertEquals("", out.toString(StandardCharsets.UTF_8), "standard output belongs to the protocol");
        assertEquals("", err.toString(StandardCharsets.UTF_8));
    }

    /**
     * Proves that a project with no replication settings starts no runtime.
     */
    @Test
    void aSingleComputerProjectStartsNothing() {
        assertFalse(McpCommand.ensureSharedRuntime(new ProjectApplicationService(), root, ensured::add, terminal));

        assertEquals(List.of(), ensured);
    }

    /**
     * Proves that a directory outside any project starts no runtime and prints nothing on standard error.
     */
    @Test
    void aDirectoryThatIsNotAProjectStartsNothingAndSaysNothing() throws Exception {
        var elsewhere = Files.createDirectories(tmp.resolve("elsewhere"));

        assertFalse(McpCommand.ensureSharedRuntime(new ProjectApplicationService(), elsewhere, ensured::add, terminal));

        assertEquals(List.of(), ensured);
        assertEquals("", err.toString(StandardCharsets.UTF_8));
    }

    /**
     * Proves that a runtime that fails to start is reported on standard error only, as an unavailable line with its
     * reason.
     */
    @Test
    void aRuntimeThatCannotStartIsReportedOnStandardErrorOnly() throws Exception {
        ReplicationSettings.leader(Set.of("member-node")).write(Files.createDirectories(root.resolve(COORDINATION_DIRECTORY)));
        ProjectRuntime unavailable = project -> {
            throw new IOException("daemon_not_ready");
        };

        assertFalse(McpCommand.ensureSharedRuntime(new ProjectApplicationService(), root, unavailable, terminal));

        assertEquals(List.of("SYNESIS_MCP_RUNTIME=UNAVAILABLE reason=daemon_not_ready"), err.toString(StandardCharsets.UTF_8).lines().toList());
        assertEquals("", out.toString(StandardCharsets.UTF_8));
    }

    // endregion

    // region Helpers

    /**
     * Resolves a path to its real path, rethrowing the I/O failure unchecked.
     */
    private static Path realPath(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    // endregion
}
