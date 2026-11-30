package org.synesis.cli.daemon;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;
import org.synesis.link.protocol.LinkCompatibility;

/**
 * Reads the build metadata embedded in the application bundle.
 *
 * <p>The bundle cannot change while the process runs, so the metadata is read once; the daemon names its build in every
 * answer and a client checks it on every exchange.</p>
 */
public final class BuildInfo {

    // region Constants

    /**
     * The classpath resource that holds the build metadata.
     */
    private static final String RESOURCE = "/synesis-build.properties";

    /**
     * The value of a field the metadata does not name.
     */
    private static final String UNKNOWN = "UNKNOWN";

    /**
     * The version of a build that carries no metadata, such as a development classpath.
     */
    private static final String DEVELOPMENT_VERSION = "0.1.0-dev.local";

    /**
     * The build metadata, empty when the bundle carries none.
     */
    private static final Properties PROPERTIES = load();

    /**
     * This build's identity, as {@link #identity()} returns it.
     */
    private static final String IDENTITY = version() + " " + property("commit") + " " + property("time");

    // endregion

    // region Constructors

    /**
     * Not instantiable.
     */
    private BuildInfo() {
    }

    // endregion

    // region Public methods

    /**
     * Names this build for comparing it with another process of the same installation: version, commit and build time.
     * Two processes that report different identities are different builds and must not serve each other.
     *
     * @return the build identity
     */
    public static String identity() {
        return IDENTITY;
    }

    /**
     * Returns this build's version.
     *
     * @return the version, or a development placeholder
     */
    public static String version() {
        return PROPERTIES.getProperty("version", DEVELOPMENT_VERSION);
    }

    /**
     * Returns the text {@code synesis version} prints.
     *
     * @return version, formats, commit, build time, platform and Java runtime, one {@code KEY=value} per line
     */
    public static String text() {
        return String.join(System.lineSeparator(),
                "SYNESIS_VERSION=" + version(),
                "RECORD_FORMAT=" + PROPERTIES.getProperty("recordFormat", "SDR2"),
                "RECONCILIATION_PROTOCOL=" + PROPERTIES.getProperty("reconciliationProtocol", "PRP1"),
                "LINK_COMPATIBILITY=" + LinkCompatibility.CURRENT,
                "BUILD_COMMIT=" + property("commit"),
                "BUILD_TIME=" + property("time"),
                "BUILD_PLATFORM=" + property("platform"),
                "JAVA_RUNTIME=" + PROPERTIES.getProperty("javaRuntime", Runtime.version().toString()));
    }

    // endregion

    // region Helpers

    /**
     * Reads one metadata field, or {@link #UNKNOWN}.
     */
    private static String property(String name) {
        return PROPERTIES.getProperty(name, UNKNOWN);
    }

    /**
     * Loads the build metadata from the classpath.
     */
    private static Properties load() {
        var values = new Properties();
        try (InputStream input = BuildInfo.class.getResourceAsStream(RESOURCE)) {
            if (input != null) {
                values.load(input);
            }
        } catch (IOException ignored) {
            // Defaults keep diagnostics usable if an unbundled development classpath is used
        }

        return values;
    }

    // endregion
}
