package org.synesis.link.transport.quic;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Comparator;
import java.util.Locale;

/**
 * Creates short-lived transport-only TLS material outside the identity store.
 *
 * <p>The certificate authenticates nothing: peers are authenticated by the Link handshake, so a fresh self-signed key
 * per endpoint is enough. It is generated with the JDK's own {@code keytool} into a temporary directory that is deleted
 * as soon as the key is loaded, so the private key does not stay on disk for the endpoint's lifetime; {@link #close()}
 * deletes whatever that first attempt could not.
 */
public final class EphemeralTlsMaterial implements AutoCloseable {

    // region Constants

    /**
     * The keystore password; the keystore is temporary and its key authenticates nothing.
     */
    private static final String PASSWORD = "synesis-ephemeral";

    /**
     * The key alias in the keystore.
     */
    private static final String ALIAS = "quic";

    /**
     * The keystore type.
     */
    private static final String STORE_TYPE = "PKCS12";

    // endregion

    // region Fields

    /**
     * Temporary directory containing the generated transport keystore.
     */
    final Path directory;

    /**
     * Generated private key for transport-only TLS.
     */
    public final PrivateKey key;

    /**
     * Generated certificate for transport-only TLS.
     */
    public final X509Certificate certificate;

    // endregion

    // region Constructors

    /**
     * Wraps generated material.
     *
     * @param directory   the temporary directory
     * @param key         the private key
     * @param certificate the certificate
     */
    private EphemeralTlsMaterial(Path directory, PrivateKey key, X509Certificate certificate) {
        this.directory = directory;
        this.key = key;
        this.certificate = certificate;
    }

    // endregion

    // region Public methods

    /**
     * Generates one short-lived transport-only TLS keypair and certificate bundle.
     *
     * @return generated TLS material
     * @throws Exception if key generation or keystore loading fails
     */
    public static EphemeralTlsMaterial create() throws Exception {
        var directory = Files.createTempDirectory("synesis-link-tls");
        try {
            var store = directory.resolve("transport.p12");
            var executable = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win") ? "keytool.exe" : "keytool";
            var keytool = Path.of(System.getProperty("java.home"), "bin", executable).toString();
            var process = new ProcessBuilder(keytool, "-genkeypair", "-alias", ALIAS, "-keyalg", "RSA", "-keystore", store.toString(), "-storetype", STORE_TYPE, "-storepass",
                    PASSWORD, "-keypass", PASSWORD, "-dname", "CN=synesis-link", "-validity", "1", "-noprompt").redirectErrorStream(true).start();
            if (process.waitFor() != 0) {
                throw new IllegalStateException("ephemeral TLS generation failed");
            }

            var keyStore = KeyStore.getInstance(STORE_TYPE);
            try (var input = Files.newInputStream(store)) {
                keyStore.load(input, PASSWORD.toCharArray());
            }
            var material = new EphemeralTlsMaterial(directory, (PrivateKey) keyStore.getKey(ALIAS, PASSWORD.toCharArray()), (X509Certificate) keyStore.getCertificate(ALIAS));
            try {
                delete(directory);
            } catch (IOException retriedOnClose) {
                // A file another process still holds open, as a scanner can on Windows, is deleted by close() instead
            }
            return material;
        } catch (Exception failure) {
            delete(directory);
            throw failure;
        }
    }

    /**
     * Deletes the temporary directory if {@link #create()} could not.
     *
     * @throws IOException when it cannot be deleted
     */
    @Override
    public void close() throws IOException {
        if (Files.exists(directory)) {
            delete(directory);
        }
    }

    // endregion

    // region Private helpers

    /**
     * Deletes a directory tree, deepest entries first.
     *
     * @param directory the directory
     * @throws IOException when an entry cannot be deleted
     */
    private static void delete(Path directory) throws IOException {
        try (var paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException exception) {
                    throw new UncheckedIOException(exception);
                }
            });
        } catch (UncheckedIOException exception) {
            throw exception.getCause();
        }
    }

    // endregion
}
