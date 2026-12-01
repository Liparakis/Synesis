package org.synesis.link.identity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import org.junit.jupiter.api.Test;

/**
 * Proves that {@link NodeIdentity#fromEncoded} refuses a public key that does not belong to the private key.
 */
final class NodeIdentityProposalFixTest {

    /**
     * A stored public key from one pair and a private key from another must not become an identity that claims the
     * first node's ID while signing as the second.
     *
     * @throws Exception when key generation fails
     */
    @Test
    void fromEncodedRefusesKeysFromDifferentPairs() throws Exception {
        var generator = KeyPairGenerator.getInstance("Ed25519");
        var claimed = generator.generateKeyPair();
        var signing = generator.generateKeyPair();

        var failure = assertThrows(GeneralSecurityException.class, () -> NodeIdentity.fromEncoded(claimed.getPublic().getEncoded(), signing.getPrivate().getEncoded()));

        assertEquals("Ed25519 public key does not belong to the private key", failure.getMessage());
    }

    /**
     * The keys of one pair still reconstruct the same identity.
     *
     * @throws Exception when key generation fails
     */
    @Test
    void fromEncodedAcceptsKeysOfOnePair() throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();

        var identity = NodeIdentity.fromEncoded(pair.getPublic().getEncoded(), pair.getPrivate().getEncoded());

        assertEquals(NodeIdentity.deriveNodeId(pair.getPublic().getEncoded()), identity.nodeId());
    }
}
