package org.synesis.workspace.application.provider;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.synesis.mcp.contract.McpToolCatalog;
import org.synesis.projectrecord.domain.ProjectConfig;
import org.synesis.projectrecord.domain.ProjectConstraint;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.constraint.ConstraintApplicationService;
import org.synesis.workspace.application.provider.ProviderApplicationService.McpHealth;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.provider.ProviderIntegration;

import static org.synesis.workspace.application.provider.ProviderConfigurationFiles.object;

/**
 * Runs the checks that tell whether a provider integration actually works: a bounded MCP transport
 * probe against the installed launcher, the synthetic block-and-allow hook check in a throwaway
 * project, and verification of the project's decision records. Each one starts a process or creates
 * files, so the service reports their outcome without owning how they run. It is separate from
 * {@link ProviderApplicationService} so the timeouts and cleanup of those probes stay in one place.
 *
 * <p>A probed process is destroyed before its streams are closed: a read that timed out still holds the reader's
 * lock, so closing the reader first would wait for output the silent process never writes.</p>
 */
final class ProviderHealthProbes {

    // region Constants

    /**
     * How long the probe waits for each MCP response line.
     */
    private static final long READ_TIMEOUT_SECONDS = 10;

    /**
     * How long a destroyed probe process may take to exit before it is killed.
     */
    private static final long EXIT_GRACE_SECONDS = 1;

    /**
     * The MCP initialize request the probe sends, as one JSON-RPC line.
     */
    private static final String INITIALIZE_REQUEST = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},"
            + "\"clientInfo\":{\"name\":\"synesis-installer\",\"version\":\"1\"}}}\n";

    /**
     * The MCP tool listing request the probe sends, as one JSON-RPC line.
     */
    private static final String TOOLS_LIST_REQUEST = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{}}\n";

    /**
     * The environment variable that tells the MCP server which project to serve.
     */
    private static final String PROJECT_ENVIRONMENT = "SYNESIS_MCP_PROJECT";

    /**
     * The prefix of the synthetic project's temporary folder.
     */
    private static final String CHECK_DIRECTORY_PREFIX = "synesis-provider-check-";

    /**
     * The lane of the synthetic project's configuration: an all-zero digest no real lane has.
     */
    private static final String SYNTHETIC_LANE = "sl1-" + "0".repeat(64);

    /**
     * The file the synthetic project protects, so the check can see a write to it blocked.
     */
    private static final String SYNTHETIC_PROTECTED_FILE = "src/protected.txt";

    // endregion

    // region Constructors

    /**
     * Not instantiable: every operation is static.
     */
    private ProviderHealthProbes() {
    }

    // endregion

    // region Probes

    /**
     * Performs a bounded read-only MCP transport probe against the installed launcher.
     *
     * @param launcher native MCP launcher
     * @param provider provider identifier
     * @param project  project root supplied to the server
     * @return probe outcome
     */
    static McpHealth probeMcp(Path launcher, String provider, Path project) {
        Process process = null;
        BufferedWriter writer = null;
        BufferedReader reader = null;
        try {
            var builder = new ProcessBuilder(launcher.toAbsolutePath().normalize().toString(), "mcp", "--provider", provider).redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().put(PROJECT_ENVIRONMENT, project.toAbsolutePath().normalize().toString());
            process = builder.start();
            writer = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
            reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            writer.write(INITIALIZE_REQUEST);
            writer.write(TOOLS_LIST_REQUEST);
            writer.flush();
            var initialize = readWithTimeout(reader);
            var tools = readWithTimeout(reader);
            var initializeResult = object(object(ProviderJson.parse(initialize)).get("result"));
            var toolsResult = object(object(ProviderJson.parse(tools)).get("result"));
            if (initializeResult.isEmpty() || !(toolsResult.get("tools") instanceof List<?> list) || !catalogNamesMatch(list)) {
                return new McpHealth(false, "FAILED:unexpected_tools_or_initialize");
            }

            return new McpHealth(true, "PASSED");
        } catch (TimeoutException failure) {
            return new McpHealth(false, "FAILED:timeout");
        } catch (Exception failure) {
            return new McpHealth(false, "FAILED:" + failure.getClass().getSimpleName());
        } finally {
            stop(process);
            closeQuietly(writer);
            closeQuietly(reader);
        }
    }

    /**
     * Runs the provider's synthetic block-and-allow check in a throwaway project that protects one file, then deletes
     * the project.
     *
     * @param provider the provider
     * @return what the check saw
     * @throws Exception when the throwaway project cannot be made
     */
    static ProviderIntegration.SyntheticCheck syntheticCheck(ProviderIntegration provider) throws Exception {
        var root = Files.createTempDirectory(CHECK_DIRECTORY_PREFIX);
        try {
            var fixture = new ProjectApplicationService().init(root, false).location();
            new ProjectConfig(fixture.projectId(), Set.of(SYNTHETIC_LANE)).save(fixture.profile().resolve("project.conf"));
            new ConstraintApplicationService().create(fixture, "Synthetic protected file", "Synthetic check", SYNTHETIC_PROTECTED_FILE, ProjectConstraint.Effect.BLOCK);
            return provider.syntheticCheck(fixture.profile(), fixture.root());
        } finally {
            deleteTree(root);
        }
    }

    // endregion

    // region Helpers

    /**
     * Reads one response line, giving up after {@link #READ_TIMEOUT_SECONDS}.
     *
     * @param reader the server's output
     * @return the line, or {@code null} at end of stream
     * @throws Exception {@link TimeoutException} when no line arrives in time, or the read's failure
     */
    private static String readWithTimeout(BufferedReader reader) throws Exception {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return reader.readLine();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }).get(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Whether the advertised tools are exactly this build's catalog, by name and in order.
     *
     * @param advertised the server's tool descriptors
     * @return whether they match
     */
    private static boolean catalogNamesMatch(List<?> advertised) {
        var expected = McpToolCatalog.rawNames();
        if (advertised.size() != expected.size()) {
            return false;
        }

        for (var index = 0; index < advertised.size(); index++) {
            if (!(advertised.get(index) instanceof Map<?, ?> descriptor) || !expected.get(index).equals(descriptor.get("name"))) {
                return false;
            }
        }

        return true;
    }

    /**
     * Destroys a probe process, killing it when it does not exit within {@link #EXIT_GRACE_SECONDS}.
     *
     * @param process the process, or {@code null} when it never started
     */
    private static void stop(Process process) {
        if (process == null) {
            return;
        }

        process.destroy();
        try {
            if (!process.waitFor(EXIT_GRACE_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    /**
     * Closes a probe stream, ignoring the failure of a pipe the process already closed.
     *
     * @param stream the stream, or {@code null} when it was never opened
     */
    private static void closeQuietly(Closeable stream) {
        if (stream == null) {
            return;
        }

        try {
            stream.close();
        } catch (IOException ignored) {
            // The process is gone, so its pipe has nothing left to flush
        }
    }

    /**
     * Deletes a folder and everything in it, leaving behind what cannot be deleted.
     *
     * @param root the folder
     * @throws IOException when the folder cannot be walked
     */
    private static void deleteTree(Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // A file still held open stays in the temporary folder, where the system cleans it up
                }
            });
        }
    }

    // endregion
}
