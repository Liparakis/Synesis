package org.synesis.link.identity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import org.junit.jupiter.api.Test;

/**
 * Verifies identity generation, signatures, node IDs, and local persistence.
 */
final class NodeIdentityTest {

    /**
     * Proves that a generated identity signs and verifies a message, rejects another message, derives its node ID
     * from the key, hides the private key from toString and differs from another identity.
     */
    @Test
    void generatesSignsVerifiesAndRedacts() throws GeneralSecurityException {
        NodeIdentity identity = NodeIdentity.generate();
        byte[] message = "synesis-link".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] signature = identity.sign(message);

        assertTrue(identity.verify(message, signature));
        assertFalse(identity.verify("other".getBytes(java.nio.charset.StandardCharsets.UTF_8), signature));
        assertTrue(identity.nodeId().startsWith("sl1-"));
        assertEquals(NodeIdentity.deriveNodeId(identity.publicKeyEncoded()), identity.nodeId());
        assertFalse(identity.toString().contains("PRIVATE"));
        assertNotEquals(identity.nodeId(), NodeIdentity.generate().nodeId());
    }

    /**
     * Proves that signatures verify against the encoded public key and that a different message, a malformed key and
     * a wrong-length signature are refused.
     */
    @Test
    void verifiesSignaturesAgainstEncodedKeys() throws GeneralSecurityException {
        NodeIdentity identity = NodeIdentity.generate();
        byte[] message = "synesis-link".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] signature = identity.sign(message);

        assertTrue(NodeIdentity.verifySignature(identity.publicKeyEncoded(), message, signature));
        assertFalse(NodeIdentity.verifySignature(identity.publicKeyEncoded(), "tampered".getBytes(java.nio.charset.StandardCharsets.UTF_8), signature));
        assertThrows(GeneralSecurityException.class, () -> NodeIdentity.verifySignature(new byte[]{1, 2, 3}, message, signature));
        assertThrows(GeneralSecurityException.class, () -> NodeIdentity.verifySignature(identity.publicKeyEncoded(), message, new byte[signature.length - 1]));
    }

    /**
     * Proves that a node ID is recognized only in its exact lowercase form and that wrong prefixes, lengths and null
     * are not.
     */
    @Test
    void recognizesOnlyCanonicalNodeIds() throws GeneralSecurityException {
        String nodeId = NodeIdentity.generate().nodeId();

        assertTrue(NodeIdentity.isNodeId(nodeId));
        assertFalse(NodeIdentity.isNodeId(nodeId.toUpperCase(java.util.Locale.ROOT)));
        assertFalse(NodeIdentity.isNodeId("xx1-" + nodeId.substring(4)));
        assertFalse(NodeIdentity.isNodeId(nodeId.substring(1)));
        assertFalse(NodeIdentity.isNodeId(nodeId + "0"));
        assertFalse(NodeIdentity.isNodeId(null));
    }

    /**
     * Proves that an identity saved to a file loads back with the same node ID and that a second save to the same
     * file fails.
     */
    @Test
    void savesAndLoadsWithoutReplacing() throws Exception {
        Path path = Files.createTempFile("synesis-link-identity", ".bin");
        Files.delete(path);
        var store = new FileIdentityStore(path);
        NodeIdentity original = NodeIdentity.generate();
        store.save(original);

        NodeIdentity loaded = store.load();
        assertEquals(original.nodeId(), loaded.nodeId());
        org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class, () -> store.save(NodeIdentity.generate()));
        Files.deleteIfExists(path);
    }
}
