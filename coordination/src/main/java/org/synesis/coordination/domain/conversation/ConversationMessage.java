package org.synesis.coordination.domain.conversation;

import static org.synesis.coordination.domain.identity.WireFormat.readUuid;
import static org.synesis.coordination.domain.identity.WireFormat.writeUuid;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

import org.synesis.coordination.domain.identity.WireFormat;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.exception.CoordinationArgumentException;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.exception.CoordinationNullException;

/**
 * One message of a conversation between lanes (ADR-0093).
 *
 * <p>A message is text. No projection of lane state reads it, and nothing a lane may do follows
 * from it. A conversation is its set of members, so a different set is a different conversation
 * and there is nothing to join or to leave. Members are authority lineages and not sessions: an
 * agent that continues a lane has that lane's conversations.</p>
 *
 * @param id                message identifier
 * @param senderLineageId   lineage of the lane that sent it
 * @param members           lineages of the member lanes, the sender among them, in canonical order
 * @param text              what was said
 * @param sequence          position of the message in the project log
 * @param sentAtEpochMillis when it was recorded
 */
public record ConversationMessage(UUID id, UUID senderLineageId, List<UUID> members, String text, long sequence, long sentAtEpochMillis) {

    // region Constants

    /**
     * Most lanes one conversation can hold. A structural bound of the payload, not a policy.
     */
    public static final int MAX_MEMBERS = 16;

    /**
     * Fewest lanes a conversation holds: the sender and one more.
     */
    private static final int MIN_MEMBERS = 2;

    /**
     * Magic number of a sent message, {@code SCM1}.
     */
    private static final int MAGIC_SENT = 0x53434d31;

    /**
     * Magic number of a delivery mark, {@code SCM2}.
     */
    private static final int MAGIC_DELIVERED = 0x53434d32;

    /**
     * Longest message text, in UTF-8 bytes.
     */
    private static final int MAX_TEXT_BYTES = 8 * 1024;

    /**
     * Rule for the message text, checked on both sides.
     */
    private static final WireFormat TEXT = WireFormat.bounded(MAX_TEXT_BYTES, false, "conversation message bound", "truncated conversation message").checkingWrites(MAX_TEXT_BYTES,
            "conversation message bound");

    /**
     * Prefix of the name a conversation's identifier is derived from.
     */
    private static final String CONVERSATION_NAMESPACE = "synesis-conversation:";

    // region Constructors

    /**
     * Validates the message and puts its members in canonical order.
     */
    public ConversationMessage {
        CoordinationNullException.requireNonNull(id, "id");
        CoordinationNullException.requireNonNull(senderLineageId, "senderLineageId");
        CoordinationNullException.requireNonNull(text, "text");
        members = List.copyOf(new TreeSet<>(CoordinationNullException.requireNonNull(members, "members")));
        if (members.size() < MIN_MEMBERS || members.size() > MAX_MEMBERS || !members.contains(senderLineageId)) {
            throw new CoordinationArgumentException("a conversation has two to " + MAX_MEMBERS + " member lanes and its sender is one of them");
        }

        if (text.isBlank()) {
            throw new CoordinationArgumentException("conversation message text is required");
        }
    }

    // region Public methods

    /**
     * Names the conversation of a set of member lanes. The same set always names the same
     * conversation, so sending to a set of members opens it or continues it without a lookup.
     *
     * @param members lineages of the member lanes, in any order
     * @return the conversation identifier
     */
    public static UUID conversationOf(Collection<UUID> members) {
        var canonical = new TreeSet<>(members).stream().map(UUID::toString).collect(Collectors.joining(","));
        return UUID.nameUUIDFromBytes((CONVERSATION_NAMESPACE + canonical).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Groups messages into their conversations, in the order each conversation began.
     *
     * @param messages messages, oldest first
     * @return each conversation's messages, oldest first, by conversation identifier
     */
    public static Map<UUID, List<ConversationMessage>> byConversation(Collection<ConversationMessage> messages) {
        var grouped = new LinkedHashMap<UUID, List<ConversationMessage>>();
        for (var message : messages) {
            grouped.computeIfAbsent(message.conversationId(), id -> new ArrayList<>()).add(message);
        }
        return grouped;
    }

    /**
     * Returns the conversation this message belongs to.
     *
     * @return the identifier its members name
     */
    public UUID conversationId() {
        return conversationOf(members);
    }

    /**
     * Tells whether a lane is sent this message: it is a member and did not write it.
     *
     * @param lineageId lineage of the lane
     * @return true when the message is addressed to that lane
     */
    public boolean addressedTo(UUID lineageId) {
        return members.contains(lineageId) && !senderLineageId.equals(lineageId);
    }

    /**
     * Encodes the sending of a message.
     *
     * @param id              message identifier
     * @param senderLineageId lineage of the sending lane
     * @param members         lineages of the member lanes, the sender among them
     * @param text            what is said
     * @return canonical event payload
     */
    public static byte[] encodeSent(UUID id, UUID senderLineageId, Collection<UUID> members, String text) {
        // Built once here so that a payload nobody could replay is refused before it is signed
        var message = new ConversationMessage(id, senderLineageId, List.copyOf(members), text, 0, 0);
        return WireFormat.encode(MAGIC_SENT, out -> {
            writeUuid(out, message.id());
            writeUuid(out, message.senderLineageId());
            out.writeInt(message.members().size());
            for (var member : message.members()) {
                writeUuid(out, member);
            }
            TEXT.writeText(out, message.text());
        });
    }

    /**
     * Encodes that a lane has been handed every message addressed to it up to a log position.
     *
     * @param lineageId lineage of the lane
     * @param through   log position of the newest message handed over
     * @return canonical event payload
     */
    public static byte[] encodeDelivered(UUID lineageId, long through) {
        return WireFormat.encode(MAGIC_DELIVERED, out -> {
            writeUuid(out, lineageId);
            out.writeLong(through);
        });
    }

    // region Package methods

    /**
     * Decodes a sent message whose position is a local revision (ADR-0098 step 4).
     *
     * @param event    the {@code CONVERSATION_MESSAGE_SENT} event
     * @param revision the event's local revision, which becomes the message's sequence
     * @return the message
     * @throws IOException when the payload is malformed
     */
    static ConversationMessage decodeSent(PredictionEvent event, long revision) throws IOException {
        try {
            var in = open(event.payload(), MAGIC_SENT);
            var id = readUuid(in);
            var sender = readUuid(in);
            var count = in.readInt();
            if (count < MIN_MEMBERS || count > MAX_MEMBERS) {
                throw new CoordinationException("conversation member count");
            }

            var members = new ArrayList<UUID>(count);
            for (var index = 0; index < count; index++) {
                members.add(readUuid(in));
            }
            var message = new ConversationMessage(id, sender, members, TEXT.readText(in), revision, event.createdAtEpochMillis());
            requireEnd(in);
            return message;
        } catch (RuntimeException | EOFException failure) {
            throw new CoordinationException("malformed conversation message", failure);
        }
    }

    /**
     * Decodes a payload written by {@link #encodeDelivered}.
     *
     * @param encoded the payload
     * @return the delivery mark
     * @throws IOException when the payload is malformed
     */
    static Delivered decodeDelivered(byte[] encoded) throws IOException {
        try {
            var in = open(encoded, MAGIC_DELIVERED);
            var delivered = new Delivered(readUuid(in), in.readLong());
            requireEnd(in);
            return delivered;
        } catch (RuntimeException | EOFException failure) {
            throw new CoordinationException("malformed conversation delivery", failure);
        }
    }

    // region Private helpers

    /**
     * Opens a payload and checks its magic number.
     *
     * @param encoded the payload
     * @param magic   the magic number it must start with
     * @return a stream positioned after the magic number
     * @throws IOException when the payload starts with another magic number or is too short
     */
    private static DataInputStream open(byte[] encoded, int magic) throws IOException {
        var in = new DataInputStream(new ByteArrayInputStream(encoded));
        if (in.readInt() != magic) {
            throw new CoordinationException("conversation event format");
        }

        return in;
    }

    /**
     * Refuses bytes after the last field.
     *
     * @param in the payload stream
     * @throws IOException when bytes remain
     */
    private static void requireEnd(DataInputStream in) throws IOException {
        if (in.available() != 0) {
            throw new CoordinationException("trailing conversation event bytes");
        }
    }

    // region Nested types

    /**
     * How far a lane has been handed its messages.
     *
     * @param lineageId lineage of the lane
     * @param through   log position of the newest message handed over
     */
    record Delivered(UUID lineageId, long through) {
    }
}
