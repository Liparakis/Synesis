package org.synesis.link.candidate;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Immutable compatible local/remote direct-connectivity pair.
 *
 * <p>The pair identifier names each address only by a short digest, so diagnostics can tell pairs apart without
 * exposing the addresses.
 *
 * @param local  local endpoint candidate
 * @param remote signed remote endpoint candidate
 */
public record CandidatePair(Candidate local, Candidate remote) {

    /**
     * Hex characters of the address digest kept in an identifier.
     */
    private static final int FINGERPRINT_LENGTH = 12;

    /**
     * Validates pair values; compatibility is enforced by {@link CandidatePairs}.
     */
    public CandidatePair {
        Objects.requireNonNull(local, "local candidate");
        Objects.requireNonNull(remote, "remote candidate");
    }

    /**
     * Returns the stable pair identifier used in bounded diagnostics.
     *
     * @return deterministic candidate-pair identifier
     */
    public String identifier() {
        return local.type() + "/" + remote.type() + "/h" + fingerprint(local) + ":" + local.port() + "/h" + fingerprint(remote) + ":" + remote.port();
    }

    /**
     * Returns a short SHA-256 digest of a candidate's address.
     *
     * @param candidate the candidate
     * @return the first {@value #FINGERPRINT_LENGTH} hex characters of the digest
     */
    private static String fingerprint(Candidate candidate) {
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(candidate.addressBytes());
            return HexFormat.of().formatHex(digest).substring(0, FINGERPRINT_LENGTH);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
