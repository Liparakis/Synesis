package org.synesis.workspace.application.provider;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.provider.ProviderApplicationService.ProviderResult;
import org.synesis.workspace.application.provider.continuity.ManagedAttachmentRecord;
import org.synesis.workspace.application.provider.continuity.ManagedAttachmentStore;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.provider.ProviderIntegration;

/**
 * Builds the {@link ProviderResult} values that install, status, and uninstall report, and adds the
 * session-binding and interception evidence to them. The field names and their insertion order are
 * the machine-readable output that callers and the CLI parse, so they are spelled in this one
 * class. It is separate from {@link ProviderApplicationService} so the service decides what
 * happened and this class alone decides how it is reported.
 */
final class ProviderResults {

    // region Constructors

    /**
     * Not instantiable: every operation is static.
     */
    private ProviderResults() {
    }

    // endregion

    // region Package methods

    /**
     * Adds the session binding, workspace trust, interception evidence and continuity mode to a result. A binding
     * that cannot be read reports {@code SESSION_BINDING=BROKEN} instead of failing the result.
     *
     * @param location the project
     * @param provider the provider ID
     * @param result   the result to add to
     * @param ensured  the binding this command ensured, or {@code null} to report the newest one
     * @return the decorated result
     */
    static ProviderResult decorate(ProjectLocation location, String provider, ProviderResult result, ProviderSessionBindingService.BindingResult ensured) {
        var values = new LinkedHashMap<>(result.values());
        try {
            var bindings = new ProviderSessionBindingService().list(location, provider);
            values.put("SESSION_BINDING", bindings.isEmpty() ? "UNBOUND" : bindings.stream().allMatch(binding -> binding.status().equals("REVOKED")) ? "REVOKED" : "BOUND");
            if (!bindings.isEmpty()) {
                var binding = ensured == null ? bindings.getLast() : ensured.binding();
                values.put("SESSION_ID", binding.sessionId());
                values.put("SUPERVISOR_ID", binding.supervisorId());
                values.put("WORKER_ID", binding.workerId());
                values.put("SESSION_PROJECT_ID", binding.projectId());
                values.put("SESSION_NODE_ID", binding.nodeId());
                var workspaceTrust = binding.worktreePath() == null ? "WORKSPACE_UNVERIFIED" : binding.providerTrustState();
                values.put("SESSION_TRUST", workspaceTrust);
                values.put("WORKSPACE_TRUST", workspaceTrust);
                values.put("SESSION_WORKSPACE", binding.worktreePath() == null ? "UNASSIGNED" : "ASSIGNED");
                var hasEvidence = hasProvenInterception(location, provider, binding.sessionId());
                values.put("SESSION_INTERCEPTION", hasEvidence ? "PROVEN" : "UNPROVEN");
                values.put("NATIVE_MUTATION_INTERCEPTION", "UNPROVEN");
                values.put("BROKERED_MUTATION_AVAILABLE", "true");
                values.put("BROKERED_MUTATION_VALIDATED", Boolean.toString(hasEvidence));
                values.put("ASSIGNED_WORKTREE", binding.worktreePath() == null ? "UNASSIGNED" : binding.worktreePath());
                values.put("ACTIVE_WORKSPACE", hasEvidence && binding.worktreePath() != null ? binding.worktreePath() : "UNPROVEN");
                values.put("HOOK_INTERCEPTED", Boolean.toString(hasEvidence));
                values.put("DECISION", hasEvidence ? "ALLOW" : "UNKNOWN");
                values.put("MUTATION_WITHOUT_ALLOW_POSSIBLE", Boolean.toString(!hasEvidence));
                if ("codex".equals(provider) && "VERIFIED".equals(binding.providerTrustState())) {
                    values.put("CODEX_PROVIDER_STATUS", "BROKERED_MUTATION_READY");
                }
                values.put("BRANCH", binding.branch() == null ? "UNASSIGNED" : binding.branch());
                values.put("BASE_COMMIT", binding.baseCommit());
                values.put("WORKTREE_BINDING_STATUS", "VERIFIED".equals(binding.verificationState()) ? "BOUND" : binding.creationState());
                if (binding.worktreePath() == null && binding.lastSeenState() != null) {
                    values.put("WORKTREE_BINDING_DIAGNOSTIC", binding.lastSeenState());
                }
                if (binding.lastSeenDetail() != null) {
                    values.put("WORKTREE_BINDING_DETAIL", binding.lastSeenDetail());
                }
                values.put("WORKSPACE_TRUST_STATUS", binding.verificationState());
                var fallback = ensured != null ? ensured.fallbackEvidence() : new ProviderSessionBindingService().isFallbackEvidence(location, provider, binding);
                values.put("SESSION_EVIDENCE", fallback ? "FALLBACK" : "EXPLICIT");
            }
            values.put("CONTINUITY_MODE", continuityMode(location, provider));
        } catch (Exception failure) {
            values.put("SESSION_BINDING", "BROKEN");
        }
        return new ProviderResult(result.exitCode(), values);
    }

    /**
     * Builds an install result.
     *
     * @param provider  the provider
     * @param state     the install outcome
     * @param synthetic the synthetic check
     * @param config    the hook file
     * @param profile   the profile
     * @param mcpStatus what the MCP entry write did
     * @return the result
     */
    static ProviderResult result(ProviderIntegration provider, String state, ProviderIntegration.SyntheticCheck synthetic, Path config, Path profile, String mcpStatus) {
        return withTrustNote(provider, simple("PROVIDER_INSTALL_RESULT",
                state,
                0,
                "PROVIDER",
                provider.id(),
                "SUPPORT_LEVEL",
                provider.supportLevel().name(),
                "MCP_EVIDENCE_TIER",
                provider.mcpEvidenceTier().name(),
                "CONFIG_PATH",
                config.toString(),
                "PROFILE_PATH",
                profile.toString(),
                "MANAGED_HOOK_PRESENT",
                "true",
                "SYNTHETIC_CHECK",
                synthetic.blocked() && synthetic.allowed() && synthetic.validJson() ? "PASSED" : "FAILED",
                "MCP_CONFIG_STATUS",
                mcpStatus,
                "TRUST_STATUS",
                provider.trustStatus(),
                "REAL_AGENT_VALIDATION",
                "NOT_COMPLETED"));
    }

    /**
     * Builds a status result.
     *
     * @param provider  the provider
     * @param state     the status
     * @param config    the hook file
     * @param metadata  whether the install record exists
     * @param count     how many managed entries the hook file holds
     * @param launcher  whether the launcher exists
     * @param profile   whether the profile exists
     * @param synthetic whether the synthetic check passed
     * @param exit      the exit code
     * @return the result
     */
    static ProviderResult status(ProviderIntegration provider, String state, Path config, boolean metadata, int count, boolean launcher, boolean profile, boolean synthetic, int exit) {
        return withTrustNote(provider, simple("PROVIDER_STATUS",
                state,
                exit,
                "PROVIDER",
                provider.id(),
                "SUPPORT_LEVEL",
                provider.supportLevel().name(),
                "MCP_EVIDENCE_TIER",
                provider.mcpEvidenceTier().name(),
                "METADATA_PRESENT",
                Boolean.toString(metadata),
                "CONFIG_PRESENT",
                Boolean.toString(Files.isRegularFile(config)),
                "MANAGED_HOOK_COUNT",
                Integer.toString(count),
                "LAUNCHER_PRESENT",
                Boolean.toString(launcher),
                "PROFILE_PRESENT",
                Boolean.toString(profile),
                "SYNTHETIC_BLOCK_CHECK",
                synthetic ? "PASSED" : "NOT_RUN",
                "TRUST_STATUS",
                provider.trustStatus(),
                "REAL_AGENT_VALIDATION",
                "NOT_COMPLETED"));
    }

    /**
     * Builds a result from a kind, a state and alternating field names and values.
     *
     * @param key    the result kind
     * @param state  its value
     * @param exit   the exit code
     * @param fields name, value, name, value...; an odd last name is ignored
     * @return the result
     */
    static ProviderResult simple(String key, String state, int exit, String... fields) {
        var values = new LinkedHashMap<String, String>();
        values.put(key, state);
        for (var i = 0; i + 1 < fields.length; i += 2) {
            values.put(fields[i], fields[i + 1]);
        }
        return new ProviderResult(exit, values);
    }

    /**
     * Builds a failure result that carries its code as the kind's value and as {@code ERROR}.
     *
     * @param id    the provider ID, or {@code null}
     * @param error the failure code
     * @param key   the result kind
     * @param exit  the exit code
     * @return the result
     */
    static ProviderResult failure(String id, String error, String key, int exit) {
        var values = new LinkedHashMap<String, String>();
        values.put(key, error);
        values.put("ERROR", error);
        if (id != null) {
            values.put("PROVIDER", id);
        }
        return new ProviderResult(exit, values);
    }

    /**
     * Returns a result with one field added or replaced, kept in place when it existed.
     *
     * @param result the result
     * @param key    the field
     * @param value  its value
     * @return the new result
     */
    static ProviderResult withValue(ProviderResult result, String key, String value) {
        var values = new LinkedHashMap<>(result.values());
        values.put(key, value);
        return new ProviderResult(result.exitCode(), values);
    }

    // endregion

    // region Helpers

    /**
     * Reports {@code MANAGED_CONTINUITY} when a managed attachment of this provider is not terminal, else
     * {@code SESSION_BOUND}; unreadable attachments count as none.
     *
     * @param location the project
     * @param provider the provider ID
     * @return the continuity mode
     */
    private static String continuityMode(ProjectLocation location, String provider) {
        var integration = ProviderRegistry.find(provider);
        if (integration == null || !integration.supportsManagedContinuity()) {
            return "SESSION_BOUND";
        }

        var directory = location.synesisDirectory().resolve("local/runtime/managed-continuity");
        if (!Files.isDirectory(directory)) {
            return "SESSION_BOUND";
        }

        try (var paths = Files.list(directory)) {
            var managed = paths.filter(Files::isRegularFile).filter(path -> path.getFileName().toString().endsWith(".json")).map(path -> {
                try {
                    return new ManagedAttachmentStore(path).read().orElse(null);
                } catch (IOException invalid) {
                    return null;
                }
            }).anyMatch(record -> record != null && provider.equals(record.provider()) && record.status() != ManagedAttachmentRecord.Status.TERMINAL);
            return managed ? "MANAGED_CONTINUITY" : "SESSION_BOUND";
        } catch (IOException unavailable) {
            return "SESSION_BOUND";
        }
    }

    /**
     * Whether recorded evidence shows a hook of this session intercepted a mutation and allowed it. Unreadable
     * evidence proves nothing.
     *
     * @param location  the project
     * @param provider  the provider ID
     * @param sessionId the session
     * @return whether interception is proven
     */
    private static boolean hasProvenInterception(ProjectLocation location, String provider, String sessionId) {
        var dir = location.synesisDirectory().resolve("local").resolve("evidence").resolve(provider);
        if (!Files.isDirectory(dir)) {
            return false;
        }

        try (var paths = Files.list(dir)) {
            for (var path : paths.filter(item -> item.getFileName().toString().endsWith(".json")).toList()) {
                if (ProviderJson.parse(Files.readString(path)) instanceof Map<?, ?> map && sessionId.equals(map.get("sessionId")) && Boolean.TRUE.equals(map.get("hookIntercepted"))
                        && "ALLOW".equals(map.get("decision"))) {
                    return true;
                }
            }
            return false;
        } catch (Exception unreadable) {
            return false;
        }
    }

    /**
     * Adds what the trust state asks of the person, when the provider says so.
     *
     * @param provider the provider
     * @param result   the result
     * @return the result with its trust note
     */
    private static ProviderResult withTrustNote(ProviderIntegration provider, ProviderResult result) {
        return provider.trustNote().isEmpty() ? result : withValue(result, "TRUST_NOTE", provider.trustNote());
    }

    // endregion
}
