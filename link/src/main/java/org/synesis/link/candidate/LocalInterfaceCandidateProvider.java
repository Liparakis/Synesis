package org.synesis.link.candidate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.DatagramSocket;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Enumerates up interfaces without sending anything or changing network state.
 *
 * <p>Loopback interfaces, unspecified, multicast, loopback and link-local addresses are left out, and so is an IPv6
 * address this machine would not answer from. A global IPv6 address becomes an {@link CandidateType#IPV6}
 * candidate, everything else a {@link CandidateType#LAN} one.
 */
public final class LocalInterfaceCandidateProvider implements CandidateProvider {

    // region Constants

    /**
     * The highest UDP port.
     */
    private static final int MAX_PORT = 65_535;

    /**
     * The discard port the source-selection probe connects to; nothing is ever sent.
     */
    private static final int PROBE_PORT = 9;

    // endregion

    // region Fields

    /**
     * Stable provider identifier.
     */
    private final String id;

    /**
     * The advertised UDP port.
     */
    private final int port;

    /**
     * The priority of every candidate.
     */
    private final int priority;

    // endregion

    // region Constructors

    /**
     * Creates a local-interface provider for one validated UDP port.
     *
     * @param id       stable provider identifier
     * @param port     advertised UDP port
     * @param priority candidate priority
     * @throws IllegalArgumentException when the ID is blank, the port is out of range or the priority is negative
     */
    public LocalInterfaceCandidateProvider(String id, int port, int priority) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("provider ID is blank");
        }

        if (port < 1 || port > MAX_PORT || priority < 0) {
            throw new IllegalArgumentException("invalid local candidate values");
        }

        this.id = id;
        this.port = port;
        this.priority = priority;
    }

    // endregion

    // region Public methods

    /**
     * Returns the provider identifier given at construction.
     *
     * @return provider identifier
     */
    @Override
    public String id() {
        return id;
    }

    /**
     * Lists the usable addresses of every up, non-loopback interface, stopping early on cancellation.
     *
     * @param cancellation cooperative operation cancellation
     * @return a completed stage with the candidates, or a failed one when interfaces cannot be listed
     */
    @Override
    public CompletableFuture<List<Candidate>> gather(CandidateCancellation cancellation) {
        var result = new ArrayList<Candidate>();
        try {
            var interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                var network = interfaces.nextElement();
                if (cancellation.isCancelled()) {
                    break;
                }

                // An address on the loopback interface need not be a loopback address (WSL binds 10.255.255.254 there), and no other machine can reach it
                if (!network.isUp() || network.isLoopback()) {
                    continue;
                }

                for (var address : Collections.list(network.getInetAddresses())) {
                    if (cancellation.isCancelled()) {
                        break;
                    }

                    if (isUsable(address)) {
                        var type = address instanceof Inet6Address ipv6 && !ipv6.isSiteLocalAddress() ? CandidateType.IPV6 : CandidateType.LAN;
                        result.add(new Candidate(type, address, port, priority));
                    }
                }
            }
            return CompletableFuture.completedFuture(result);
        } catch (IOException exception) {
            return CompletableFuture.failedFuture(exception);
        }
    }

    // endregion

    // region Private helpers

    /**
     * Returns whether a peer could reach this machine at an interface address.
     *
     * @param address the interface address
     * @return false for unspecified, multicast, loopback and link-local addresses, and for an IPv6 address replies
     *         would not come from
     */
    private static boolean isUsable(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isMulticastAddress() || address.isLoopbackAddress()) {
            return false;
        }

        return !(address instanceof Inet6Address ipv6) || !ipv6.isLinkLocalAddress() && answersFrom(ipv6);
    }

    /**
     * Tells whether this machine sends from {@code address} to a neighbour in the same prefix.
     *
     * <p>The listener is bound to the wildcard address, so the operating system chooses the source of every reply.
     * Where an interface holds a stable and a temporary address in one prefix, as Windows does by default, it chooses
     * the temporary one, and a peer that dialled the stable one drops the reply as coming from a stranger. Connecting a
     * datagram socket selects that source and sends nothing. An address that cannot be probed is kept.
     *
     * @param address the interface address
     * @return whether replies to its prefix leave from it
     */
    private static boolean answersFrom(Inet6Address address) {
        var neighbour = address.getAddress();
        neighbour[neighbour.length - 1] ^= 1;
        try (var probe = new DatagramSocket()) {
            probe.connect(InetAddress.getByAddress(neighbour), PROBE_PORT);
            return Arrays.equals(probe.getLocalAddress().getAddress(), address.getAddress());
        } catch (IOException | UncheckedIOException unroutable) {
            return true;
        }
    }

    // endregion
}
