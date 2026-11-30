package org.synesis.link.protocol;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;
import org.synesis.link.candidate.Candidate;
import org.synesis.link.candidate.CandidateType;

/**
 * The endpoint list a compact invitation and its answer carry: how many, which ones, and how they are written.
 *
 * <p>Both links name the addresses one side may be reached on, and the other side cannot tell which of them its
 * network reaches, so both carry several and apply the same bounds and order.
 */
final class CompactEndpoints {

    // region Constants

    /**
     * Maximum number of endpoints one link carries.
     */
    static final int MAX = 8;

    /**
     * Length of an IPv4 address.
     */
    private static final int IPV4_BYTES = 4;

    /**
     * Length of an IPv6 address.
     */
    private static final int IPV6_BYTES = 16;

    /**
     * Bytes one endpoint takes at most: width byte, IPv6 address, port.
     */
    static final int MAX_ENCODED_BYTES_EACH = Byte.BYTES + IPV6_BYTES + Short.BYTES;

    /**
     * Preference order: candidate kind, priority, address width, address, port.
     */
    private static final Comparator<Candidate> ORDER = Comparator.comparingInt((Candidate candidate) -> rank(candidate.type()))
            .thenComparingInt(Candidate::priority)
            .thenComparingInt(candidate -> candidate.address().getAddress().length)
            .thenComparing(candidate -> HexFormat.of().formatHex(candidate.address().getAddress()))
            .thenComparingInt(Candidate::port);

    // endregion

    // region Constructors

    /**
     * Not instantiable: the class holds static operations.
     */
    private CompactEndpoints() {
    }

    // endregion

    // region Selection and validation

    /**
     * Selects the endpoints to offer, most promising first. Every kind of candidate is represented before any kind is
     * repeated, so a machine with more addresses than fit still offers a LAN address beside its public ones.
     *
     * @param candidates complete local candidate collection
     * @return one to {@link #MAX} distinct endpoints in preference order
     * @throws IllegalArgumentException if no usable endpoint exists
     */
    static List<Candidate> select(Collection<Candidate> candidates) {
        Objects.requireNonNull(candidates, "candidates");

        // A candidate and its position among candidates of its kind, from 1, which decides its round
        record Turn(Candidate candidate, int ofItsType) {
        }

        var seenOfType = new EnumMap<CandidateType, Integer>(CandidateType.class);
        var selected = candidates.stream()
                .filter(Objects::nonNull)
                .filter(candidate -> candidate.type() != CandidateType.RELAY)
                .filter(candidate -> isIpAddress(candidate.address()))
                .sorted(ORDER)
                .filter(distinct())
                .map(candidate -> new Turn(candidate, seenOfType.merge(candidate.type(), 1, Integer::sum)))
                .sorted(Comparator.comparingInt(Turn::ofItsType))
                .map(Turn::candidate)
                .limit(MAX)
                .toList();
        if (selected.isEmpty()) {
            throw new IllegalArgumentException("no usable compact endpoint");
        }

        return selected;
    }

    /**
     * Checks a list a link is built from: one to {@link #MAX} distinct, directly dialable endpoints.
     *
     * @param values endpoints in preference order
     * @return the endpoints with their priority cleared, which the encoding does not carry
     * @throws IllegalArgumentException if the list breaks a bound
     */
    static List<Candidate> validate(List<Candidate> values) {
        Objects.requireNonNull(values, "endpoints");
        if (values.isEmpty() || values.size() > MAX) {
            throw new IllegalArgumentException("a compact link carries 1 to " + MAX + " endpoints");
        }

        var endpoints = values.stream().map(CompactEndpoints::validateOne).toList();
        if (!endpoints.stream().allMatch(distinct())) {
            throw new IllegalArgumentException("compact endpoints must be distinct");
        }

        return endpoints;
    }

    // endregion

    // region Encoding

    /**
     * Writes a count byte and, for each endpoint, its address width (4 or 16), address, and port.
     *
     * @param output    the stream
     * @param endpoints validated endpoints
     * @throws IOException when the stream fails
     */
    static void write(DataOutputStream output, List<Candidate> endpoints) throws IOException {
        output.writeByte(endpoints.size());
        for (var endpoint : endpoints) {
            var address = endpoint.address().getAddress();
            output.writeByte(address.length);
            output.write(address);
            output.writeShort(endpoint.port());
        }
    }

    /**
     * Reads what {@link #write} wrote. An IPv6 address reads back as an IPv6 candidate and an IPv4 one as a manual
     * candidate, because the encoding does not carry the kind.
     *
     * @param input the stream
     * @return the endpoints, not yet validated
     * @throws IOException if the count, a width, or a port is outside the layout
     */
    static List<Candidate> read(DataInputStream input) throws IOException {
        var count = input.readUnsignedByte();
        if (count == 0 || count > MAX) {
            throw new IOException("invalid compact endpoint count");
        }

        var endpoints = new ArrayList<Candidate>(count);
        for (var index = 0; index < count; index++) {
            var addressLength = input.readUnsignedByte();
            if (addressLength != IPV4_BYTES && addressLength != IPV6_BYTES) {
                throw new IOException("compact endpoint must be IPv4 or IPv6");
            }

            if (input.available() < addressLength) {
                throw new IOException("truncated compact endpoint");
            }

            var address = input.readNBytes(addressLength);
            var port = input.readUnsignedShort();
            if (port == 0) {
                throw new IOException("compact endpoint port is zero");
            }

            var type = addressLength == IPV6_BYTES ? CandidateType.IPV6 : CandidateType.MANUAL;
            endpoints.add(new Candidate(type, InetAddress.getByAddress(address), port, 0));
        }
        return endpoints;
    }

    // endregion

    // region Private helpers

    /**
     * Checks one endpoint is directly dialable.
     *
     * @param value the endpoint
     * @return the endpoint with its priority cleared
     * @throws IllegalArgumentException when it is a relay, unspecified, multicast or link-local
     */
    private static Candidate validateOne(Candidate value) {
        Objects.requireNonNull(value, "endpoint");
        var address = value.address();
        if (value.type() == CandidateType.RELAY || address.isAnyLocalAddress() || address.isMulticastAddress() || address instanceof Inet6Address ipv6 && ipv6.isLinkLocalAddress()) {
            throw new IllegalArgumentException("compact endpoint is not directly usable");
        }

        if (!isIpAddress(address)) {
            throw new IllegalArgumentException("compact endpoint must be IPv4 or IPv6");
        }

        return new Candidate(value.type(), address, value.port(), 0);
    }

    /**
     * Returns whether an address has the width of IPv4 or IPv6.
     *
     * @param address the address
     * @return whether it is 4 or 16 bytes
     */
    private static boolean isIpAddress(InetAddress address) {
        var length = address.getAddress().length;
        return length == IPV4_BYTES || length == IPV6_BYTES;
    }

    /**
     * Returns a stateful filter that passes each address and port once.
     *
     * @return a fresh filter
     */
    private static Predicate<Candidate> distinct() {
        var seen = new HashSet<String>();
        return candidate -> seen.add(HexFormat.of().formatHex(candidate.address().getAddress()) + ":" + candidate.port());
    }

    /**
     * Ranks a candidate kind, lower first: the kinds most likely to be reachable from another network come first.
     *
     * @param type the kind
     * @return the rank
     */
    private static int rank(CandidateType type) {
        return switch (type) {
            case SERVER_REFLEXIVE -> 0;
            case IPV6 -> 1;
            case MANUAL -> 2;
            case MAPPED_IPV4 -> 3;
            case LAN -> 4;
            case RELAY -> 5;
        };
    }

    // endregion
}
