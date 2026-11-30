package org.synesis.workspace.application.provider;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.provider.codex.CodexTomlConfiguration;
import org.synesis.workspace.provider.ProviderIntegration;

import static org.synesis.workspace.application.provider.ProviderConfigurationFiles.atomicWrite;
import static org.synesis.workspace.application.provider.ProviderConfigurationFiles.readObject;

/**
 * Owns provider MCP configuration installation and removal. Only the {@code synesis} server entry is Synesis's: every
 * other entry and key of the file is left as it was, and a Codex file this build cannot safely edit is reported rather
 * than rewritten.
 */
final class ProviderMcpConfigurationService {

    // region Constants

    /**
     * The key of a JSON MCP configuration's server table.
     */
    private static final String SERVERS = "mcpServers";

    /**
     * The name of Synesis's own server entry.
     */
    private static final String SYNESIS_SERVER = "synesis";

    /**
     * The project-local Codex MCP file earlier builds wrote, removed once the user-wide entry exists.
     */
    private static final String OBSOLETE_CODEX_PROJECT_FILE = ".codex/mcp.json";

    /**
     * The Codex inspection outcomes that make the user-wide file unsafe to edit.
     */
    private static final Set<CodexTomlConfiguration.Outcome> UNSAFE_OUTCOMES = Set.of(CodexTomlConfiguration.Outcome.MALFORMED, CodexTomlConfiguration.Outcome.DUPLICATE_SYNSESIS_ENTRY,
            CodexTomlConfiguration.Outcome.UNSUPPORTED_SCHEMA);

    // endregion

    // region Operations

    /**
     * Ensures the Synesis MCP entry exists in the provider configuration.
     *
     * @param location the project
     * @param provider the provider
     * @param launcher the MCP launcher the entry runs
     * @return {@code UNSUPPORTED}, {@code UNCHANGED}, {@code INSTALLED}, or {@code MALFORMED_CONFIG} when the file
     *         cannot be read or safely edited
     */
    String ensure(ProjectLocation location, ProviderIntegration provider, Path launcher) {
        var configPath = provider.mcpConfigurationPath(location.root());
        if (configPath == null) {
            return "UNSUPPORTED";
        }

        try {
            return provider.usesGlobalMcpConfiguration() ? ensureGlobal(location, configPath, launcher) : ensureLocal(location, provider, configPath, launcher);
        } catch (Exception failure) {
            return "MALFORMED_CONFIG";
        }
    }

    /**
     * Removes the Synesis MCP entry from the provider configuration, leaving the file as it is when that fails.
     *
     * @param location the project
     * @param provider the provider
     */
    void remove(ProjectLocation location, ProviderIntegration provider) {
        var configPath = provider.mcpConfigurationPath(location.root());
        if (configPath == null || !Files.exists(configPath)) {
            return;
        }

        try {
            if (provider.usesGlobalMcpConfiguration()) {
                CodexTomlConfiguration.remove(configPath);
                cleanObsoleteProjectFile(location.root().resolve(OBSOLETE_CODEX_PROJECT_FILE));
            } else {
                removeEntry(configPath, false);
            }
        } catch (Exception ignored) {
            // Uninstall reports the hook removal; a configuration it cannot edit stays the user's to fix
        }
    }

    /**
     * Removes only Codex's user-wide Synesis MCP entry.
     *
     * @param provider the provider
     * @return {@code REMOVED} or {@code NOT_PRESENT}
     * @throws IOException              when the file is not safe to edit or cannot be written
     * @throws IllegalArgumentException when the provider has no user-wide entry
     */
    String removeGlobal(ProviderIntegration provider) throws IOException {
        var configPath = provider.mcpConfigurationPath(Path.of("."));
        if (configPath == null || !Files.exists(configPath)) {
            return "NOT_PRESENT";
        }

        if (!provider.usesGlobalMcpConfiguration()) {
            throw new IllegalArgumentException("global MCP removal is only supported for Codex");
        }

        if (UNSAFE_OUTCOMES.contains(CodexTomlConfiguration.inspect(configPath, null).outcome())) {
            throw new IOException("Codex MCP configuration is not safe to edit");
        }

        return CodexTomlConfiguration.remove(configPath) ? "REMOVED" : "NOT_PRESENT";
    }

    // endregion

    // region Helpers

    /**
     * Writes Codex's user-wide entry, then removes the project-local file earlier builds wrote.
     *
     * @param location   the project
     * @param configPath the user-wide file
     * @param launcher   the MCP launcher the entry runs
     * @return {@code UNCHANGED}, {@code INSTALLED}, or {@code MALFORMED_CONFIG}
     * @throws IOException when the file cannot be read or written
     */
    private String ensureGlobal(ProjectLocation location, Path configPath, Path launcher) throws IOException {
        var before = CodexTomlConfiguration.inspect(configPath, launcher);
        if (UNSAFE_OUTCOMES.contains(before.outcome())) {
            return "MALFORMED_CONFIG";
        }

        var after = CodexTomlConfiguration.upsert(configPath, launcher);
        cleanObsoleteProjectFile(location.root().resolve(OBSOLETE_CODEX_PROJECT_FILE));
        return before.outcome() == CodexTomlConfiguration.Outcome.UP_TO_DATE && after.outcome() == CodexTomlConfiguration.Outcome.UP_TO_DATE ? "UNCHANGED" : "INSTALLED";
    }

    /**
     * Writes the provider's project-local JSON entry when it differs from the managed one.
     *
     * @param location   the project
     * @param provider   the provider
     * @param configPath the project-local file
     * @param launcher   the MCP launcher the entry runs
     * @return {@code UNCHANGED} or {@code INSTALLED}
     * @throws IOException when the file cannot be read or written
     */
    private String ensureLocal(ProjectLocation location, ProviderIntegration provider, Path configPath, Path launcher) throws IOException {
        var managedEntry = provider.managedMcpServer(launcher, location.root());
        var root = readObject(configPath);
        var servers = copyOf(root.get(SERVERS));
        if (managedEntry.equals(servers.get(SYNESIS_SERVER))) {
            return "UNCHANGED";
        }

        servers.put(SYNESIS_SERVER, managedEntry);
        root.put(SERVERS, servers);
        atomicWrite(configPath, ProviderJson.write(root) + System.lineSeparator());
        return "INSTALLED";
    }

    /**
     * Removes the project-local Codex MCP file's Synesis entry, deleting the file when nothing else is left in it. A
     * file that cannot be read or written is left as it is.
     *
     * @param path the obsolete file
     */
    private void cleanObsoleteProjectFile(Path path) {
        if (!Files.exists(path)) {
            return;
        }

        try {
            removeEntry(path, true);
        } catch (Exception ignored) {
            // The file is obsolete either way; a user who edited it into something unreadable keeps it
        }
    }

    /**
     * Removes the Synesis server entry from a JSON MCP configuration, dropping a server table it leaves empty. A file
     * without a server table is not written.
     *
     * @param path            the file
     * @param deleteWhenEmpty whether to delete a file the removal leaves empty, instead of writing {@code {}}
     * @throws IOException when the file cannot be read or written
     */
    private void removeEntry(Path path, boolean deleteWhenEmpty) throws IOException {
        var root = readObject(path);
        var value = root.get(SERVERS);
        if (!(value instanceof Map<?, ?>)) {
            return;
        }

        var servers = copyOf(value);
        servers.remove(SYNESIS_SERVER);
        if (servers.isEmpty()) {
            root.remove(SERVERS);
        } else {
            root.put(SERVERS, servers);
        }

        if (deleteWhenEmpty && root.isEmpty()) {
            Files.deleteIfExists(path);
        } else {
            atomicWrite(path, ProviderJson.write(root) + System.lineSeparator());
        }
    }

    /**
     * Copies a server table, or starts an empty one when the value is not a table.
     *
     * @param value the parsed value
     * @return a mutable copy in the original order
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> copyOf(Object value) {
        return value instanceof Map<?, ?> map ? new LinkedHashMap<>((Map<String, Object>) map) : new LinkedHashMap<>();
    }

    // endregion
}
