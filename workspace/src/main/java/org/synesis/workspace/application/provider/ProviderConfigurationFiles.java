package org.synesis.workspace.application.provider;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.synesis.workspace.application.project.ProjectLocation;
import org.synesis.workspace.infrastructure.json.ProviderJson;
import org.synesis.workspace.provider.ProviderIntegration;

/**
 * Reads, writes, and locates the JSON files a provider integration owns or shares with the user:
 * the provider configuration, the Synesis metadata file, the session bindings, and the generic object/array views over
 * parsed JSON. Reads reject a document that is not a JSON object, and every write replaces the file
 * atomically so a concurrent reader never sees a partial file. It is separate
 * from {@link ProviderApplicationService} so the hook, instruction, binding and install code all parse and
 * write provider files one way instead of each carrying its own copy.
 */
final class ProviderConfigurationFiles {

    // region Constants

    /**
     * The schema version of the provider install record.
     */
    static final int METADATA_SCHEMA = 1;

    /**
     * The folder of the install records, relative to {@code .synesis}.
     */
    private static final String METADATA_DIRECTORY = "local/providers/";

    /**
     * The suffix of an install record.
     */
    private static final String METADATA_SUFFIX = ".json";

    /**
     * The infix of an atomic replace's temporary file, which a random suffix follows.
     */
    private static final String TEMPORARY_INFIX = ".tmp-";

    // endregion

    // region Constructors

    /**
     * Not instantiable: every operation is static.
     */
    private ProviderConfigurationFiles() {
    }

    // endregion

    // region JSON views

    /**
     * Reads a JSON object file, or an empty object when the file does not exist.
     *
     * @param path the file
     * @return the parsed object, mutable
     * @throws IOException              when the file cannot be read
     * @throws IllegalArgumentException when the file is not a JSON object
     */
    static Map<String, Object> readObject(Path path) throws IOException {
        if (!Files.exists(path)) {
            return new LinkedHashMap<>();
        }

        var parsed = object(ProviderJson.parse(Files.readString(path)));
        if (parsed == null) {
            throw new IllegalArgumentException("JSON object expected");
        }

        return parsed;
    }

    /**
     * Views a parsed JSON value as an object.
     *
     * @param value the value
     * @return the object, or {@code null} when the value is not one
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }

    /**
     * Views a parsed JSON value as an array.
     *
     * @param value the value, or {@code null}
     * @return the array itself, or a new empty one for {@code null}
     * @throws IllegalArgumentException when the value is neither
     */
    @SuppressWarnings("unchecked")
    static List<Object> list(Object value) {
        if (value == null) {
            return new ArrayList<>();
        }

        if (value instanceof List<?> list) {
            return (List<Object>) list;
        }

        throw new IllegalArgumentException("JSON array expected");
    }

    /**
     * Whether a stored schema version is the current install-record schema.
     *
     * @param value the stored value
     * @return whether it is {@link #METADATA_SCHEMA}
     */
    static boolean schemaVersion(Object value) {
        return value instanceof Number number && number.doubleValue() == METADATA_SCHEMA;
    }

    // endregion

    // region Files

    /**
     * The install record of one provider.
     *
     * @param location the project
     * @param provider the provider
     * @return the record's file
     */
    static Path metadata(ProjectLocation location, ProviderIntegration provider) {
        return location.synesisDirectory().resolve(METADATA_DIRECTORY + provider.id() + METADATA_SUFFIX);
    }

    /**
     * Replaces a file's content atomically: a reader sees the old content or the new, never a partial write. A file
     * system without atomic moves falls back to a plain replace. The temporary file is removed on every path.
     *
     * @param path    the file
     * @param content the new content
     * @throws IOException when the file cannot be written
     */
    static void atomicWrite(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        var temporary = path.resolveSibling(path.getFileName() + TEMPORARY_INFIX + UUID.randomUUID());
        try {
            Files.writeString(temporary, content, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    // endregion
}
