package org.synesis.workspace.application.provider;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.synesis.mcp.contract.McpToolCatalog;

import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.provider.ProviderHookConfiguration.EmptySessionStart;
import org.synesis.workspace.provider.codex.CodexTomlConfiguration;
import org.synesis.workspace.provider.ProviderIntegration;
import org.synesis.workspace.provider.ProviderSupportLevel;
import org.synesis.workspace.infrastructure.json.ProviderJson;

import static org.synesis.workspace.application.provider.ProviderConfigurationFiles.atomicWrite;
import static org.synesis.workspace.application.provider.ProviderConfigurationFiles.metadata;
import static org.synesis.workspace.application.provider.ProviderConfigurationFiles.readObject;
import static org.synesis.workspace.application.provider.ProviderConfigurationFiles.schemaVersion;
import static org.synesis.workspace.application.provider.ProviderHealthProbes.probeMcp;
import static org.synesis.workspace.application.provider.ProviderHealthProbes.syntheticCheck;
import static org.synesis.workspace.application.provider.ProviderHookConfiguration.managedCommandMatches;
import static org.synesis.workspace.application.provider.ProviderHookConfiguration.managedEntries;
import static org.synesis.workspace.application.provider.ProviderHookConfiguration.materializeHook;
import static org.synesis.workspace.application.provider.ProviderHookConfiguration.mergeManagedHooks;
import static org.synesis.workspace.application.provider.ProviderHookConfiguration.removeManagedHooks;
import static org.synesis.workspace.application.provider.ProviderProjectInstructions.retire;
import static org.synesis.workspace.application.provider.ProviderResults.decorate;
import static org.synesis.workspace.application.provider.ProviderResults.failure;
import static org.synesis.workspace.application.provider.ProviderResults.result;
import static org.synesis.workspace.application.provider.ProviderResults.simple;
import static org.synesis.workspace.application.provider.ProviderResults.withValue;

/**
 * Owns provider lifecycle, local metadata, and configuration merging: install, status, uninstall, and the work
 * admission gate. Every operation answers with a {@link ProviderResult} instead of throwing, and a provider ID that is
 * not registered is refused with {@link #EXIT_PROVIDER_UNAVAILABLE} before any file is touched.
 */
public final class ProviderApplicationService {

    // region Constants

    /**
     * Process exit code of a result that names a provider which does not exist, or one that has nothing of the kind
     * asked for (no shared user-level MCP entry). The command-line parser's own usage code (2) is not reused: it
     * means a syntax error (ADR-0103, decision 6).
     */
    public static final int EXIT_PROVIDER_UNAVAILABLE = 20;

    /**
     * Process exit code of a status that found the integration broken. {@code synesis doctor --strict} owns 3 for
     * "a broken local component", so a provider result no longer reuses it (ADR-0103, decision 6).
     */
    public static final int EXIT_PROVIDER_BROKEN = 21;

    /**
     * Process exit code of an install or uninstall that failed, and of a degraded status.
     */
    private static final int EXIT_FAILED = 10;

    /**
     * Process exit code of a status that found the integration degraded.
     */
    private static final int EXIT_DEGRADED = 1;

    /**
     * The result kind of an install.
     */
    private static final String INSTALL_RESULT = "PROVIDER_INSTALL_RESULT";

    /**
     * The result kind of a status.
     */
    private static final String STATUS_RESULT = "PROVIDER_STATUS";

    /**
     * The result kind of an uninstall.
     */
    private static final String UNINSTALL_RESULT = "PROVIDER_UNINSTALL_RESULT";

    /**
     * The code a hook write's failure message carries when it would touch something the user owns.
     */
    private static final String CONFIGURATION_CONFLICT = "PROVIDER_CONFIGURATION_CONFLICT";

    /**
     * The file name of a provider's installed manual.
     */
    private static final String MANUAL_FILE = "SKILL.md";

    // endregion

    // region Fields

    /**
     * Installs and attests the provider manuals.
     */
    private final ProviderManualService manualService = new ProviderManualService();

    /**
     * Writes and removes the providers' MCP server entries.
     */
    private final ProviderMcpConfigurationService mcpConfiguration = new ProviderMcpConfigurationService();

    /**
     * Finds the agents installed on this computer.
     */
    private final ProviderDiscovery discovery;

    // endregion

    // region Constructors

    /**
     * Creates the default provider service.
     */
    public ProviderApplicationService() {
        this(new ProviderDiscovery());
    }

    /**
     * Creates a provider service that finds installed agents through the given discovery, so a test or a
     * caller with its own search path never inspects this computer's.
     *
     * @param discovery agent discovery
     */
    public ProviderApplicationService(ProviderDiscovery discovery) {
        this.discovery = Objects.requireNonNull(discovery, "discovery");
    }

    // endregion

    // region Public operations

    /**
     * Finds the registered agents installed on this computer ({@link ProviderDiscovery}).
     *
     * @return one finding per registered provider
     */
    public List<ProviderDiscovery.Finding> discoverAgents() {
        return discovery.discover();
    }

    /**
     * Resolves the stable or configured launcher path, the one provider hooks run.
     *
     * @return resolved launcher path
     */
    public Path launcherPath() {
        return ProviderLauncherResolution.launcher();
    }

    /**
     * Resolves the MCP launcher of the build the provider hooks run: its native stdio MCP launcher
     * when that build has one, otherwise its CLI launcher (development installs).
     *
     * @return native MCP launcher or development fallback
     */
    public Path mcpLauncherPath() {
        return ProviderLauncherResolution.mcpLauncherPath();
    }

    /**
     * Lists the currently implemented providers.
     *
     * @param location project location
     * @return provider rows
     */
    public List<ProviderRow> list(ProjectLocation location) {
        Objects.requireNonNull(location, "location");
        return ProviderRegistry.providers().stream().map(provider -> new ProviderRow(provider.id(), provider.supportLevel(), Files.exists(metadata(location, provider)) ? "INSTALLED" : "NOT_INSTALLED")).toList();
    }

    /**
     * Installs or updates one provider.
     *
     * @param location project location
     * @param id       provider ID
     * @return structured result
     */
    public ProviderResult install(ProjectLocation location, String id) {
        var provider = ProviderRegistry.find(id);
        if (provider == null) {
            return failure(id, "UNKNOWN_PROVIDER", INSTALL_RESULT, EXIT_PROVIDER_UNAVAILABLE);
        }

        try {
            return installKnown(location, id, provider);
        } catch (IllegalArgumentException failure) {
            return failure(id, "INVALID_CONFIG", INSTALL_RESULT, EXIT_FAILED);
        } catch (Exception failure) {
            return failure(id, isConflict(failure) ? CONFIGURATION_CONFLICT : "INSTALL_FAILED", INSTALL_RESULT, EXIT_FAILED);
        }
    }

    /**
     * Inspects one provider without repairing it.
     *
     * @param location project location
     * @param id       provider ID
     * @return structured result
     */
    public ProviderResult status(ProjectLocation location, String id) {
        var resolvedProvider = ProviderRegistry.find(id);
        var resolvedId = resolvedProvider == null ? id : resolvedProvider.id();
        var result = decorate(location, resolvedId, statusInternal(location, resolvedId), null);
        if (resolvedProvider == null || !resolvedProvider.usesGlobalMcpConfiguration()) {
            return result;
        }

        try {
            var path = resolvedProvider.mcpConfigurationPath(location.root());
            var inspection = CodexTomlConfiguration.inspect(path, mcpLauncherPath());
            var values = new LinkedHashMap<>(result.values());
            values.put("MCP_CONFIG_PATH", path.toString());
            values.put("MCP_CONFIG_STATUS", inspection.outcome().name());
            values.put("MCP_CONFIG_READ_ONLY", "true");
            return new ProviderResult(result.exitCode(), values);
        } catch (Exception ignored) {
            // The hook status remains authoritative when MCP inspection cannot read the file
            return result;
        }
    }

    /**
     * Evaluates whether a provider integration may admit agent work.
     *
     * <p>A project-local MCP entry alone is not an installation: initialization
     * may create that entry before the provider hook and metadata exist. A {@code DEGRADED} state
     * remains admissible, while missing metadata or any broken/unknown status fails closed.</p>
     *
     * @param location initialized project location
     * @param id       canonical provider identifier
     * @return bounded provider work-admission result
     */
    public ProviderWorkAdmission assessWorkAdmission(ProjectLocation location, String id) {
        Objects.requireNonNull(location, "location");
        var result = status(location, id);
        var state = result.values().get("PROVIDER_STATUS");
        var metadataPresent = "true".equalsIgnoreCase(result.values().get("METADATA_PRESENT"));
        var admissibleState = "HEALTHY".equals(state) || "DEGRADED".equals(state);
        return new ProviderWorkAdmission(metadataPresent && admissibleState, state == null ? "UNKNOWN" : state);
    }

    /**
     * Removes, for every provider, the project instruction file an earlier Synesis wrote and that is
     * still Synesis's own (ADR-0103 decision 9). Project initialization calls it so a project
     * initialized before the change loses the file without a provider install.
     *
     * @param projectRoot project root
     * @return the removed files, relative to the project root with {@code /} separators
     * @throws IOException when a Synesis-owned file cannot be read or deleted
     */
    public List<String> retireProjectInstructions(Path projectRoot) throws IOException {
        var removed = new ArrayList<String>();
        var root = projectRoot.toAbsolutePath().normalize();
        for (var provider : ProviderRegistry.providers()) {
            if ("REMOVED".equals(retire(root, provider))) {
                removed.add(root.relativize(provider.retiredProjectInstructions(root).orElseThrow()).toString().replace('\\', '/'));
            }
        }
        return removed;
    }

    /**
     * Uninstalls only the managed hook and local provider metadata.
     *
     * @param location project location
     * @param id       provider ID
     * @return structured result
     */
    public ProviderResult uninstall(ProjectLocation location, String id) {
        var provider = ProviderRegistry.find(id);
        if (provider == null) {
            return failure(id, "UNKNOWN_PROVIDER", UNINSTALL_RESULT, EXIT_PROVIDER_UNAVAILABLE);
        }

        var config = provider.configurationPath(location.root());
        var metadata = metadata(location, provider);
        if (!Files.exists(config) && !Files.exists(metadata)) {
            return simple(UNINSTALL_RESULT, "NOT_INSTALLED", 0);
        }

        try {
            var removed = removeManagedHooks(location.root(), provider);
            if (!provider.usesGlobalMcpConfiguration()) {
                mcpConfiguration.remove(location, provider);
            }
            retire(location.root(), provider);
            Files.deleteIfExists(metadata);
            try {
                new ProviderSessionBindingService().revoke(location, provider.id());
            } catch (ProviderSessionBindingService.BindingException ignored) {
                // Status exposes a broken binding; managed hook removal remains complete
            }
            return simple(UNINSTALL_RESULT, "SUCCESS", 0, "MANAGED_HOOK_REMOVED", Boolean.toString(removed), "GLOBAL_MCP_CONFIG_PRESERVED", Boolean.toString(provider.usesGlobalMcpConfiguration()),
                    "UNRELATED_CONFIGURATION_PRESERVED", "true");
        } catch (IllegalArgumentException failure) {
            return failure(id, "INVALID_CONFIG", UNINSTALL_RESULT, EXIT_FAILED);
        } catch (Exception failure) {
            return failure(id, isConflict(failure) ? CONFIGURATION_CONFLICT : "UNINSTALL_FAILED", UNINSTALL_RESULT, EXIT_FAILED);
        }
    }

    /**
     * Removes the shared user-level Codex MCP entry without changing any project hook.
     *
     * @param id provider identifier
     * @return structured global MCP removal result
     */
    public ProviderResult uninstallGlobalMcpConfiguration(String id) {
        var provider = ProviderRegistry.find(id);
        if (provider == null) {
            return failure(id, "UNKNOWN_PROVIDER", UNINSTALL_RESULT, EXIT_PROVIDER_UNAVAILABLE);
        }

        if (!provider.usesGlobalMcpConfiguration()) {
            return failure(id, "GLOBAL_MCP_UNSUPPORTED", UNINSTALL_RESULT, EXIT_PROVIDER_UNAVAILABLE);
        }

        try {
            var outcome = mcpConfiguration.removeGlobal(provider);
            return simple(UNINSTALL_RESULT, "SUCCESS", 0, "GLOBAL_MCP_CONFIG_STATUS", outcome, "PROJECT_HOOKS_CHANGED", "false");
        } catch (Exception failure) {
            return failure(id, "GLOBAL_MCP_UNINSTALL_FAILED", UNINSTALL_RESULT, EXIT_FAILED);
        }
    }

    /**
     * Ensures provider-neutral Model Context Protocol (MCP) server configuration is installed.
     *
     * @param location project location
     * @param provider provider integration
     * @param launcher stable launcher path
     * @return installation status identifier
     */
    public String ensureMcpConfig(ProjectLocation location, ProviderIntegration provider, Path launcher) {
        return mcpConfiguration.ensure(location, provider, launcher);
    }

    // endregion

    // region Install helpers

    /**
     * Installs a registered provider: checks the launcher, profile, manual and stored state, merges the hooks, writes
     * the MCP entry and the install record, and binds the first session.
     *
     * @param location the project
     * @param id       the provider ID as given
     * @param provider the provider
     * @return the install result
     * @throws Exception when a file cannot be read or written, or a hook write conflicts
     */
    private ProviderResult installKnown(ProjectLocation location, String id, ProviderIntegration provider) throws Exception {
        var launcher = ProviderLauncherResolution.launcher();
        var profile = location.profile();
        if (!Files.isDirectory(profile)) {
            return failure(id, "PROFILE_MISSING", INSTALL_RESULT, EXIT_FAILED);
        }

        if (!Files.isRegularFile(launcher)) {
            return failure(id, "LAUNCHER_MISSING", INSTALL_RESULT, EXIT_FAILED);
        }

        var manual = manualService.install(provider.id());
        if (!manual.valid()) {
            return withValue(failure(id, "MANUAL_INSTALL_FAILED", INSTALL_RESULT, EXIT_FAILED), "MANUAL_REASON", manual.reason());
        }

        var config = provider.configurationPath(location.root());
        var metadataPath = metadata(location, provider);
        if (Files.exists(metadataPath) && !schemaVersion(readObject(metadataPath).get("schemaVersion"))) {
            return failure(id, "OBSOLETE_PROVIDER_STATE", INSTALL_RESULT, EXIT_FAILED);
        }

        var already = mergeInstalledHooks(location, provider, config, launcher, profile) && Files.exists(metadataPath);
        var mcpLauncher = mcpLauncherPath();
        var mcpStatus = ensureMcpConfig(location, provider, mcpLauncher);
        var instructionsStatus = retire(location.root(), provider);
        var health = probeMcp(mcpLauncher, provider.id(), location.root());
        var synthetic = syntheticCheck(provider);
        var syntheticPassed = synthetic.blocked() && synthetic.allowed() && synthetic.validJson();
        var installed = new ProviderMetadata(provider.id(), provider.supportLevel().name(), Instant.now().toString(), absolute(config), absolute(launcher), absolute(mcpLauncher), absolute(profile),
                provider.managedHookId(), mcpStatus, health.status(), manual.version(), manual.contentHash(), manual.wireCompatibilityDigest(), manual.catalogContentDigest(),
                manual.guidanceArtifactDigest(), manualService.skillDirectory(provider.id()).resolve(MANUAL_FILE).toString(), syntheticPassed ? "PASSED" : "FAILED");
        atomicWrite(metadataPath, ProviderJson.write(installed.toMap()) + System.lineSeparator());

        var outcome = syntheticPassed && health.passed() && !provider.requiresRealValidation() ? (already ? "ALREADY_INSTALLED" : "SUCCESS") : "DEGRADED";
        var installedResult = result(provider, outcome, synthetic, config, profile, mcpStatus);
        installedResult = withValue(installedResult, "SYNESIS_MANUAL", "ATTESTED");
        installedResult = withValue(installedResult, "MCP_HEALTH", health.status());
        installedResult = withValue(installedResult, "PROJECT_INSTRUCTIONS", instructionsStatus);
        try {
            var ensured = new ProviderSessionBindingService().ensure(location, provider.id(), null);
            if (ensured.binding().worktreePath() != null) {
                materializeHook(Path.of(ensured.binding().worktreePath()), provider, launcher, profile);
            }
            return decorate(location, provider.id(), installedResult, ensured);
        } catch (ProviderSessionBindingService.BindingException bindingFailure) {
            return decorate(location, provider.id(), installedResult, null);
        }
    }

    /**
     * Merges the managed hooks into the project's hook file.
     *
     * @param location the project
     * @param provider the provider
     * @param config   the hook file
     * @param launcher the launcher the hooks run
     * @param profile  the profile the hooks pass
     * @return whether the file already held exactly the current hooks; always {@code true} for a file shared with the
     *         user, where the install record alone says whether the provider was installed
     * @throws IOException when the file cannot be read or written, or a shared file conflicts
     */
    private static boolean mergeInstalledHooks(ProjectLocation location, ProviderIntegration provider, Path config, Path launcher, Path profile) throws IOException {
        if (provider.sharesHookFileWithUser()) {
            // Codex hook ownership is classified and materialized by the fail-closed path before any provider session
            // authority exists
            materializeHook(location.root(), provider, launcher, profile);
            return true;
        }

        var root = readObject(config);
        var current = mergeManagedHooks(root, provider, launcher, profile, EmptySessionStart.DROP);
        atomicWrite(config, ProviderJson.write(root) + System.lineSeparator());
        return current;
    }

    /**
     * Whether a failure is a hook write refused because it would touch something the user owns.
     *
     * @param failure the failure
     * @return whether its message carries the conflict code
     */
    private static boolean isConflict(Exception failure) {
        return String.valueOf(failure.getMessage()).contains(CONFIGURATION_CONFLICT);
    }

    /**
     * The absolute, normalized text of a path, as the install record stores it.
     *
     * @param path the path
     * @return its absolute text
     */
    private static String absolute(Path path) {
        return path.toAbsolutePath().normalize().toString();
    }

    // endregion

    // region Status helpers

    /**
     * Inspects a provider's hook file, install record and manual, and classifies the integration.
     *
     * @param location the project
     * @param id       the provider ID
     * @return the status result
     */
    private ProviderResult statusInternal(ProjectLocation location, String id) {
        var provider = ProviderRegistry.find(id);
        if (provider == null) {
            return failure(id, "UNKNOWN_PROVIDER", STATUS_RESULT, EXIT_PROVIDER_UNAVAILABLE);
        }

        var config = provider.configurationPath(location.root());
        var metadataPath = metadata(location, provider);
        var manual = manualService.attest(provider.id());
        var metadataPresent = Files.isRegularFile(metadataPath);
        var configPresent = Files.isRegularFile(config);
        if (!metadataPresent && !configPresent) {
            return ProviderResults.status(provider, "NOT_INSTALLED", config, false, 0, false, false, false, 0);
        }

        try {
            Map<String, Object> root = configPresent ? readObject(config) : Map.of();
            var count = configPresent ? managedEntries(root, provider).size() : 0;
            Map<String, Object> stored = metadataPresent ? readObject(metadataPath) : Map.of();
            var metadata = ProviderMetadata.fromMap(stored);
            var schemaValid = !metadataPresent || schemaVersion(stored.get("schemaVersion"));
            var validMetadata = metadataPresent && schemaValid && provider.id().equals(metadata.provider()) && provider.supportLevel().name().equals(metadata.supportLevel());
            var launcherPresent = validMetadata && Files.isRegularFile(Path.of(metadata.launcherPath()));
            var profilePresent = validMetadata && Files.isDirectory(Path.of(metadata.profilePath()));
            var configurationCorrect = count == 1 && launcherPresent && profilePresent && managedCommandMatches(root, provider, Path.of(metadata.launcherPath()), Path.of(metadata.profilePath()));
            if (!schemaValid) {
                return failure(id, "OBSOLETE_PROVIDER_STATE", STATUS_RESULT, EXIT_PROVIDER_BROKEN);
            }

            if (!configPresent) {
                return ProviderResults.status(provider, "BROKEN", config, true, count, launcherPresent, profilePresent, false, EXIT_PROVIDER_BROKEN);
            }

            if (!validMetadata || !configurationCorrect) {
                return ProviderResults.status(provider, "DEGRADED", config, metadataPresent, count, launcherPresent, profilePresent, false, EXIT_DEGRADED);
            }

            return installedStatus(provider, config, count, metadata, manual);
        } catch (IllegalArgumentException failure) {
            return failure(id, "INVALID_CONFIG", STATUS_RESULT, EXIT_PROVIDER_BROKEN);
        } catch (Exception failure) {
            return failure(id, "BROKEN", STATUS_RESULT, EXIT_PROVIDER_BROKEN);
        }
    }

    /**
     * Classifies a correctly configured provider by its synthetic check, its MCP catalog digests and its manual.
     *
     * @param provider the provider
     * @param config   its hook file
     * @param count    how many managed entries the file holds
     * @param metadata its install record
     * @param manual   the manual's attestation
     * @return the status result
     * @throws Exception when the synthetic check cannot run or the installed manual cannot be read
     */
    private ProviderResult installedStatus(ProviderIntegration provider, Path config, int count, ProviderMetadata metadata, ProviderManualService.Attestation manual) throws Exception {
        var synthetic = syntheticCheck(provider);
        var wireCompatible = McpToolCatalog.wireCompatibilityDigest().equals(metadata.wireCompatibilityDigest());
        var catalogFresh = McpToolCatalog.catalogContentDigest().equals(metadata.catalogContentDigest());
        var managedManual = manualService.skillDirectory(provider.id()).resolve(MANUAL_FILE);
        var guidanceValid = manual.valid() && Files.isRegularFile(managedManual) && McpToolCatalog.guidanceArtifactDigest(ProviderManualService.MANUAL_NAME, provider.id(), Files.readAllBytes(managedManual))
                .equals(metadata.guidanceArtifactDigest());
        // A catalog mismatch reads as degraded whatever the synthetic check found, so the person is sent to reinstall
        var state = !wireCompatible ? "DEGRADED" : !(synthetic.blocked() && synthetic.allowed() && synthetic.validJson()) ? "BROKEN" : provider.requiresRealValidation() ? "DEGRADED" : "HEALTHY";
        var result = ProviderResults.status(provider, state, config, true, count, true, true, synthetic.blocked() && synthetic.allowed(), state.equals("HEALTHY") ? 0 : EXIT_DEGRADED);
        result = withValue(result, "SYNESIS_MANUAL", manual.valid() ? "ATTESTED" : manual.reason());
        result = withValue(result, "MCP_WIRE_COMPATIBILITY", wireCompatible ? "CURRENT" : "MCP_CATALOG_MISMATCH");
        result = withValue(result, "MCP_CATALOG_CONTENT", catalogFresh ? "CURRENT" : "CATALOG_CONTENT_STALE");
        result = withValue(result, "GUIDANCE_ARTIFACT", guidanceValid ? "CURRENT" : "GUIDANCE_ARTIFACT_MISMATCH");
        if (!wireCompatible) {
            return withValue(result, "ERROR", "MCP_CATALOG_MISMATCH");
        }

        if (!catalogFresh || !guidanceValid) {
            return withValue(result, "ERROR", "MANAGED_GUIDANCE_STALE");
        }

        return result;
    }

    // endregion

    // region Types

    /**
     * Holds provider MCP health status for readiness reporting.
     *
     * @param passed whether the MCP server answered as expected
     * @param status the health code reported
     */
    record McpHealth(boolean passed, String status) {
    }

    /**
     * Provider list row.
     *
     * @param id           provider ID
     * @param supportLevel maturity
     * @param status       local state
     */
    public record ProviderRow(String id, ProviderSupportLevel supportLevel, String status) {
    }

    /**
     * Result of the provider integration gate used before session admission.
     *
     * @param admitted whether agent work may be admitted
     * @param status   current provider status classification
     */
    public record ProviderWorkAdmission(boolean admitted, String status) {

        /**
         * Validates the bounded status value.
         */
        public ProviderWorkAdmission {
            Objects.requireNonNull(status, "status");
        }
    }

    /**
     * Structured provider operation result.
     *
     * @param exitCode process code
     * @param values   machine-readable fields
     */
    public record ProviderResult(int exitCode, Map<String, String> values) {

        /**
         * Copies the result fields.
         */
        public ProviderResult {
            values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
        }
    }

    // endregion
}
