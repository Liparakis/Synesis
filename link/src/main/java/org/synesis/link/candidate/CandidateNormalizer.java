package org.synesis.link.candidate;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * Validates, canonicalizes, and deduplicates runtime candidates.
 *
 * <p>An unsafe address (unspecified, multicast, or a loopback, private or unscoped link-local one the policy does not
 * allow) fails the whole list; a candidate of a type the policy turns off, or a relay, is silently dropped. IPv4-mapped
 * IPv6 addresses are unwrapped to IPv4, and of two candidates for the same route the lower priority value wins.
 */
final class CandidateNormalizer {

    // region Constants

    /**
     * Length of an IPv4 address.
     */
    private static final int IPV4_BYTES = 4;

    /**
     * Length of an IPv6 address.
     */
    private static final int IPV6_BYTES = 16;

    /**
     * Number of leading zero bytes in an IPv4-mapped IPv6 address ({@code ::ffff:a.b.c.d}).
     */
    private static final int MAPPED_ZERO_PREFIX = 10;

    /**
     * Output order: priority, type name, address, port.
     */
    private static final Comparator<Candidate> ORDER = Comparator.comparingInt(Candidate::priority)
            .thenComparing(candidate -> candidate.type().name())
            .thenComparing(candidate -> HexFormat.of().formatHex(candidate.addressBytes()))
            .thenComparingInt(Candidate::port);

    // endregion

    // region Constructors

    /**
     * Not instantiable: the class holds static operations.
     */
    private CandidateNormalizer() {
    }

    // endregion

    // region Normalization

    /**
     * Normalizes candidates before pair generation.
     *
     * @param candidates candidate values to validate
     * @param policy     privacy and address policy
     * @return sorted duplicate-free candidates
     * @throws IllegalArgumentException when an unsafe address is supplied
     */
    static List<Candidate> normalize(Collection<Candidate> candidates, CandidateGatheringPolicy policy) {
        if (candidates == null || policy == null) {
            throw new NullPointerException("candidates/policy");
        }

        if (candidates.size() > policy.maxTotalCandidates()) {
            throw new IllegalArgumentException("too many candidates");
        }

        var unique = new LinkedHashMap<String, Candidate>();
        for (var source : candidates) {
            if (source == null) {
                throw new IllegalArgumentException("null candidate");
            }

            var candidate = canonical(source, policy);
            if (candidate == null) {
                continue;
            }

            var key = candidate.type() + ":" + HexFormat.of().formatHex(candidate.addressBytes()) + ":" + candidate.port();
            var prior = unique.get(key);
            if (prior == null || candidate.priority() < prior.priority()) {
                unique.put(key, candidate);
            }
        }
        var result = new ArrayList<>(unique.values());
        result.sort(ORDER);
        return List.copyOf(result);
    }

    // endregion

    // region Private helpers

    /**
     * Validates one candidate and returns its canonical form.
     *
     * @param source the candidate
     * @param policy privacy and address policy
     * @return the canonical candidate, or {@code null} when the policy drops it
     * @throws IllegalArgumentException when the address is unsafe or does not match the type
     */
    private static Candidate canonical(Candidate source, CandidateGatheringPolicy policy) {
        var address = source.address();
        var bytes = address.getAddress();
        if (bytes.length == IPV6_BYTES && isMapped(bytes)) {
            address = byAddress(Arrays.copyOfRange(bytes, IPV6_BYTES - IPV4_BYTES, IPV6_BYTES));
        }

        if (address.isAnyLocalAddress() || address.isMulticastAddress()) {
            throw new IllegalArgumentException("unspecified or multicast candidate");
        }

        if (address.isLoopbackAddress() && !policy.allowLoopback()) {
            throw new IllegalArgumentException("loopback candidate");
        }

        if (address.isSiteLocalAddress() && !policy.allowPrivate()) {
            throw new IllegalArgumentException("private candidate");
        }

        if (address instanceof Inet6Address ipv6 && ipv6.isLinkLocalAddress() && ipv6.getScopeId() == 0) {
            throw new IllegalArgumentException("link-local candidate lacks scope");
        }

        var type = source.type();
        if (type == CandidateType.RELAY) {
            return null;
        }

        // The original bytes, so a mapped candidate given in IPv4-mapped IPv6 form is refused
        if (type == CandidateType.MAPPED_IPV4 && bytes.length != IPV4_BYTES) {
            throw new IllegalArgumentException("mapped candidate is not IPv4");
        }

        if (type == CandidateType.IPV6 && address.getAddress().length != IPV6_BYTES) {
            throw new IllegalArgumentException("IPv6 candidate is not IPv6");
        }

        var allowed = switch (type) {
            case IPV6 -> policy.allowGlobalIpv6();
            case MAPPED_IPV4 -> policy.allowMappedIpv4();
            case SERVER_REFLEXIVE -> policy.allowServerReflexive();
            default -> true;
        };
        return allowed ? new Candidate(type, address, source.port(), source.priority()) : null;
    }

    /**
     * Returns whether a 16-byte address is an IPv4-mapped IPv6 address.
     *
     * @param bytes the address
     * @return whether it has the {@code ::ffff:0:0/96} prefix
     */
    private static boolean isMapped(byte[] bytes) {
        for (var index = 0; index < MAPPED_ZERO_PREFIX; index++) {
            if (bytes[index] != 0) {
                return false;
            }
        }
        return bytes[MAPPED_ZERO_PREFIX] == (byte) 0xff && bytes[MAPPED_ZERO_PREFIX + 1] == (byte) 0xff;
    }

    /**
     * Wraps raw IPv4 bytes as an address.
     *
     * @param bytes four address bytes
     * @return the address
     */
    private static InetAddress byAddress(byte[] bytes) {
        try {
            return InetAddress.getByAddress(bytes);
        } catch (UnknownHostException impossible) {
            throw new AssertionError(impossible);
        }
    }

    // endregion
}
