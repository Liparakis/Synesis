package org.synesis.link.candidate;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;

/**
 * Minimal bounded RFC 8489 STUN Binding codec for server-reflexive discovery.
 *
 * <p>This codec handles Binding requests and success responses only. It does not implement credentials, TURN
 * allocation, relay behavior, or arbitrary STUN extensions. The surrounding provider supplies transport deadlines and
 * cancellation. An XOR-MAPPED-ADDRESS attribute wins over a legacy MAPPED-ADDRESS one wherever it appears.
 */
public final class StunBindingMessage {

    // region Constants

    /**
     * STUN magic cookie.
     */
    public static final int MAGIC_COOKIE = 0x2112A442;

    /**
     * STUN transaction identifier size.
     */
    public static final int TRANSACTION_ID_BYTES = 12;

    /**
     * Maximum response bytes inspected by this bounded codec.
     */
    static final int MAX_RESPONSE_BYTES = 2_048;

    /**
     * Size of the STUN message header.
     */
    private static final int HEADER_BYTES = 20;

    /**
     * Size of an attribute's type and length header, and of the fixed part of an address attribute.
     */
    private static final int ATTRIBUTE_HEADER_BYTES = 4;

    /**
     * Message type of a Binding request.
     */
    private static final int BINDING_REQUEST = 0x0001;

    /**
     * Message type of a Binding success response.
     */
    private static final int BINDING_SUCCESS = 0x0101;

    /**
     * Attribute type of XOR-MAPPED-ADDRESS.
     */
    private static final int XOR_MAPPED_ADDRESS = 0x0020;

    /**
     * Attribute type of the legacy MAPPED-ADDRESS.
     */
    private static final int MAPPED_ADDRESS = 0x0001;

    /**
     * Address family code of IPv4.
     */
    private static final int FAMILY_IPV4 = 0x01;

    /**
     * Address family code of IPv6.
     */
    private static final int FAMILY_IPV6 = 0x02;

    /**
     * Length of an IPv4 address.
     */
    private static final int IPV4_BYTES = 4;

    /**
     * Length of an IPv6 address, and of the XOR mask (cookie followed by transaction ID).
     */
    private static final int IPV6_BYTES = 16;

    /**
     * Mask of an unsigned 16-bit field.
     */
    private static final int UNSIGNED_SHORT = 0xffff;

    /**
     * Attributes are padded to a multiple of four bytes; this masks the remainder.
     */
    private static final int ALIGNMENT_MASK = 3;

    /**
     * Shift that takes the most significant 16 bits of the cookie, which mask the port.
     */
    private static final int PORT_MASK_SHIFT = 16;

    // endregion

    // region Constructors

    /**
     * Not instantiable: the class holds static operations.
     */
    private StunBindingMessage() {
    }

    // endregion

    // region Public methods

    /**
     * Creates a canonical unauthenticated STUN Binding request.
     *
     * @param transactionId fresh 12-byte transaction ID
     * @return 20-byte Binding request
     * @throws IllegalArgumentException when the transaction ID is not 12 bytes
     */
    public static byte[] bindingRequest(byte[] transactionId) {
        requireTransactionId(transactionId);
        return ByteBuffer.allocate(HEADER_BYTES).putShort((short) BINDING_REQUEST).putShort((short) 0).putInt(MAGIC_COOKIE).put(transactionId).array();
    }

    // endregion

    // region Package-private

    /**
     * Extracts an XOR-MAPPED-ADDRESS or legacy MAPPED-ADDRESS from a success response.
     *
     * @param response      complete bounded STUN response
     * @param transactionId request transaction ID
     * @return mapped public endpoint
     * @throws IOException if the response is malformed, mismatched, or has no address
     */
    static InetSocketAddress xorMappedAddress(byte[] response, byte[] transactionId) throws IOException {
        Objects.requireNonNull(response, "response");
        requireTransactionId(transactionId);
        if (response.length < HEADER_BYTES || response.length > MAX_RESPONSE_BYTES) {
            throw new IOException("STUN response exceeds supported bound");
        }

        var input = ByteBuffer.wrap(response);
        var messageType = input.getShort() & UNSIGNED_SHORT;
        var messageLength = input.getShort() & UNSIGNED_SHORT;
        if (messageType != BINDING_SUCCESS) {
            throw new IOException("not a STUN Binding success response");
        }

        if (messageLength > response.length - HEADER_BYTES || (messageLength & ALIGNMENT_MASK) != 0 || input.getInt() != MAGIC_COOKIE) {
            throw new IOException("invalid STUN response header");
        }

        var actualTransactionId = new byte[TRANSACTION_ID_BYTES];
        input.get(actualTransactionId);
        if (!Arrays.equals(actualTransactionId, transactionId)) {
            throw new IOException("STUN transaction mismatch");
        }

        var end = HEADER_BYTES + messageLength;
        InetSocketAddress mapped = null;
        while (input.position() < end) {
            if (end - input.position() < ATTRIBUTE_HEADER_BYTES) {
                throw new IOException("truncated STUN attribute");
            }

            var type = input.getShort() & UNSIGNED_SHORT;
            var length = input.getShort() & UNSIGNED_SHORT;
            if (length > end - input.position()) {
                throw new IOException("STUN attribute exceeds message");
            }

            var value = new byte[length];
            input.get(value);
            var padding = ((length + ALIGNMENT_MASK) & ~ALIGNMENT_MASK) - length;
            if (padding > end - input.position()) {
                throw new IOException("truncated STUN attribute padding");
            }

            input.position(input.position() + padding);
            if (type == XOR_MAPPED_ADDRESS || type == MAPPED_ADDRESS && mapped == null) {
                mapped = decodeAddress(value, type == XOR_MAPPED_ADDRESS, transactionId);
            }
        }
        if (input.position() != end || mapped == null) {
            throw new IOException("STUN response has no mapped address");
        }

        return mapped;
    }

    // endregion

    // region Private helpers

    /**
     * Decodes the value of an address attribute.
     *
     * @param value         attribute value
     * @param xor           whether the port and address are XOR-masked
     * @param transactionId transaction ID, part of the IPv6 mask
     * @return the endpoint
     * @throws IOException when the family or length is invalid
     */
    private static InetSocketAddress decodeAddress(byte[] value, boolean xor, byte[] transactionId) throws IOException {
        if (value.length < ATTRIBUTE_HEADER_BYTES || value[0] != 0) {
            throw new IOException("invalid STUN address attribute");
        }

        var addressLength = switch (value[1] & 0xff) {
            case FAMILY_IPV4 -> IPV4_BYTES;
            case FAMILY_IPV6 -> IPV6_BYTES;
            default -> 0;
        };
        if (addressLength == 0 || value.length != addressLength + ATTRIBUTE_HEADER_BYTES) {
            throw new IOException("invalid STUN address family");
        }

        var port = ((value[2] & 0xff) << Byte.SIZE) | (value[3] & 0xff);
        var address = Arrays.copyOfRange(value, ATTRIBUTE_HEADER_BYTES, value.length);
        if (xor) {
            port ^= MAGIC_COOKIE >>> PORT_MASK_SHIFT;
            var mask = ByteBuffer.allocate(IPV6_BYTES).putInt(MAGIC_COOKIE).put(transactionId).array();
            for (var index = 0; index < address.length; index++) {
                address[index] ^= mask[index];
            }
        }
        try {
            return new InetSocketAddress(InetAddress.getByAddress(address), port);
        } catch (UnknownHostException exception) {
            throw new IOException("invalid STUN address", exception);
        }
    }

    /**
     * Checks a transaction ID.
     *
     * @param transactionId the ID
     * @throws IllegalArgumentException when it is not 12 bytes
     */
    private static void requireTransactionId(byte[] transactionId) {
        Objects.requireNonNull(transactionId, "transaction ID");
        if (transactionId.length != TRANSACTION_ID_BYTES) {
            throw new IllegalArgumentException("transaction ID must be 12 bytes");
        }
    }

    // endregion
}
