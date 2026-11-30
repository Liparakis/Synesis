package org.synesis.workspace.application.provider;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.lifecycle.process.GitProcessRunner;
import org.synesis.workspace.provider.ProviderIntegration;

import static org.synesis.workspace.application.provider.ProviderConfigurationFiles.atomicWrite;
import static org.synesis.workspace.application.provider.ProviderConfigurationFiles.list;
import static org.synesis.workspace.application.provider.ProviderConfigurationFiles.object;
import static org.synesis.workspace.application.provider.ProviderConfigurationFiles.readObject;

/**
 * Writes and inspects the hook entries Synesis keeps in a provider's hook configuration file. The
 * ownership decisions live here: which entries Synesis considers its own and replaces, and which
 * belong to the user and make the write fail with a configuration conflict. The Codex path takes a
 * per-file lock and re-checks the file immediately before writing, because that file sits in the
 * user's worktree: it must stay a regular, untracked file inside the worktree, and a change made while it was being
 * merged aborts the write. It is separate from {@link ProviderApplicationService} so the rules for touching
 * a file the user also edits are read and changed in one place.
 */
final class ProviderHookConfiguration {

    // region Constants

    /**
     * The hook list run before each tool call.
     */
    private static final String PRE_TOOL_USE = "PreToolUse";

    /**
     * The hook list run when a session starts or resumes.
     */
    private static final String SESSION_START = "SessionStart";

    /**
     * The hook list run when a session stops.
     */
    private static final String STOP = "Stop";

    /**
     * The key of an entry's tool matcher.
     */
    private static final String MATCHER = "matcher";

    /**
     * The key of an entry's handler list.
     */
    private static final String HOOKS = "hooks";

    /**
     * The key of a handler's command.
     */
    private static final String COMMAND = "command";

    /**
     * The key of a handler's Windows command, as current providers spell it.
     */
    private static final String COMMAND_WINDOWS = "commandWindows";

    /**
     * The key of a handler's Windows command, as older providers spelled it.
     */
    private static final String COMMAND_WINDOWS_LEGACY = "command_windows";

    /**
     * The ID Synesis gives its Codex session hook, by which an entry claims to be Synesis's own.
     */
    private static final String CODEX_SESSION_HOOK_ID = "synesis-codex-session";

    /**
     * The matcher of the canonical Codex session hook.
     */
    private static final String CODEX_SESSION_MATCHER = "startup|resume";

    /**
     * The handler type of a command hook.
     */
    private static final String COMMAND_TYPE = "command";

    /**
     * The ending of the canonical Codex session hook's command.
     */
    private static final String CODEX_SESSION_COMMAND_SUFFIX = " hook codex";

    /**
     * The Codex hook file relative to a worktree, which must never be tracked by Git.
     */
    private static final String CODEX_HOOK_FILE = ".codex/hooks.json";

    /**
     * One lock per shared hook file, so two materializations of one file never interleave their read and write.
     */
    private static final Map<Path, Object> HOOK_LOCKS = new ConcurrentHashMap<>();

    // endregion

    // region Constructors

    /**
     * Not instantiable: every operation is static.
     */
    private ProviderHookConfiguration() {
    }

    // endregion

    // region Inspection

    /**
     * The provider's managed pre-tool entries in a parsed hook file.
     *
     * @param root     the parsed file
     * @param provider the provider
     * @return the managed entries, empty when the group is absent
     */
    static List<Object> managedEntries(Map<String, Object> root, ProviderIntegration provider) {
        var group = object(root.get(provider.hookGroup()));
        return group == null ? List.of() : list(group.get(PRE_TOOL_USE)).stream().filter(provider::isManagedHook).toList();
    }

    /**
     * Whether a parsed hook file holds exactly the provider's current managed command for this launcher and profile,
     * and its current stop entry.
     *
     * @param root     the parsed file
     * @param provider the provider
     * @param launcher the launcher the command runs
     * @param profile  the profile the command passes
     * @return whether nothing needs rewriting
     */
    static boolean managedCommandMatches(Map<String, Object> root, ProviderIntegration provider, Path launcher, Path profile) {
        var entries = managedEntries(root, provider);
        if (entries.size() != 1) {
            return false;
        }

        var hook = object(entries.getFirst());
        if (hook == null || !provider.matcher().equals(hook.get(MATCHER))) {
            return false;
        }

        var commands = list(hook.get(HOOKS));
        if (commands.size() != 1) {
            return false;
        }

        var command = object(commands.getFirst());
        if (command == null || !provider.hookCommand(launcher, profile).equals(command.get(COMMAND))) {
            return false;
        }

        var windowsCommand = provider.windowsHookCommand(launcher, profile);
        var configuredWindows = command.containsKey(COMMAND_WINDOWS) ? command.get(COMMAND_WINDOWS) : command.get(COMMAND_WINDOWS_LEGACY);
        return (windowsCommand == null || windowsCommand.equals(configuredWindows)) && stopHookCurrent(object(root.get(provider.hookGroup())), provider, launcher, profile);
    }

    /**
     * Whether the Codex hook file of a worktree is tracked by Git, which makes it the user's and not Synesis's to write.
     *
     * @param worktree the worktree
     * @return whether Git tracks the file
     * @throws IOException a configuration conflict when Git cannot answer
     */
    static boolean isTracked(Path worktree) throws IOException {
        try {
            return GitProcessRunner.runResult(worktree, "ls-files", "--error-unmatch", "--", CODEX_HOOK_FILE).exitCode() == 0;
        } catch (IOException failure) {
            throw providerConflict("could not verify tracked state");
        }
    }

    /**
     * The refusal of a hook write that would touch something the user owns.
     *
     * @param detail what was found
     * @return the failure, carrying the {@code PROVIDER_CONFIGURATION_CONFLICT} code
     */
    static IOException providerConflict(String detail) {
        return new IOException("PROVIDER_CONFIGURATION_CONFLICT: " + detail);
    }

    // endregion

    // region Writing

    /**
     * Replaces the provider's managed entries in the hook group of {@code root}, leaving every other
     * entry in place.
     *
     * @param root      the parsed file, changed in place
     * @param provider  the provider
     * @param launcher  the launcher the hooks run
     * @param profile   the profile the hooks pass
     * @param whenEmpty what to do with an empty {@code SessionStart} list
     * @return whether the group already held exactly the current managed pre-tool and stop entries
     */
    static boolean mergeManagedHooks(Map<String, Object> root, ProviderIntegration provider, Path launcher, Path profile, EmptySessionStart whenEmpty) {
        var group = object(root.computeIfAbsent(provider.hookGroup(), ignored -> new LinkedHashMap<>()));
        var preToolHooks = list(group.computeIfAbsent(PRE_TOOL_USE, ignored -> new ArrayList<>()));
        var managed = preToolHooks.stream().filter(provider::isManagedHook).toList();
        var current = managed.size() == 1 && provider.managedHook(launcher, profile).equals(managed.getFirst()) && stopHookCurrent(group, provider, launcher, profile);
        replaceManagedHooks(group, preToolHooks, list(group.get(SESSION_START)), list(group.get(STOP)), provider, launcher, profile, whenEmpty);
        return current;
    }

    /**
     * Removes the provider's managed entries from the hook file under {@code projectRoot}, then drops
     * the keys and the file that the removal leaves empty.
     *
     * @param projectRoot the project
     * @param provider    the provider
     * @return whether a managed entry was removed
     * @throws IOException a configuration conflict for a shared file that is tracked or not a regular file, or when the
     *                     file cannot be read or written
     */
    static boolean removeManagedHooks(Path projectRoot, ProviderIntegration provider) throws IOException {
        var config = provider.configurationPath(projectRoot);
        if (!Files.exists(config)) {
            return false;
        }

        if (provider.sharesHookFileWithUser() && (Files.isSymbolicLink(config) || !Files.isRegularFile(config, LinkOption.NOFOLLOW_LINKS) || isTracked(projectRoot))) {
            throw providerConflict("tracked or non-regular hook cannot be rewritten");
        }

        var root = readObject(config);
        var group = object(root.get(provider.hookGroup()));
        if (group == null) {
            return false;
        }

        var hooks = list(group.get(PRE_TOOL_USE));
        var sessionHooks = list(group.get(SESSION_START));
        var stopHooks = list(group.get(STOP));
        var removedPreTool = hooks.removeIf(provider::isManagedHook);
        var removedSession = sessionHooks.removeIf(provider::isManagedSessionHook);
        var removedStop = stopHooks.removeIf(provider::isManagedStopHook);
        if (removedStop && stopHooks.isEmpty()) {
            group.remove(STOP);
        }
        if (sessionHooks.isEmpty()) {
            group.remove(SESSION_START);
        } else {
            group.put(SESSION_START, sessionHooks);
        }
        if (hooks.isEmpty()) {
            group.remove(PRE_TOOL_USE);
        }
        if (group.isEmpty()) {
            root.remove(provider.hookGroup());
        }

        if (root.isEmpty()) {
            Files.deleteIfExists(config);
        } else {
            atomicWrite(config, ProviderJson.write(root) + System.lineSeparator());
        }
        return removedPreTool || removedSession || removedStop;
    }

    /**
     * Writes the provider's managed hooks into a lane worktree's hook file.
     *
     * @param worktree the worktree
     * @param provider the provider
     * @param launcher the launcher the hooks run
     * @param profile  the profile the hooks pass
     * @throws IOException a configuration conflict for a shared file Synesis may not write, or when the file cannot be
     *                     read or written
     */
    static void materializeHook(Path worktree, ProviderIntegration provider, Path launcher, Path profile) throws IOException {
        if (provider.sharesHookFileWithUser()) {
            materializeSharedHook(worktree, provider, launcher, profile);
            return;
        }

        var config = provider.configurationPath(worktree);
        var root = readObject(config);
        mergeManagedHooks(root, provider, launcher, profile, EmptySessionStart.KEEP);
        atomicWrite(config, ProviderJson.write(root) + System.lineSeparator());
    }

    // endregion

    // region Merge helpers

    /**
     * Whether the group holds exactly the provider's current managed stop entry, or none when it has none.
     *
     * @param group    the hook group, or {@code null}
     * @param provider the provider
     * @param launcher the launcher the hook runs
     * @param profile  the profile the hook passes
     * @return whether the stop entry is current
     */
    private static boolean stopHookCurrent(Map<String, Object> group, ProviderIntegration provider, Path launcher, Path profile) {
        var expected = provider.managedStopHook(launcher, profile);
        var managed = group == null ? List.of() : list(group.get(STOP)).stream().filter(provider::isManagedStopHook).toList();
        return expected == null ? managed.isEmpty() : managed.size() == 1 && expected.equals(managed.getFirst());
    }

    /**
     * Swaps the provider's managed entries in three hook lists for the current ones and puts the lists back in the group.
     *
     * @param group        the hook group, changed in place
     * @param preToolHooks its pre-tool list
     * @param sessionHooks its session-start list
     * @param stopHooks    its stop list
     * @param provider     the provider
     * @param launcher     the launcher the hooks run
     * @param profile      the profile the hooks pass
     * @param whenEmpty    what to do with an empty session-start list
     */
    private static void replaceManagedHooks(Map<String, Object> group, List<Object> preToolHooks, List<Object> sessionHooks, List<Object> stopHooks, ProviderIntegration provider, Path launcher,
            Path profile, EmptySessionStart whenEmpty) {
        preToolHooks.removeIf(provider::isManagedHook);
        preToolHooks.add(provider.managedHook(launcher, profile));
        group.put(PRE_TOOL_USE, preToolHooks);

        sessionHooks.removeIf(provider::isManagedSessionHook);
        var sessionHook = provider.managedSessionHook(launcher, profile);
        if (sessionHook != null) {
            sessionHooks.add(sessionHook);
        }
        if (sessionHooks.isEmpty() && whenEmpty == EmptySessionStart.DROP) {
            group.remove(SESSION_START);
        } else {
            group.put(SESSION_START, sessionHooks);
        }

        // A Stop list the user wrote, even an empty one, is theirs; only one this removal empties is dropped
        var removedStop = stopHooks.removeIf(provider::isManagedStopHook);
        var stopHook = provider.managedStopHook(launcher, profile);
        if (stopHook != null) {
            stopHooks.add(stopHook);
        }
        if (!stopHooks.isEmpty()) {
            group.put(STOP, stopHooks);
        } else if (removedStop) {
            group.remove(STOP);
        }
    }

    // endregion

    // region Shared hook file

    /**
     * Merges the managed hooks into a hook file the user also edits, under the file's lock. The file must be a regular,
     * untracked file inside the worktree, no user entry may overlap a managed one, and the file must not change while
     * it is merged; anything else is a configuration conflict and nothing is written.
     *
     * @param worktree the worktree
     * @param provider the provider
     * @param launcher the launcher the hooks run
     * @param profile  the profile the hooks pass
     * @throws IOException a configuration conflict, or when the file cannot be read or written
     */
    private static void materializeSharedHook(Path worktree, ProviderIntegration provider, Path launcher, Path profile) throws IOException {
        var config = provider.configurationPath(worktree).toAbsolutePath().normalize();
        synchronized (HOOK_LOCKS.computeIfAbsent(config, ignored -> new Object())) {
            var parent = config.getParent();
            requireInsideWorktree(worktree, parent);
            requireRegularFile(config, "hook path is not a regular file");
            if (isTracked(worktree)) {
                throw providerConflict("tracked hook file cannot be managed");
            }

            var originalBytes = Files.exists(config) ? Files.readAllBytes(config) : null;
            var root = originalBytes == null ? new LinkedHashMap<String, Object>() : readSharedObject(config);
            var group = object(root.get(provider.hookGroup()));
            if (root.containsKey(provider.hookGroup()) && group == null) {
                throw providerConflict("hook group ownership is ambiguous");
            }

            if (group == null) {
                group = new LinkedHashMap<>();
                root.put(provider.hookGroup(), group);
            }

            var preToolHooks = hookList(group, PRE_TOOL_USE);
            var sessionHooks = hookList(group, SESSION_START);
            requireNoOverlap(preToolHooks, sessionHooks, provider);
            replaceManagedHooks(group, preToolHooks, sessionHooks, hookList(group, STOP), provider, launcher, profile, EmptySessionStart.KEEP);
            var updated = ProviderJson.write(root) + System.lineSeparator();

            // The file sits in a worktree an agent writes, so it is checked again right before the replace
            requireRegularFile(config, "hook path changed to a non-regular file");
            if (Files.isSymbolicLink(parent) || (Files.exists(parent, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS))) {
                throw providerConflict("hook parent changed to a non-regular directory");
            }

            if (!Arrays.equals(originalBytes, Files.exists(config) ? Files.readAllBytes(config) : null)) {
                throw providerConflict("hook changed during materialization");
            }

            if (!Arrays.equals(originalBytes, updated.getBytes(StandardCharsets.UTF_8))) {
                atomicWrite(config, updated);
            }
        }
    }

    /**
     * Refuses a hook folder that lies outside the worktree, is not a real directory, or resolves outside it.
     *
     * @param worktree the worktree
     * @param parent   the hook file's folder, or {@code null}
     * @throws IOException a configuration conflict
     */
    private static void requireInsideWorktree(Path worktree, Path parent) throws IOException {
        var root = worktree.toAbsolutePath().normalize();
        if (parent == null || !parent.startsWith(root)) {
            throw providerConflict("hook path is outside the worktree");
        }

        if (Files.exists(parent, LinkOption.NOFOLLOW_LINKS) && (Files.isSymbolicLink(parent) || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS))) {
            throw providerConflict("hook parent is not a regular directory");
        }

        if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }

        try {
            if (!parent.toRealPath().startsWith(root.toRealPath())) {
                throw providerConflict("hook parent escapes the worktree");
            }
        } catch (IOException failure) {
            throw providerConflict("hook parent cannot be verified");
        }
    }

    /**
     * Refuses a hook path that is a link or exists as anything but a regular file.
     *
     * @param config the hook file
     * @param detail the refusal's detail
     * @throws IOException a configuration conflict
     */
    private static void requireRegularFile(Path config, String detail) throws IOException {
        if (Files.isSymbolicLink(config) || (Files.exists(config, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(config, LinkOption.NOFOLLOW_LINKS))) {
            throw providerConflict(detail);
        }
    }

    /**
     * Reads a shared hook file, treating malformed JSON as the user's and refusing to touch it.
     *
     * @param config the hook file
     * @return the parsed file
     * @throws IOException a configuration conflict for malformed JSON, or when the file cannot be read
     */
    private static Map<String, Object> readSharedObject(Path config) throws IOException {
        try {
            return readObject(config);
        } catch (RuntimeException failure) {
            throw providerConflict("hook JSON is malformed");
        }
    }

    /**
     * Refuses user entries that claim what Synesis manages: a pre-tool entry on the managed matcher, or a session
     * entry with Synesis's ID that is not the canonical one.
     *
     * @param preToolHooks the pre-tool list
     * @param sessionHooks the session-start list
     * @param provider     the provider
     * @throws IOException a configuration conflict
     */
    private static void requireNoOverlap(List<Object> preToolHooks, List<Object> sessionHooks, ProviderIntegration provider) throws IOException {
        for (var value : preToolHooks) {
            if (sameMatcher(value, provider.matcher()) && !provider.isManagedHook(value)) {
                throw providerConflict("pre-tool hook overlaps Synesis matcher");
            }
        }

        for (var value : sessionHooks) {
            if (hasSynesisSessionId(value) && !canonicalSessionHook(value, provider)) {
                throw providerConflict("session hook ownership is ambiguous");
            }
        }
    }

    /**
     * Copies one hook list of a shared file, refusing a value that is not a list.
     *
     * @param group the hook group
     * @param key   the list's key
     * @return a mutable copy, empty when absent
     * @throws IOException a configuration conflict for a malformed list
     */
    private static List<Object> hookList(Map<String, Object> group, String key) throws IOException {
        var value = group.get(key);
        if (value == null) {
            return new ArrayList<>();
        }

        if (!(value instanceof List<?> list)) {
            throw providerConflict("hook list is malformed");
        }

        return new ArrayList<>(list);
    }

    /**
     * Whether an entry uses a given tool matcher.
     *
     * @param value   the entry
     * @param matcher the matcher
     * @return whether it is an object with exactly that matcher
     */
    private static boolean sameMatcher(Object value, String matcher) {
        return value instanceof Map<?, ?> map && matcher.equals(map.get(MATCHER));
    }

    /**
     * Whether an entry carries the ID of Synesis's Codex session hook.
     *
     * @param value the entry
     * @return whether it claims to be Synesis's
     */
    private static boolean hasSynesisSessionId(Object value) {
        return value instanceof Map<?, ?> map && CODEX_SESSION_HOOK_ID.equals(map.get("id"));
    }

    /**
     * Whether an entry is exactly the canonical Codex session hook: managed, on the start-and-resume matcher, with one
     * command handler that runs the Codex hook.
     *
     * @param value    the entry
     * @param provider the provider
     * @return whether the entry is canonical
     */
    private static boolean canonicalSessionHook(Object value, ProviderIntegration provider) {
        if (!provider.isManagedSessionHook(value) || !(value instanceof Map<?, ?> map) || !CODEX_SESSION_MATCHER.equals(map.get(MATCHER))) {
            return false;
        }

        return map.get(HOOKS) instanceof List<?> list && list.size() == 1 && list.getFirst() instanceof Map<?, ?> handler && COMMAND_TYPE.equals(handler.get("type"))
                && handler.get(COMMAND) instanceof String command && command.endsWith(CODEX_SESSION_COMMAND_SUFFIX);
    }

    // endregion

    // region Types

    /**
     * What a merge does with a {@code SessionStart} list that ends up empty. The control project's
     * file drops the key; the copy written into a lane worktree has always kept the empty array.
     */
    enum EmptySessionStart {
        /**
         * Keeps an empty list.
         */
        KEEP,
        /**
         * Removes the key.
         */
        DROP
    }

    // endregion
}
