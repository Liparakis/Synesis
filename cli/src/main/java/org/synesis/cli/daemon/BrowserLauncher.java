package org.synesis.cli.daemon;

import java.awt.Desktop;
import java.awt.HeadlessException;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Small platform-neutral boundary for opening the user's default browser.
 *
 * <p>Only an {@code http} or {@code https} address with a host and no user info is ever opened, and never through a
 * shell: the desktop's browse action first, then {@code xdg-open} on Linux with the address as its only argument.</p>
 */
public final class BrowserLauncher {

    // region Constants

    /**
     * The standard opener on Linux desktops.
     */
    private static final String LINUX_OPENER = "xdg-open";

    // endregion

    // region Constructors

    /**
     * Not instantiable.
     */
    private BrowserLauncher() {
    }

    // endregion

    // region Public methods

    /**
     * Attempts to open a URL without invoking a shell.
     *
     * @param uri local UI URL
     * @return {@code true} when the desktop accepted the request
     */
    public static boolean open(URI uri) {
        return isSupportedUri(uri) && open(uri, System.getProperty("os.name", ""), DesktopAccess.create(), BrowserLauncher::startProcess);
    }

    // endregion

    // region Package helpers

    /**
     * Opens a URL through the given desktop, or the Linux opener when the desktop cannot browse.
     *
     * @param uri            the address
     * @param osName         the operating system's name
     * @param desktop        the desktop's browse action
     * @param processStarter starts the Linux opener
     * @return {@code true} when the desktop or the opener accepted the request
     */
    static boolean open(URI uri, String osName, DesktopAccess desktop, ProcessStarter processStarter) {
        if (!isSupportedUri(uri)) {
            return false;
        }

        try {
            if (desktop.isSupported() && desktop.browseSupported()) {
                desktop.browse(uri);
                return true;
            }
        } catch (SecurityException | IOException ignored) {
            // Linux may still have a standard opener even when the AWT bridge fails
        }

        return isLinux(osName) && launchLinuxOpener(uri, processStarter);
    }

    // endregion

    // region Helpers

    /**
     * Starts the Linux opener on the address.
     */
    private static boolean launchLinuxOpener(URI uri, ProcessStarter processStarter) {
        try {
            processStarter.start(List.of(LINUX_OPENER, uri.toString()));
            return true;
        } catch (IOException | SecurityException ignored) {
            return false;
        }
    }

    /**
     * Starts a process with its output discarded.
     */
    private static void startProcess(List<String> command) throws IOException {
        new ProcessBuilder(command).redirectInput(ProcessBuilder.Redirect.PIPE).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
    }

    /**
     * Reports whether an operating system name is Linux.
     */
    private static boolean isLinux(String osName) {
        return osName != null && osName.toLowerCase(Locale.ROOT).contains("linux");
    }

    /**
     * Reports whether an address may be opened: web, with a host, and without user info.
     */
    private static boolean isSupportedUri(URI uri) {
        if (uri == null || uri.getHost() == null || uri.getUserInfo() != null) {
            return false;
        }

        return "http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
    }

    // endregion

    // region Types

    /**
     * Starts a process from its command line.
     */
    @FunctionalInterface
    interface ProcessStarter {

        /**
         * Starts the process.
         *
         * @param command the program and its arguments
         * @throws IOException when it cannot start
         */
        void start(List<String> command) throws IOException;
    }

    /**
     * The desktop's browse action, replaceable in tests.
     */
    interface DesktopAccess {

        /**
         * Returns the AWT desktop, or one that supports nothing when the display is headless.
         *
         * @return the desktop access
         */
        static DesktopAccess create() {
            try {
                return new AwtDesktopAccess();
            } catch (HeadlessException | SecurityException ignored) {
                return new DesktopAccess() {
                    @Override
                    public boolean isSupported() {
                        return false;
                    }

                    @Override
                    public boolean browseSupported() {
                        return false;
                    }

                    @Override
                    public void browse(URI uri) {
                        throw new UnsupportedOperationException("desktop browse unavailable");
                    }
                };
            }
        }

        /**
         * Reports whether a desktop is available.
         *
         * @return whether a desktop is available
         */
        boolean isSupported();

        /**
         * Reports whether the desktop can open a browser.
         *
         * @return whether browsing is supported
         */
        boolean browseSupported();

        /**
         * Opens the address in the default browser.
         *
         * @param uri the address
         * @throws IOException when the browser cannot be opened
         */
        void browse(URI uri) throws IOException;
    }

    /**
     * The AWT desktop.
     */
    private static final class AwtDesktopAccess implements DesktopAccess {

        /**
         * Whether AWT has a desktop here.
         */
        private final boolean supported;

        /**
         * The desktop, or {@code null} when there is none.
         */
        private final Desktop desktop;

        /**
         * Looks up the desktop.
         */
        private AwtDesktopAccess() {
            supported = Desktop.isDesktopSupported();
            desktop = supported ? Desktop.getDesktop() : null;
        }

        /**
         * Reports whether AWT has a desktop here.
         */
        @Override
        public boolean isSupported() {
            return supported;
        }

        /**
         * Reports whether the desktop can browse.
         */
        @Override
        public boolean browseSupported() {
            return supported && desktop.isSupported(Desktop.Action.BROWSE);
        }

        /**
         * Opens the address through the desktop.
         */
        @Override
        public void browse(URI uri) throws IOException {
            Objects.requireNonNull(desktop, "desktop").browse(uri);
        }
    }

    // endregion
}
