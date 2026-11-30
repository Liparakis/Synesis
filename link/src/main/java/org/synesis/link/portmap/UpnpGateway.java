package org.synesis.link.portmap;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

/**
 * The home router's UPnP Internet Gateway Device service that can forward a public port.
 *
 * <p>Everything the router says is untrusted input from the local network: description and reply sizes are bounded,
 * XML is parsed without DTDs or external entities, and the description and control URL are only used on the address
 * that answered the search.
 */
final class UpnpGateway {

    // region Constants

    /**
     * The SSDP multicast group and port.
     */
    private static final InetSocketAddress SSDP = new InetSocketAddress("239.255.255.250", 1900);

    /**
     * The SSDP search for an Internet Gateway Device.
     */
    private static final String SEARCH_REQUEST = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\n"
            + "MX: 1\r\nST: urn:schemas-upnp-org:device:InternetGatewayDevice:1\r\n\r\n";

    /**
     * Connection services that can add a port mapping, in order of preference.
     */
    private static final List<String> CONNECTION_SERVICES = List.of("urn:schemas-upnp-org:service:WANIPConnection:2", "urn:schemas-upnp-org:service:WANIPConnection:1",
            "urn:schemas-upnp-org:service:WANPPPConnection:1");

    /**
     * Largest description or SOAP reply read from the router.
     */
    private static final int MAX_REPLY_BYTES = 64 * 1024;

    /**
     * Largest search reply datagram read.
     */
    private static final int MAX_SEARCH_REPLY_BYTES = 2048;

    /**
     * Most search replies collected, so a noisy network cannot keep the search going.
     */
    private static final int MAX_LOCATIONS = 4;

    /**
     * The HTTP status of a successful request.
     */
    private static final int HTTP_OK = 200;

    /**
     * The header of a search reply that names the description URL.
     */
    private static final String LOCATION_HEADER = "location";

    /**
     * The XML parser feature that refuses any DTD, which rules out entity expansion attacks.
     */
    private static final String DISALLOW_DOCTYPE = "http://apache.org/xml/features/disallow-doctype-decl";

    // endregion

    // region Fields

    /**
     * Where SOAP actions are posted.
     */
    private final URI controlUrl;

    /**
     * The connection service type the actions belong to.
     */
    private final String serviceType;

    /**
     * The router's address, which answered the search.
     */
    private final InetAddress router;

    /**
     * The HTTP client, which never follows redirects, so the router cannot send requests elsewhere.
     */
    private final HttpClient http;

    /**
     * Bound for each request.
     */
    private final Duration timeout;

    // endregion

    // region Constructors

    /**
     * Creates a gateway for one connection service.
     *
     * @param controlUrl  the control URL
     * @param serviceType the service type
     * @param router      the router's address
     * @param timeout     bound for each request
     */
    UpnpGateway(URI controlUrl, String serviceType, InetAddress router, Duration timeout) {
        this.controlUrl = controlUrl;
        this.serviceType = serviceType;
        this.router = router;
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    // endregion

    // region Discovery

    /**
     * Searches the local network for a gateway and reads its description.
     *
     * @param timeout bound for the search and for each request
     * @return the gateway, or empty when no router answers with a usable service
     * @throws IOException when the search cannot be sent or a description cannot be read
     */
    static Optional<UpnpGateway> discover(Duration timeout) throws IOException {
        for (var located : search(timeout)) {
            var gateway = describe(located.location(), located.router(), timeout);
            if (gateway.isPresent()) {
                return gateway;
            }
        }
        return Optional.empty();
    }

    /**
     * Reads the LOCATION header of a search reply. A location on another host than the one that replied is ignored,
     * so a reply cannot send this machine to fetch an arbitrary address.
     *
     * @param reply  the reply text
     * @param sender the address the reply came from
     * @return the location, or empty when the reply has no usable one
     */
    static Optional<Located> location(String reply, InetAddress sender) {
        for (var line : reply.split("\r\n")) {
            var colon = line.indexOf(':');
            if (colon <= 0 || !line.substring(0, colon).trim().equalsIgnoreCase(LOCATION_HEADER)) {
                continue;
            }

            try {
                var uri = URI.create(line.substring(colon + 1).trim());
                if ("http".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && InetAddress.getByName(uri.getHost()).equals(sender)) {
                    return Optional.of(new Located(uri, sender));
                }
            } catch (IllegalArgumentException | IOException invalid) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    /**
     * Reads a device description and picks the most preferred connection service whose control URL is on the router.
     *
     * @param location the description URL
     * @param router   the router's address
     * @param timeout  bound for the request
     * @return the gateway, or empty when the description has no usable service
     * @throws IOException when the description cannot be read or parsed
     */
    static Optional<UpnpGateway> describe(URI location, InetAddress router, Duration timeout) throws IOException {
        var reader = new UpnpGateway(location, "", router, timeout);
        var description = parse(reader.send(HttpRequest.newBuilder(location).GET()));
        var base = location;
        var urlBase = description.getElementsByTagName("URLBase");
        if (urlBase.getLength() > 0 && !urlBase.item(0).getTextContent().isBlank()) {
            base = URI.create(urlBase.item(0).getTextContent().trim());
        }

        var services = description.getElementsByTagName("service");
        for (var wanted : CONNECTION_SERVICES) {
            for (var index = 0; index < services.getLength(); index++) {
                var service = (Element) services.item(index);
                if (!wanted.equals(text(service, "serviceType"))) {
                    continue;
                }

                var control = base.resolve(text(service, "controlURL"));
                if (control.getHost() != null && InetAddress.getByName(control.getHost()).equals(router)) {
                    return Optional.of(new UpnpGateway(control, wanted, router, timeout));
                }
            }
        }
        return Optional.empty();
    }

    // endregion

    // region Actions

    /**
     * Returns the router's address.
     *
     * @return the address that answered the search
     */
    InetAddress router() {
        return router;
    }

    /**
     * Asks for the router's public address.
     *
     * @return the public address
     * @throws IOException when the router refuses or the reply is invalid
     */
    InetAddress externalAddress() throws IOException {
        var reply = action("GetExternalIPAddress", "");
        return InetAddress.getByName(text(reply.getDocumentElement(), "NewExternalIPAddress"));
    }

    /**
     * Asks the router to forward a public UDP port to a port on this machine.
     *
     * @param externalPort   the public port
     * @param internalClient this machine's address as the router sees it
     * @param internalPort   the local port
     * @param lease          how long the router keeps the forward
     * @throws IOException when the router refuses
     */
    void addUdpMapping(int externalPort, InetAddress internalClient, int internalPort, Duration lease) throws IOException {
        action("AddPortMapping", "<NewRemoteHost></NewRemoteHost><NewExternalPort>" + externalPort + "</NewExternalPort><NewProtocol>UDP</NewProtocol><NewInternalPort>" + internalPort
                + "</NewInternalPort><NewInternalClient>" + internalClient.getHostAddress() + "</NewInternalClient><NewEnabled>1</NewEnabled><NewPortMappingDescription>Synesis Link"
                + "</NewPortMappingDescription><NewLeaseDuration>" + lease.toSeconds() + "</NewLeaseDuration>");
    }

    /**
     * Removes a forward this machine asked for.
     *
     * @param externalPort the public port
     * @throws IOException when the router refuses or does not answer
     */
    void deleteUdpMapping(int externalPort) throws IOException {
        action("DeletePortMapping", "<NewRemoteHost></NewRemoteHost><NewExternalPort>" + externalPort + "</NewExternalPort><NewProtocol>UDP</NewProtocol>");
    }

    // endregion

    // region XML

    /**
     * Parses router XML without DTDs or external entities.
     *
     * @param xml the bytes
     * @return the document
     * @throws IOException when the XML is invalid
     */
    static Document parse(byte[] xml) throws IOException {
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(DISALLOW_DOCTYPE, true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setExpandEntityReferences(false);
            factory.setNamespaceAware(false);
            return factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
        } catch (Exception malformed) {
            throw new IOException("router reply is not valid XML", malformed);
        }
    }

    /**
     * Returns the text of the first element named {@code tag} under {@code parent}, matched ignoring any prefix and
     * case.
     *
     * @param parent the element to search
     * @param tag    the local name
     * @return the trimmed text
     * @throws IOException when there is no such element
     */
    static String text(Element parent, String tag) throws IOException {
        var wanted = tag.toLowerCase(Locale.ROOT);
        var all = parent.getElementsByTagName("*");
        for (var index = 0; index < all.getLength(); index++) {
            var name = all.item(index).getNodeName();
            var local = name.substring(name.indexOf(':') + 1);
            if (local.toLowerCase(Locale.ROOT).equals(wanted)) {
                return all.item(index).getTextContent().trim();
            }
        }
        throw new IOException("router reply has no " + tag);
    }

    // endregion

    // region Private helpers

    /**
     * Sends the SSDP search and collects the locations that answer before the timeout.
     *
     * @param timeout bound for the whole search
     * @return up to {@value #MAX_LOCATIONS} locations
     * @throws IOException when the search cannot be sent
     */
    private static List<Located> search(Duration timeout) throws IOException {
        var found = new ArrayList<Located>();
        try (var socket = new DatagramSocket()) {
            socket.setSoTimeout((int) timeout.toMillis());
            var bytes = SEARCH_REQUEST.getBytes(StandardCharsets.US_ASCII);
            socket.send(new DatagramPacket(bytes, bytes.length, SSDP));
            var buffer = new byte[MAX_SEARCH_REPLY_BYTES];
            var deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline && found.size() < MAX_LOCATIONS) {
                var reply = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(reply);
                } catch (SocketTimeoutException quiet) {
                    break;
                }
                location(new String(buffer, 0, reply.getLength(), StandardCharsets.US_ASCII), reply.getAddress()).ifPresent(found::add);
            }
        }
        return found;
    }

    /**
     * Posts one SOAP action to the control URL.
     *
     * @param name      the action name
     * @param arguments the argument elements
     * @return the reply document
     * @throws IOException when the router refuses or the reply is invalid
     */
    private Document action(String name, String arguments) throws IOException {
        var body = "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:"
                + name + " xmlns:u=\"" + serviceType + "\">" + arguments + "</u:" + name + "></s:Body></s:Envelope>";
        return parse(send(HttpRequest.newBuilder(controlUrl)
                .header("Content-Type", "text/xml; charset=\"utf-8\"")
                .header("SOAPAction", "\"" + serviceType + "#" + name + "\"")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))));
    }

    /**
     * Sends a request and reads a bounded reply.
     *
     * @param request the request, without its timeout
     * @return the reply body
     * @throws IOException when the reply is oversized, not 200, or the request fails
     */
    private byte[] send(HttpRequest.Builder request) throws IOException {
        try {
            var response = http.send(request.timeout(timeout).build(), HttpResponse.BodyHandlers.ofInputStream());
            byte[] body;
            // Read at most one byte past the bound, so a hostile reply cannot make this machine buffer it whole
            try (var stream = response.body()) {
                body = stream.readNBytes(MAX_REPLY_BYTES + 1);
            }
            if (body.length > MAX_REPLY_BYTES) {
                throw new IOException("router reply is oversized");
            }

            if (response.statusCode() != HTTP_OK) {
                throw new IOException("router refused the request: HTTP " + response.statusCode() + errorCode(body));
            }

            return body;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("router request interrupted", interrupted);
        }
    }

    /**
     * Names the UPnP error code of a refused request, such as 718 for a port already in use.
     *
     * @param body the reply body
     * @return {@code " UPnP <code>"}, or empty when the body has none
     */
    private static String errorCode(byte[] body) {
        try {
            return " UPnP " + text(parse(body).getDocumentElement(), "errorCode");
        } catch (IOException | RuntimeException unreadable) {
            return "";
        }
    }

    // endregion

    /**
     * The address that answered a search and the description it pointed to.
     *
     * @param location the description URL
     * @param router   the address that answered
     */
    record Located(URI location, InetAddress router) {
    }
}
