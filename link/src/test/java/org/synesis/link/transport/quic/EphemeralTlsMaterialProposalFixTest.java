package org.synesis.link.transport.quic;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.nio.file.Files;
import org.junit.jupiter.api.Test;

/**
 * Proves that {@link EphemeralTlsMaterial} removes its keystore from disk as soon as the key is loaded.
 */
final class EphemeralTlsMaterialProposalFixTest {

    /**
     * The private key lives in memory only once {@link EphemeralTlsMaterial#create()} returns, and a later close finds
     * nothing left to delete.
     *
     * @throws Exception when generation fails
     */
    @Test
    void keystoreDirectoryIsGoneRightAfterCreate() throws Exception {
        var material = EphemeralTlsMaterial.create();

        assertNotNull(material.key);
        assertNotNull(material.certificate);
        assertFalse(Files.exists(material.directory), material.directory.toString());
        assertDoesNotThrow(material::close);
    }
}
