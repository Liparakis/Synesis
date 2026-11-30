package org.synesis.workspace.lifecycle;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.synesis.workspace.infrastructure.digest.Sha256;
import org.synesis.workspace.infrastructure.filesystem.AtomicFiles;
import org.synesis.workspace.infrastructure.json.ProviderJson;

/**
 * The shared mechanics of the cleanup, reconciliation, and repair plan stores: a plan is one JSON file named after its
 * plan id, and its {@code contentHash} is the SHA-256 of the same JSON serialized with {@code contentHash} set to
 * {@value #UNSIGNED}.
 *
 * <p>Each store owns its field mapping and id prefix. Key order in the plan map is part of the hash input, so a store
 * must not reorder the keys it already writes. A requested plan id is a file name, never a path: one that could
 * leave the plans directory is answered as not found.</p>
 *
 * @since 1.0
 */
public final class AdministrativePlanFiles {

    // region Constants

    /**
     * Value {@code contentHash} holds while the hash is computed.
     */
    private static final String UNSIGNED = "UNSIGNED";

    /**
     * File name suffix of a plan.
     */
    private static final String PLAN_SUFFIX = ".json";

    /**
     * Suffix of the temporary file a plan is written through.
     */
    private static final String TEMPORARY_SUFFIX = ".json.tmp";

    /**
     * Shape of every plan id the stores issue ({@code plan-}, {@code recplan-} or {@code repairplan-} and hex), and of
     * nothing that names another directory.
     */
    private static final Pattern PLAN_ID = Pattern.compile("[A-Za-z0-9_-]+");

    // region Constructors

    /**
     * Prevents instantiation of this static utility.
     */
    private AdministrativePlanFiles() {
    }

    // region Public methods

    /**
     * Computes the content hash of a plan.
     *
     * @param plan the plan's serializable map, in persisted key order
     * @return lower-case SHA-256 of the map serialized with {@code contentHash} unsigned
     */
    public static String contentHash(Map<String, Object> plan) {
        var unsigned = new LinkedHashMap<>(plan);
        unsigned.put("contentHash", UNSIGNED);
        return Sha256.hex(ProviderJson.write(unsigned));
    }

    /**
     * Writes a signed plan as {@code <planId>.json}, replacing the file only once it is complete.
     *
     * @param plansDirectory directory of the plan kind
     * @param planId         plan identifier, also the file name
     * @param signedPlan     the plan's serializable map, carrying its content hash
     * @throws IOException when the plan cannot be written
     */
    public static void write(Path plansDirectory, String planId, Map<String, Object> signedPlan) throws IOException {
        Files.createDirectories(plansDirectory);
        var temporary = plansDirectory.resolve(planId + TEMPORARY_SUFFIX);
        Files.writeString(temporary, ProviderJson.write(signedPlan), StandardCharsets.UTF_8);
        AtomicFiles.replaceFromTemporary(temporary, plansDirectory.resolve(planId + PLAN_SUFFIX));
    }

    /**
     * Loads a stored plan and verifies its identity, its workspace, and its content hash.
     *
     * @param <P>            plan type
     * @param controlRoot    normalized control project root path
     * @param plansDirectory directory of the plan kind
     * @param label          plan kind used in error messages, such as {@code Cleanup}
     * @param planId         requested plan identifier
     * @param parser         reads the stored JSON into the plan
     * @param toMap          serializes the plan back to its persisted key order
     * @return the verified plan
     * @throws IOException when the plan is missing, unreadable, belongs to another workspace, or fails its content hash
     */
    public static <P> P load(Path controlRoot, Path plansDirectory, String label, String planId, PlanParser<P> parser, Function<P, Map<String, Object>> toMap) throws IOException {
        // A caller-supplied id such as "../other" used to resolve outside the plans directory
        var planFile = planId != null && PLAN_ID.matcher(planId).matches() ? plansDirectory.resolve(planId + PLAN_SUFFIX) : null;
        if (planFile == null || !Files.exists(planFile)) {
            throw new IOException(label + " plan not found: " + planId);
        }

        var plan = parser.parse(Files.readString(planFile, StandardCharsets.UTF_8));
        var stored = toMap.apply(plan);
        if (!planId.equals(stored.get("planId"))) {
            throw new IOException("Plan ID mismatch in store: expected " + planId + " but found " + stored.get("planId"));
        }

        var expectedWorkspace = ProjectAdministrativeLayout.workspaceRoot(controlRoot);
        if (!expectedWorkspace.toString().equals(stored.get("externalWorkspaceRoot"))) {
            throw new IOException("External workspace root mismatch in plan: " + stored.get("externalWorkspaceRoot"));
        }

        if (!contentHash(stored).equals(stored.get("contentHash"))) {
            throw new IOException(label + " plan content hash integrity verification failed for " + planId);
        }

        return plan;
    }

    // region Nested types

    /**
     * Parses the raw JSON of a stored plan.
     *
     * @param <P> plan type
     */
    @FunctionalInterface
    public interface PlanParser<P> {

        /**
         * Parses a stored plan.
         *
         * @param rawJson stored JSON text
         * @return the plan
         * @throws IOException when the text is not a valid plan
         */
        P parse(String rawJson) throws IOException;
    }
}
