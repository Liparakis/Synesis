package org.synesis.link.portmap;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;

/**
 * A UDP port the home router forwards to this machine, asked for over UPnP. Closing it asks the router to remove the
 * forward.
 *
 * <p>Two home routers both drop traffic their own side did not start, and on the common Linux-based ones an early
 * packet from the other side even takes the port the host would answer from. A forward the router was asked for comes
 * before both, so a joiner reaches the host directly. It changes a setting on the user's router, so it is only asked
 * for when the user chose to.
 *
 * @since 1.0
 */
public final class RouterPortMapping implements AutoCloseable {

    // region Constants

    /**
     * How long the router keeps the forward if this process ends without removing it.
     */
    static final Duration LEASE = Duration.ofHours(1);

    /**
     * Bound for the router search and each request to it.
     */
    private static final Duration TIMEOUT = Duration.ofSeconds(2);

    /**
     * The SSDP port, used only to make a probe socket pick the source address toward the router.
     */
    private static final int PROBE_PORT = 1900;

    /**
     * First octet of the multicast and reserved IPv4 range, which is never public.
     */
    private static final int FIRST_RESERVED_OCTET = 224;

    /**
     * First octet of the shared address space 100.64.0.0/10 used by carrier NAT.
     */
    private static final int SHARED_FIRST_OCTET = 100;

    /**
     * Lowest second octet of the shared address space.
     */
    private static final int SHARED_SECOND_LOW = 64;

    /**
     * Highest second octet of the shared address space.
     */
    private static final int SHARED_SECOND_HIGH = 127;

    // endregion

    // region Fields

    /**
     * The router that holds the forward.
     */
    private final UpnpGateway gateway;

    /**
     * The public address and port the router forwards.
     */
    private final InetSocketAddress external;

    // endregion

    // region Constructors

    /**
     * Wraps an open forward.
     *
     * @param gateway  the router
     * @param external the public endpoint
     */
    private RouterPortMapping(UpnpGateway gateway, InetSocketAddress external) {
        this.gateway = gateway;
        this.external = external;
    }

    // endregion

    // region Public methods

    /**
     * Finds the router and asks it to forward the same public UDP port to {@code localPort}.
     *
     * @param localPort the listening port on this machine
     * @return the open forward
     * @throws IOException with a short reason when no router answers, the router refuses, or the router's own address is
     *                     not public, as behind a second router or an operator's NAT, where a forward cannot be
     *                     reached from the Internet
     */
    public static RouterPortMapping open(int localPort) throws IOException {
        var gateway = UpnpGateway.discover(TIMEOUT).orElseThrow(() -> new IOException("no UPnP router answered"));
        return open(gateway, localPort);
    }

    /**
     * Returns the public address and port the router forwards.
     *
     * @return public endpoint
     */
    public InetSocketAddress external() {
        return external;
    }

    /**
     * Asks the router to remove the forward; a router that does not answer keeps it until the lease ends.
     */
    @Override
    public void close() {
        try {
            gateway.deleteUdpMapping(external.getPort());
        } catch (IOException unanswered) {
            // The lease removes it
        }
    }

    /**
     * Returns a diagnostic value that names the port only, since the public address identifies the user.
     *
     * @return the diagnostic value
     */
    @Override
    public String toString() {
        return "RouterPortMapping[" + external.getPort() + "]";
    }

    // endregion

    // region Package-private

    /**
     * Asks a known router to forward the same public UDP port to {@code localPort}.
     *
     * @param gateway   the router
     * @param localPort the listening port on this machine
     * @return the open forward
     * @throws IOException when the router's address is not public or it refuses
     */
    static RouterPortMapping open(UpnpGateway gateway, int localPort) throws IOException {
        var external = gateway.externalAddress();
        if (!(external instanceof Inet4Address) || !isPublic(external)) {
            throw new IOException("the router's address is not public");
        }

        gateway.addUdpMapping(localPort, localAddressToward(gateway.router()), localPort, LEASE);
        return new RouterPortMapping(gateway, new InetSocketAddress(external, localPort));
    }

    /**
     * Whether an IPv4 address is reachable from the Internet: not private, shared (carrier NAT), loopback, link-local,
     * or reserved.
     *
     * @param address an IPv4 address
     * @return whether it is public
     */
    static boolean isPublic(InetAddress address) {
        var bytes = address.getAddress();
        var first = bytes[0] & 0xFF;
        var second = bytes[1] & 0xFF;
        return !(address.isSiteLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isAnyLocalAddress() || first == 0
                || first >= FIRST_RESERVED_OCTET || first == SHARED_FIRST_OCTET && second >= SHARED_SECOND_LOW && second <= SHARED_SECOND_HIGH);
    }

    // endregion

    // region Private helpers

    /**
     * Finds the address of this machine the router sees, by connecting a socket, which sends nothing.
     *
     * @param router the router
     * @return the local source address toward it
     * @throws IOException when no route exists
     */
    private static InetAddress localAddressToward(InetAddress router) throws IOException {
        try (var probe = new DatagramSocket()) {
            probe.connect(router, PROBE_PORT);
            return probe.getLocalAddress();
        }
    }

    // endregion
}
