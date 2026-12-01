package org.synesis.link.identity;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.HexFormat;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * An Ed25519 Synesis node identity.
 *
 * <p>The object is immutable and thread-safe. It owns references to the JDK key objects supplied at construction;
 * callers must not mutate provider objects outside the JDK key contract. The node ID is {@code sl1-} and the lowercase
 * hexadecimal SHA-256 of the X.509 public key, so it names the key and nothing else. Private key material is never
 * included in {@link #toString()} and leaves the object only through the package-private store encoding.</p>
 *
 * @since 1.0
 */
public final class NodeIdentity {

    // region Constants

    /**
     * The key algorithm, which is also the signature algorithm.
     */
    private static final String ALGORITHM = "Ed25519";

    /**
     * The family name some providers report for an Ed25519 key.
     */
    private static final String ALGORITHM_FAMILY = "EdDSA";

    /**
     * The digest the node ID is derived with.
     */
    private static final String DIGEST = "SHA-256";

    /**
     * The prefix of every node ID, which versions the derivation.
     */
    private static final String NODE_ID_PREFIX = "sl1-";

    /**
     * A well-formed node ID: the prefix and 64 lowercase hexadecimal characters.
     */
    private static final Pattern NODE_ID_PATTERN = Pattern.compile(NODE_ID_PREFIX + "[0-9a-f]{64}");

    /**
     * The largest public-key encoding accepted.
     */
    private static final int MAX_PUBLIC_KEY_BYTES = 16_384;

    /**
     * The largest private-key encoding accepted.
     */
    private static final int MAX_PRIVATE_KEY_BYTES = 16_384;

    /**
     * The fixed message {@link #fromEncoded} signs and verifies to prove that the decoded public key belongs to the decoded
     * private key.
     */
    private static final byte[] KEY_PAIR_CHALLENGE = "synesis-node-identity-key-pair-check".getBytes(StandardCharsets.US_ASCII);

    // endregion

    // region Fields

    /**
     * The public key.
     */
    private final PublicKey publicKey;

    /**
     * The private key, used only to sign.
     */
    private final PrivateKey privateKey;

    /**
     * The X.509 public-key encoding, copied out on every read.
     */
    private final byte[] publicKeyEncoded;

    /**
     * The node ID derived from {@link #publicKeyEncoded}.
     */
    private final String nodeId;

    // endregion

    // region Constructors

    /**
     * Wraps a key pair after checking its algorithm and encoding sizes.
     *
     * @param keyPair the key pair
     * @throws IllegalArgumentException when the pair is not Ed25519 or an encoding is out of bounds
     */
    private NodeIdentity(KeyPair keyPair) {
        this.publicKey = Objects.requireNonNull(keyPair.getPublic(), "public key");
        this.privateKey = Objects.requireNonNull(keyPair.getPrivate(), "private key");
        if (isUnsupportedAlgorithm(publicKey.getAlgorithm()) || isUnsupportedAlgorithm(privateKey.getAlgorithm())) {
            throw new IllegalArgumentException("Only Ed25519 key pairs are supported");
        }

        this.publicKeyEncoded = publicKey.getEncoded().clone();
        if (outOfBounds(publicKeyEncoded, MAX_PUBLIC_KEY_BYTES) || outOfBounds(privateKey.getEncoded(), MAX_PRIVATE_KEY_BYTES)) {
            throw new IllegalArgumentException("Unsupported key encoding size");
        }

        this.nodeId = deriveNodeId(publicKeyEncoded);
    }

    // endregion

    // region Factories

    /**
     * Generates a new identity using the JDK provider's secure randomness.
     *
     * @return a new identity with a fresh private key
     * @throws GeneralSecurityException if the runtime has no Ed25519 generator
     */
    public static NodeIdentity generate() throws GeneralSecurityException {
        return new NodeIdentity(KeyPairGenerator.getInstance(ALGORITHM).generateKeyPair());
    }

    /**
     * Wraps an externally supplied Ed25519 key pair.
     *
     * @param keyPair key pair; neither key may be {@code null}
     * @return an immutable identity wrapper
     * @throws NullPointerException     if {@code keyPair} or a key is {@code null}
     * @throws IllegalArgumentException if the pair is not Ed25519
     */
    public static NodeIdentity from(KeyPair keyPair) {
        return new NodeIdentity(Objects.requireNonNull(keyPair, "key pair"));
    }

    /**
     * Reconstructs an identity from standard encoded key material.
     *
     * @param publicKeyEncoded  X.509 public-key bytes
     * @param privateKeyEncoded PKCS#8 private-key bytes
     * @return the reconstructed identity
     * @throws GeneralSecurityException if either encoding is invalid or the public key does not belong to the private key
     * @throws NullPointerException     if either argument is {@code null}
     * @throws IllegalArgumentException if an encoding exceeds the bounded size
     */
    public static NodeIdentity fromEncoded(byte[] publicKeyEncoded, byte[] privateKeyEncoded) throws GeneralSecurityException {
        Objects.requireNonNull(publicKeyEncoded, "public key");
        Objects.requireNonNull(privateKeyEncoded, "private key");
        if (outOfBounds(publicKeyEncoded, MAX_PUBLIC_KEY_BYTES) || outOfBounds(privateKeyEncoded, MAX_PRIVATE_KEY_BYTES)) {
            throw new IllegalArgumentException("Key encoding exceeds the supported bound");
        }

        var factory = KeyFactory.getInstance(ALGORITHM);
        var publicKey = factory.generatePublic(new X509EncodedKeySpec(publicKeyEncoded));
        var privateKey = factory.generatePrivate(new PKCS8EncodedKeySpec(privateKeyEncoded));
        var identity = from(new KeyPair(publicKey, privateKey));
        // Two keys that disagree would sign as one node under the ID of another, and every peer would reject the signatures
        if (!identity.verify(KEY_PAIR_CHALLENGE, identity.sign(KEY_PAIR_CHALLENGE))) {
            throw new GeneralSecurityException("Ed25519 public key does not belong to the private key");
        }

        return identity;
    }

    // endregion

    // region Static helpers

    /**
     * Derives a node ID from canonical encoded public-key material.
     *
     * @param publicKeyEncoded X.509 public-key bytes
     * @return the deterministic lowercase hexadecimal node ID
     * @throws NullPointerException if {@code publicKeyEncoded} is {@code null}
     */
    public static String deriveNodeId(byte[] publicKeyEncoded) {
        Objects.requireNonNull(publicKeyEncoded, "public key");
        try {
            return NODE_ID_PREFIX + HexFormat.of().formatHex(MessageDigest.getInstance(DIGEST).digest(publicKeyEncoded));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError("SHA-256 is required by the Java platform", impossible);
        }
    }

    /**
     * Tells whether a string is a well-formed node ID: {@code sl1-} followed by 64 lowercase hexadecimal characters.
     * It does not prove that any key derives this ID.
     *
     * @param value candidate text; may be {@code null}
     * @return {@code true} only for a well-formed node ID
     */
    public static boolean isNodeId(String value) {
        return value != null && NODE_ID_PATTERN.matcher(value).matches();
    }

    /**
     * Verifies an Ed25519 signature against an X.509-encoded public key. Callers decide how a {@code false} result or
     * a thrown failure is reported.
     *
     * @param publicKeyEncoded X.509 public-key bytes
     * @param message          exact signed bytes
     * @param signature        signature bytes
     * @return {@code true} only when the signature is valid for the message and key
     * @throws GeneralSecurityException if the key encoding is invalid or the signature is malformed, such as one of
     *                                  the wrong length
     * @throws NullPointerException     if an argument is {@code null}
     */
    public static boolean verifySignature(byte[] publicKeyEncoded, byte[] message, byte[] signature) throws GeneralSecurityException {
        return verify(KeyFactory.getInstance(ALGORITHM).generatePublic(new X509EncodedKeySpec(publicKeyEncoded)), message, signature);
    }

    // endregion

    // region Public methods

    /**
     * Returns the stable node identifier derived from the canonical public key.
     *
     * @return lowercase hexadecimal SHA-256 identifier prefixed with {@code sl1-}; safe to log
     */
    public String nodeId() {
        return nodeId;
    }

    /**
     * Returns a copy of the X.509 public-key encoding.
     *
     * @return public-key bytes; contains no private secret
     */
    public byte[] publicKeyEncoded() {
        return publicKeyEncoded.clone();
    }

    /**
     * Signs a message with the identity's private key.
     *
     * @param message exact bytes to sign; never {@code null}
     * @return a fresh Ed25519 signature
     * @throws GeneralSecurityException if signing fails
     * @throws NullPointerException     if {@code message} is {@code null}
     */
    public byte[] sign(byte[] message) throws GeneralSecurityException {
        Objects.requireNonNull(message, "message");
        var signature = Signature.getInstance(ALGORITHM);
        signature.initSign(privateKey);
        signature.update(message);
        return signature.sign();
    }

    /**
     * Verifies a signature made by this identity.
     *
     * @param message        exact signed bytes; never {@code null}
     * @param signatureBytes signature bytes; never {@code null}
     * @return {@code true} only when the signature is valid
     * @throws GeneralSecurityException if verification cannot be performed
     * @throws NullPointerException     if an argument is {@code null}
     */
    public boolean verify(byte[] message, byte[] signatureBytes) throws GeneralSecurityException {
        Objects.requireNonNull(message, "message");
        Objects.requireNonNull(signatureBytes, "signature");
        return verify(publicKey, message, signatureBytes);
    }

    /**
     * Returns a redacted description containing no key material.
     *
     * @return safe diagnostic text
     */
    @Override
    public String toString() {
        return "NodeIdentity[nodeId=" + nodeId + "]";
    }

    // endregion

    // region Package-private

    /**
     * Returns the PKCS#8 private-key encoding for a key store to persist; the caller clears it after use.
     *
     * @return a fresh copy of the private-key encoding
     */
    byte[] privateKeyEncodedForStore() {
        // Copied again because a provider may hand out its own array, which the caller's clearing must not reach
        return privateKey.getEncoded().clone();
    }

    // endregion

    // region Private helpers

    /**
     * Verifies an Ed25519 signature with a parsed public key.
     *
     * @param key       the public key
     * @param message   the signed bytes
     * @param signature the signature
     * @return whether the signature is valid
     * @throws GeneralSecurityException if the signature is malformed
     */
    private static boolean verify(PublicKey key, byte[] message, byte[] signature) throws GeneralSecurityException {
        var verifier = Signature.getInstance(ALGORITHM);
        verifier.initVerify(key);
        verifier.update(message);
        return verifier.verify(signature);
    }

    /**
     * Tells whether a key encoding is empty or longer than its bound.
     *
     * @param encoded the encoding
     * @param maximum the largest accepted length
     * @return whether it is out of bounds
     */
    private static boolean outOfBounds(byte[] encoded, int maximum) {
        return encoded.length == 0 || encoded.length > maximum;
    }

    /**
     * Tells whether a key reports an algorithm other than Ed25519.
     *
     * @param algorithm the reported algorithm name
     * @return whether it is unsupported
     */
    private static boolean isUnsupportedAlgorithm(String algorithm) {
        return !ALGORITHM.equals(algorithm) && !ALGORITHM_FAMILY.equals(algorithm);
    }

    // endregion
}
