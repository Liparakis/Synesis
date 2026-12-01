package org.synesis.cli.daemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Verifies browser opening preference, Linux fallback, and URI argument safety.
 */
final class BrowserLauncherTest {

    // region Constants

    /**
     * The command the launcher falls back to on Linux when the desktop cannot browse.
     */
    private static final String XDG_OPEN = "xdg-open";

    /**
     * The operating-system name that selects the Linux behaviour.
     */
    private static final String LINUX = "Linux";

    /**
     * The loopback UI address, with an encoded fragment that must reach the browser unchanged.
     */
    private static final URI UI_URI = URI.create("http://127.0.0.1:43123/#bootstrap=abc%26encoded%20value");

    // endregion

    // region Tests

    /**
     * Proves that a desktop that supports browsing is used and no fallback process is started.
     */
    @Test
    void prefersSupportedDesktopBrowse() {
        RecordingDesktop desktop = new RecordingDesktop(true, true);
        List<List<String>> commands = new ArrayList<>();

        assertTrue(BrowserLauncher.open(UI_URI, LINUX, desktop, commands::add));
        assertEquals(List.of(UI_URI), desktop.browsedUris);
        assertTrue(commands.isEmpty());
    }

    /**
     * Proves that Linux falls back to xdg-open when the desktop exists but cannot browse.
     */
    @Test
    void fallsBackToXdgOpenWhenLinuxDesktopBrowseIsUnsupported() {
        RecordingDesktop desktop = new RecordingDesktop(true, false);
        List<List<String>> commands = new ArrayList<>();

        assertTrue(BrowserLauncher.open(UI_URI, LINUX, desktop, commands::add));
        assertEquals(List.of(List.of(XDG_OPEN, UI_URI.toString())), commands);
        assertTrue(desktop.browsedUris.isEmpty());
    }

    /**
     * Proves that Linux falls back to xdg-open when the desktop is unsupported altogether.
     */
    @Test
    void fallsBackWhenDesktopIsEntirelyUnsupportedOnLinux() {
        RecordingDesktop desktop = new RecordingDesktop(false, false);
        List<List<String>> commands = new ArrayList<>();

        assertTrue(BrowserLauncher.open(UI_URI, LINUX, desktop, commands::add));
        assertEquals(List.of(List.of(XDG_OPEN, UI_URI.toString())), commands);
    }

    /**
     * Proves that an unsupported desktop on a system other than Linux is a failure and starts no process.
     */
    @Test
    void doesNotChangeUnsupportedNonLinuxBehavior() {
        RecordingDesktop desktop = new RecordingDesktop(false, false);
        List<List<String>> commands = new ArrayList<>();

        assertFalse(BrowserLauncher.open(UI_URI, "Windows 11", desktop, commands::add));
        assertTrue(commands.isEmpty());
    }

    /**
     * Proves that the launch fails when the Linux opener cannot be started.
     */
    @Test
    void returnsFailureWhenLinuxOpenerCannotStart() {
        RecordingDesktop desktop = new RecordingDesktop(false, false);
        BrowserLauncher.ProcessStarter failingStarter = command -> {
            throw new IOException("xdg-open unavailable");
        };

        assertFalse(BrowserLauncher.open(UI_URI, LINUX, desktop, failingStarter));
    }

    /**
     * Proves that a URI that is not the loopback UI is refused before any process is started.
     */
    @Test
    void rejectsUnsupportedUriBeforeStartingProcess() {
        RecordingDesktop desktop = new RecordingDesktop(false, false);
        List<List<String>> commands = new ArrayList<>();

        assertFalse(BrowserLauncher.open(URI.create("synesis://join/SLB3-test"), LINUX, desktop, commands::add));
        assertFalse(BrowserLauncher.open(URI.create("file:///tmp/bootstrap"), LINUX, desktop, commands::add));
        assertTrue(commands.isEmpty());
    }

    /**
     * Proves that Linux falls back to xdg-open when the desktop's browse call throws.
     */
    @Test
    void fallsBackAfterDesktopBrowseThrowsOnLinux() {
        RecordingDesktop desktop = new RecordingDesktop(true, true) {
            /**
             * Fails as a desktop whose browse bridge is unavailable.
             */
            @Override
            public void browse(URI uri) throws IOException {
                throw new IOException("desktop bridge unavailable");
            }
        };
        List<List<String>> commands = new ArrayList<>();

        assertTrue(BrowserLauncher.open(UI_URI, LINUX, desktop, commands::add));
        assertEquals(List.of(List.of(XDG_OPEN, UI_URI.toString())), commands);
    }

    // endregion

    // region Types

    /**
     * A desktop that records the URIs it was asked to browse, with configurable support.
     */
    private static class RecordingDesktop implements BrowserLauncher.DesktopAccess {

        /**
         * Whether the desktop reports that it is supported.
         */
        private final boolean supported;

        /**
         * Whether the desktop reports that it can browse.
         */
        private final boolean browseSupported;

        /**
         * The URIs the desktop was asked to browse.
         */
        private final List<URI> browsedUris = new ArrayList<>();

        /**
         * Creates a desktop with the given support.
         */
        private RecordingDesktop(boolean supported, boolean browseSupported) {
            this.supported = supported;
            this.browseSupported = browseSupported;
        }

        /**
         * Reports whether the desktop is supported.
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
            return browseSupported;
        }

        /**
         * Records the URI instead of opening it.
         */
        @Override
        public void browse(URI uri) throws IOException {
            browsedUris.add(uri);
        }
    }

    // endregion
}
