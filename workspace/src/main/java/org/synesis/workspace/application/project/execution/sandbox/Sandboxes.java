package org.synesis.workspace.application.project.execution.sandbox;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Chooses this computer's sandbox. The one place that maps an operating system to its platform class.
 *
 * @since 1.0
 */
public final class Sandboxes {

    // region Constants

    /**
     * System property that only the build's test tasks set, so that the many tests that run ordinary commands in
     * temporary folders do not need a sandbox on every developer computer. It is a JVM option, which a command
     * running inside a sandbox cannot set for the server that started it; it is not an environment variable, a
     * flag or a file the project can carry.
     */
    public static final String UNCONFINED_FOR_TESTS_PROPERTY = "synesis.sandbox.unconfinedForTests";

    // endregion

    // region Fields

    /**
     * This computer's sandbox, made on first use so its probe result is cached for the process.
     */
    private static Sandbox platform;

    // endregion

    // region Constructors

    /**
     * Not instantiable: every operation is static.
     */
    private Sandboxes() {
    }

    // endregion

    // region Public methods

    /**
     * Returns the sandbox of this computer, created once per process so its probe result is cached.
     *
     * @return the platform sandbox, which may report itself unavailable
     */
    public static synchronized Sandbox platform() {
        if (platform == null) {
            platform = create(System.getProperty("os.name", "").toLowerCase(Locale.ROOT), unconfinedForTests(System.getProperty(UNCONFINED_FOR_TESTS_PROPERTY), Sandboxes::onClasspath));
        }
        return platform;
    }

    // endregion

    // region Package methods

    /**
     * Whether the test-only switch is honoured. A property is not enough: the JVM turns {@code JAVA_TOOL_OPTIONS},
     * {@code JDK_JAVA_OPTIONS} and {@code _JAVA_OPTIONS} into options, so anything that can set an environment variable
     * of the server could set it. The switch counts only in a JVM that carries the JUnit API, which the tests do and the
     * distribution does not.
     *
     * @param property     the property's value, or {@code null}
     * @param classPresent whether a class is on the class path
     * @return whether commands run unconfined for tests
     */
    static boolean unconfinedForTests(String property, Predicate<String> classPresent) {
        return Boolean.parseBoolean(property) && classPresent.test("org.junit.jupiter.api.Test");
    }

    /**
     * Picks the sandbox of an operating system, or one that reports itself unavailable for an unknown one.
     *
     * @param operatingSystem    the lower-case operating system name
     * @param unconfinedForTests whether the test-only switch is honoured
     * @return the sandbox
     */
    static Sandbox create(String operatingSystem, boolean unconfinedForTests) {
        if (unconfinedForTests) {
            return new UnconfinedForTests();
        }

        if (operatingSystem.contains("linux")) {
            return new LinuxBubblewrapSandbox();
        }

        if (operatingSystem.contains("windows")) {
            return new WindowsLowIntegritySandbox();
        }

        if (operatingSystem.contains("mac")) {
            return new MacSandboxExecSandbox();
        }

        return new Missing(operatingSystem);
    }

    // endregion

    // region Helpers

    /**
     * Whether a class can be found without initializing it.
     *
     * @param className the class
     * @return whether it is present
     */
    private static boolean onClasspath(String className) {
        try {
            Class.forName(className, false, Sandboxes.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError absent) {
            return false;
        }
    }

    // endregion

    // region Types

    /**
     * The sandbox of a platform whose sandbox is not built yet: it reports itself unavailable, so a command is
     * refused rather than run unconfined.
     *
     * @param operatingSystem the operating system it stands for
     */
    private record Missing(String operatingSystem) implements Sandbox {

        @Override
        public String name() {
            return "none";
        }

        @Override
        public SandboxAvailability probe() {
            return SandboxAvailability.unavailable("no sandbox is available for " + operatingSystem + " yet", "run 'synesis doctor'");
        }

        @Override
        public WrappedCommand wrap(SandboxPolicy policy, List<String> argv, Map<String, String> environment) throws SandboxSetupException {
            throw new SandboxSetupException(probe().reason());
        }
    }

    /**
     * Runs the command as it is. Only {@link #UNCONFINED_FOR_TESTS_PROPERTY} selects it.
     */
    private static final class UnconfinedForTests implements Sandbox {

        @Override
        public String name() {
            return "unconfined-for-tests";
        }

        @Override
        public SandboxAvailability probe() {
            return SandboxAvailability.ready();
        }

        @Override
        public WrappedCommand wrap(SandboxPolicy policy, List<String> argv, Map<String, String> environment) {
            return new WrappedCommand(argv, environment);
        }
    }

    // endregion
}
