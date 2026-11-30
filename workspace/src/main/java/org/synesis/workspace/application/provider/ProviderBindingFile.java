package org.synesis.workspace.application.provider;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.application.provider.ProviderSessionBindingService.Binding;
import org.synesis.workspace.application.provider.ProviderSessionBindingService.BindingException;
import org.synesis.workspace.infrastructure.digest.Sha256;
import org.synesis.workspace.infrastructure.json.ProviderJson;

import static org.synesis.workspace.application.provider.ProviderConfigurationFiles.atomicWrite;
import static org.synesis.workspace.application.provider.ProviderSessionBindingService.SCHEMA_VERSION;

/**
 * Maps a {@link Binding} to and from its durable JSON file and derives the file identity from
 * provider-instance evidence. The map key insertion order in {@link #write(Path, Binding)} is the
 * on-disk format, and the atomic replace in {@link ProviderConfigurationFiles#atomicWrite(Path, String)} is what lets a
 * concurrent reader see either the old or the new binding but never a partial one. It is separate
 * from {@link ProviderSessionBindingService} so the lifecycle code decides when a binding changes
 * while this class alone decides how it is spelled on disk.
 *
 * <p>A binding file is named {@code <provider>-<fingerprint>.json}. The fingerprint is hex and never holds a dash, so
 * the name splits at its last dash and a provider matches only its own files, never one whose name it prefixes.</p>
 */
final class ProviderBindingFile {

    // region Constants

    /**
     * The folder of {@code .synesis} that holds state of this computer only.
     */
    private static final String LOCAL_DIRECTORY = "local";

    /**
     * The folder of per-provider state, under {@link #LOCAL_DIRECTORY}.
     */
    private static final String PROVIDERS_DIRECTORY = "providers";

    /**
     * The folder of session bindings, under {@link #LOCAL_DIRECTORY}.
     */
    private static final String SESSIONS_DIRECTORY = "sessions";

    /**
     * The suffix of a provider's fallback nonce file.
     */
    private static final String BOOTSTRAP_KEY_SUFFIX = ".bootstrap-key";

    /**
     * The suffix of a binding file.
     */
    private static final String BINDING_SUFFIX = ".json";

    /**
     * The separator between a binding file's provider and fingerprint.
     */
    private static final char NAME_SEPARATOR = '-';

    /**
     * The first binding schema, which a current reader still accepts.
     */
    private static final int LEGACY_SCHEMA_VERSION = 1;

    /**
     * The trust state of a binding written before the field existed.
     */
    private static final String DEFAULT_TRUST_STATE = "WORKSPACE_UNVERIFIED";

    /**
     * The longest identifier {@link #requireText(String, String)} accepts.
     */
    private static final int MAX_IDENTIFIER_LENGTH = 256;

    // endregion

    // region Constructors

    /**
     * Not instantiable: every operation is static.
     */
    private ProviderBindingFile() {
    }

    // endregion

    // region Paths

    /**
     * Reads the project/provider fallback nonce, making it on first use, for a connection that brings no evidence.
     *
     * @param location the project
     * @param provider the provider
     * @return the nonce
     * @throws IOException when the nonce file cannot be read or written
     */
    static String fallbackEvidence(ProjectLocation location, String provider) throws IOException {
        var path = bootstrapKey(location, provider);
        if (Files.exists(path)) {
            return Files.readString(path, StandardCharsets.UTF_8).trim();
        }

        var value = UUID.randomUUID().toString();
        atomicWrite(path, value + System.lineSeparator());
        return value;
    }

    /**
     * Whether a binding was made from the project/provider fallback nonce rather than real connection evidence.
     *
     * @param location the project
     * @param provider the provider
     * @param binding  the binding
     * @return whether its fingerprint is the nonce's
     * @throws BindingException {@code SESSION_BINDING_READ_FAILED} when the nonce cannot be read
     */
    static boolean isFallbackEvidence(ProjectLocation location, String provider, Binding binding) throws BindingException {
        try {
            var key = bootstrapKey(location, provider);
            return Files.isRegularFile(key) && binding.providerInstanceFingerprint().equals(fingerprint(Files.readString(key, StandardCharsets.UTF_8).trim()));
        } catch (Exception failure) {
            throw new BindingException("SESSION_BINDING_READ_FAILED", "Could not classify provider evidence", failure);
        }
    }

    /**
     * The folder that holds every binding of the project on this computer.
     *
     * @param location the project
     * @return the sessions folder
     */
    static Path sessionsDirectory(ProjectLocation location) {
        return location.synesisDirectory().resolve(LOCAL_DIRECTORY).resolve(SESSIONS_DIRECTORY);
    }

    /**
     * The file of one provider connection's binding.
     *
     * @param location    the project
     * @param provider    the provider
     * @param fingerprint the connection's fingerprint
     * @return the binding file
     */
    static Path bindingPath(ProjectLocation location, String provider, String fingerprint) {
        return sessionsDirectory(location).resolve(provider + NAME_SEPARATOR + fingerprint + BINDING_SUFFIX);
    }

    /**
     * Whether a file of the sessions folder is one provider's binding. The temporary file of an atomic replace is named
     * after its binding with a random suffix, and is partial or gone while a concurrent write is in flight, so a listing
     * that read it failed with "Could not read provider sessions" (s5-run27). The provider must be the whole name before
     * the fingerprint, so provider {@code co} does not claim a file of {@code co-dex}.
     *
     * @param file     a file of the sessions folder
     * @param provider the provider
     * @return whether the file is a binding of exactly that provider
     */
    static boolean isBindingOf(Path file, String provider) {
        var name = file.getFileName().toString();
        if (!name.endsWith(BINDING_SUFFIX)) {
            return false;
        }

        var stem = name.substring(0, name.length() - BINDING_SUFFIX.length());
        var separator = stem.lastIndexOf(NAME_SEPARATOR);
        return separator > 0 && separator < stem.length() - 1 && stem.substring(0, separator).equals(provider);
    }

    /**
     * The fingerprint that names a binding: a hash, so raw provider evidence is never persisted.
     *
     * @param value the normalized evidence
     * @return lower-case hex SHA-256
     */
    static String fingerprint(String value) {
        return Sha256.hex(value);
    }

    /**
     * Refuses an identifier that is blank, too long, or could leave the folder it names a file in.
     *
     * @param value the identifier
     * @param label its name in the refusal
     * @throws IllegalArgumentException when the identifier is not usable
     */
    static void requireText(String value, String label) {
        // A backslash is a separator on Windows, so it is refused as well as a slash
        if (value == null || value.isBlank() || value.length() > MAX_IDENTIFIER_LENGTH || value.indexOf('/') >= 0 || value.indexOf('\\') >= 0) {
            throw new IllegalArgumentException(label + " invalid");
        }
    }

    // endregion

    // region Reading and writing

    /**
     * Reads one binding file.
     *
     * @param path the file
     * @return the binding
     * @throws IOException when the file cannot be read, has an unsupported schema, or is malformed
     */
    @SuppressWarnings("unchecked")
    static Binding read(Path path) throws IOException {
        try {
            var value = (Map<String, Object>) ProviderJson.parse(Files.readString(path));
            var schema = number(value, "schemaVersion").intValue();
            if (schema != LEGACY_SCHEMA_VERSION && schema != SCHEMA_VERSION) {
                throw new IOException("unsupported session schema");
            }

            var trust = nullable(value, "providerTrustState");
            return new Binding(schema,
                    text(value, "sessionId"),
                    text(value, "projectId"),
                    text(value, "nodeId"),
                    text(value, "provider"),
                    text(value, "providerInstanceFingerprint"),
                    text(value, "supervisorId"),
                    text(value, "workerId"),
                    nullable(value, "worktreeId"),
                    nullable(value, "worktreePath"),
                    nullable(value, "controlCheckoutPath"),
                    nullable(value, "branch"),
                    text(value, "baseCommit"),
                    nullable(value, "gitCommonDir"),
                    nullable(value, "creationState"),
                    nullable(value, "verificationState"),
                    nullable(value, "lastSeenState"),
                    text(value, "status"),
                    number(value, "createdAtEpochMillis").longValue(),
                    number(value, "lastSeenEpochMillis").longValue(),
                    number(value, "lastVerifiedProjectSequence").longValue(),
                    trust == null ? DEFAULT_TRUST_STATE : trust,
                    number(value, "bindingVersion").intValue(),
                    nullable(value, "completedAt"),
                    nullable(value, "lastSeenDetail"));
        } catch (RuntimeException failure) {
            throw new IOException("malformed provider session binding", failure);
        }
    }

    /**
     * Writes one binding file atomically, its keys in the on-disk order.
     *
     * @param path    the file
     * @param binding the binding
     * @throws IOException when the file cannot be written
     */
    static void write(Path path, Binding binding) throws IOException {
        var value = new LinkedHashMap<String, Object>();
        value.put("schemaVersion", binding.schemaVersion());
        value.put("sessionId", binding.sessionId());
        value.put("projectId", binding.projectId());
        value.put("nodeId", binding.nodeId());
        value.put("provider", binding.provider());
        value.put("providerInstanceFingerprint", binding.providerInstanceFingerprint());
        value.put("supervisorId", binding.supervisorId());
        value.put("workerId", binding.workerId());
        value.put("worktreeId", binding.worktreeId());
        value.put("worktreePath", binding.worktreePath());
        value.put("controlCheckoutPath", binding.controlCheckoutPath());
        value.put("branch", binding.branch());
        value.put("baseCommit", binding.baseCommit());
        value.put("gitCommonDir", binding.gitCommonDir());
        value.put("creationState", binding.creationState());
        value.put("verificationState", binding.verificationState());
        value.put("lastSeenState", binding.lastSeenState());
        value.put("status", binding.status());
        value.put("createdAtEpochMillis", binding.createdAtEpochMillis());
        value.put("lastSeenEpochMillis", binding.lastSeenEpochMillis());
        value.put("lastVerifiedProjectSequence", binding.lastVerifiedProjectSequence());
        value.put("providerTrustState", binding.providerTrustState());
        value.put("bindingVersion", binding.bindingVersion());
        value.put("completedAt", binding.completedAt());
        // Written only when set, so a binding without a failure is spelled as before and older readers ignore the key
        if (binding.lastSeenDetail() != null) {
            value.put("lastSeenDetail", binding.lastSeenDetail());
        }
        atomicWrite(path, ProviderJson.write(value) + System.lineSeparator());
    }

    // endregion

    // region Field helpers

    /**
     * The file of a provider's fallback nonce.
     *
     * @param location the project
     * @param provider the provider
     * @return the nonce file
     */
    private static Path bootstrapKey(ProjectLocation location, String provider) {
        return location.synesisDirectory().resolve(LOCAL_DIRECTORY).resolve(PROVIDERS_DIRECTORY).resolve(provider + BOOTSTRAP_KEY_SUFFIX);
    }

    /**
     * Reads a required text field.
     *
     * @param value the parsed file
     * @param key   the field
     * @return its non-blank text
     * @throws IOException when it is missing, not text, or blank
     */
    private static String text(Map<String, Object> value, String key) throws IOException {
        if (!(value.get(key) instanceof String text) || text.isBlank()) {
            throw new IOException("missing " + key);
        }

        return text;
    }

    /**
     * Reads an optional text field.
     *
     * @param value the parsed file
     * @param key   the field
     * @return its non-blank text, or {@code null} when absent
     * @throws IOException when it is present but not text, or blank
     */
    private static String nullable(Map<String, Object> value, String key) throws IOException {
        var result = value.get(key);
        if (result == null) {
            return null;
        }

        if (!(result instanceof String text) || text.isBlank()) {
            throw new IOException("invalid " + key);
        }

        return text;
    }

    /**
     * Reads a required number field.
     *
     * @param value the parsed file
     * @param key   the field
     * @return its number
     * @throws IOException when it is missing or not a number
     */
    private static Number number(Map<String, Object> value, String key) throws IOException {
        if (!(value.get(key) instanceof Number number)) {
            throw new IOException("missing " + key);
        }

        return number;
    }

    // endregion
}
