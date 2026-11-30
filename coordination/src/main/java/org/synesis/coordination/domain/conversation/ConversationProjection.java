package org.synesis.coordination.domain.conversation;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.synesis.coordination.domain.prediction.ApplyMode;
import org.synesis.coordination.domain.prediction.PredictionEvent;
import org.synesis.coordination.exception.CoordinationException;
import org.synesis.coordination.exception.CoordinationNullException;

/**
 * Deterministic replay projection of what lanes said to each other (ADR-0093).
 *
 * <p>It is read to show messages and for nothing else. No projection of lane state, no gate and
 * no next action reads it, which is what keeps a message from binding anyone. Who may send, and
 * how much, is decided by the service that appends: those are rules about open lanes and about
 * bounds that are meant to change, and neither can be a condition of replaying an old log.</p>
 */
public final class ConversationProjection {

    // region Fields

    /**
     * Every message, oldest first.
     */
    private final List<ConversationMessage> messages = new ArrayList<>();

    /**
     * The identifiers of {@link #messages}, so a repeated message is found without a scan.
     */
    private final Set<UUID> messageIds = new HashSet<>();

    /**
     * How far each lane has been handed its messages, by lineage.
     */
    private final Map<UUID, Long> delivered = new HashMap<>();

    /**
     * How this projection judges the events applied to it.
     */
    private final ApplyMode mode;

    // region Constructors

    /**
     * Creates an empty replay projection.
     */
    public ConversationProjection() {
        mode = ApplyMode.REPLAY;
    }

    /**
     * Copies a projection to judge one event on.
     *
     * @param source the projection to copy
     * @param mode   how the copy judges events
     */
    private ConversationProjection(ConversationProjection source, ApplyMode mode) {
        messages.addAll(source.messages);
        messageIds.addAll(source.messageIds);
        delivered.putAll(source.delivered);
        this.mode = mode;
    }

    // region Public methods

    /**
     * Applies a conversation event.
     *
     * @param event signed event
     * @throws IOException if the event is malformed
     */
    public synchronized void apply(PredictionEvent event) throws IOException {
        apply(event, event.sequence());
    }

    /**
     * Applies an event at a local revision, its position in this computer's applied order (ADR-0098 step 4). The
     * revision, not the entry's sequence in its own log, is what the fences of this projection compare with.
     *
     * @param event    event to apply
     * @param revision the event's local revision
     * @throws IOException when the event is malformed or refused
     */
    public synchronized void apply(PredictionEvent event, long revision) throws IOException {
        CoordinationNullException.requireNonNull(event, "event");
        switch (event.type()) {
            case CONVERSATION_MESSAGE_SENT -> send(ConversationMessage.decodeSent(event, revision));
            case CONVERSATION_MESSAGES_DELIVERED -> deliver(ConversationMessage.decodeDelivered(event.payload()), revision);
            default -> {
            }
        }
    }

    /**
     * Validates a conversation event without mutating this projection.
     *
     * @param event signed event
     * @throws IOException if the event is malformed
     */
    public synchronized void validate(PredictionEvent event) throws IOException {
        validate(event, ApplyMode.CHECK);
    }

    /**
     * Applies an event to a copy of this projection, judged as {@code mode} says.
     *
     * @param event signed event
     * @param mode  how the event is judged
     * @throws IOException if the event is malformed
     */
    public synchronized void validate(PredictionEvent event, ApplyMode mode) throws IOException {
        validate(event, mode, event.sequence());
    }

    /**
     * Applies an event at a local revision to a copy of this projection, judged as {@code mode} says.
     *
     * @param event    signed event
     * @param mode     how the event is judged
     * @param revision the local revision the event takes
     * @throws IOException if the event is malformed
     */
    public synchronized void validate(PredictionEvent event, ApplyMode mode, long revision) throws IOException {
        new ConversationProjection(this, mode).apply(event, revision);
    }

    /**
     * Returns every message of every conversation, oldest first. This is the operator's view.
     *
     * @return immutable message snapshot
     */
    public synchronized List<ConversationMessage> messages() {
        return List.copyOf(messages);
    }

    /**
     * Returns the messages of the conversations a lane is a member of, oldest first.
     *
     * @param lineageId lineage of the lane
     * @return what was said in its conversations, its own messages included
     */
    public synchronized List<ConversationMessage> of(UUID lineageId) {
        return messages.stream().filter(message -> message.members().contains(lineageId)).toList();
    }

    /**
     * Returns the messages addressed to a lane that it has not been handed, oldest first.
     *
     * @param lineageId lineage of the lane
     * @return its unread messages
     */
    public synchronized List<ConversationMessage> unread(UUID lineageId) {
        var through = delivered.getOrDefault(lineageId, 0L);
        return messages.stream().filter(message -> message.sequence() > through && message.addressedTo(lineageId)).toList();
    }

    /**
     * Counts the messages a lane has sent.
     *
     * @param lineageId lineage of the lane
     * @return how many messages carry it as their sender
     */
    public synchronized long sentBy(UUID lineageId) {
        return messages.stream().filter(message -> message.senderLineageId().equals(lineageId)).count();
    }

    /**
     * Returns the members of a conversation.
     *
     * @param conversationId conversation identifier
     * @return its member lineages, or an empty list when nothing was ever said in it
     */
    public synchronized List<UUID> members(UUID conversationId) {
        return messages.stream().filter(message -> message.conversationId().equals(conversationId)).findFirst().map(ConversationMessage::members).orElse(List.of());
    }

    // region Applying events

    /**
     * Records a sent message.
     *
     * @param sent the message
     * @throws IOException when a message with its identifier exists
     */
    private void send(ConversationMessage sent) throws IOException {
        if (!messageIds.add(sent.id())) {
            throw new CoordinationException("CONVERSATION_MESSAGE_EXISTS");
        }

        messages.add(sent);
    }

    /**
     * Records a delivery mark. A mark can only cover what is already in the log, and never moves back. The mark
     * counts in its writer's local order, so the bound is the writer's to judge; a mark from another computer is
     * about that computer's own lanes and is read only for them (ADR-0098 step 4, designer item 13).
     *
     * @param mark     the mark
     * @param sequence the mark's own local revision
     * @throws IOException when this computer's own mark is negative or reaches past the log
     */
    private void deliver(ConversationMessage.Delivered mark, long sequence) throws IOException {
        if (mode.checking() && (mark.through() < 0 || mark.through() >= sequence)) {
            throw new CoordinationException("CONVERSATION_DELIVERY_AHEAD_OF_LOG");
        }

        delivered.merge(mark.lineageId(), mark.through(), Math::max);
    }
}
