package org.synesis.workspace.application.provider;

import java.util.List;
import java.util.Locale;

import org.synesis.workspace.provider.claude.ClaudeCodeProviderIntegration;
import org.synesis.workspace.provider.codex.CodexProviderIntegration;
import org.synesis.workspace.provider.ProviderIntegration;

/**
 * Static registry for the currently implemented provider integrations. A provider ID matches exactly, ignoring only
 * letter case, so no ID can stand in for another by sharing a prefix with it.
 */
public final class ProviderRegistry {

    // region Constants

    /**
     * The only provider integrations currently installable by Synesis.
     */
    private static final List<ProviderIntegration> PROVIDERS = List.of(new ClaudeCodeProviderIntegration(), new CodexProviderIntegration());

    // endregion

    // region Constructors

    /**
     * Not instantiable: the registry is static.
     */
    private ProviderRegistry() {
    }

    // endregion

    // region Public methods

    /**
     * Returns the deterministic installable provider list.
     *
     * @return provider list
     */
    public static List<ProviderIntegration> providers() {
        return PROVIDERS;
    }

    /**
     * Finds a provider.
     *
     * @param id provider identifier
     * @return matching integration, or {@code null}
     */
    public static ProviderIntegration find(String id) {
        if (id == null) {
            return null;
        }

        var normalized = id.toLowerCase(Locale.ROOT);
        return PROVIDERS.stream().filter(provider -> provider.id().equals(normalized)).findFirst().orElse(null);
    }

    // endregion
}
