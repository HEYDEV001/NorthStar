package com.northstar.contacts;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * A conversation's messages as the AI's turns need them (workflow-spec.md section 11): where a message came from (step
 * 4.2: the AI's extracted fields each name the message they came from, which must be a client's message in the lead's
 * own conversation), and the recent messages a turn is sent (step 4.3b); and whether a member has written, for the score
 * dashboard (step 4.8). Runs only inside the caller's
 * transaction (none is opened here), in the current tenant, as RLS lets the caller see.
 */
public interface ContactMessages {

    /**
     * Whether the message is an inbound message from the conversation's contact, in this conversation of the current
     * tenant. False for any other message: the business's own, another conversation's, another tenant's, or none.
     */
    boolean isClientMessage(UUID conversationId, UUID messageId);

    /**
     * The conversation's latest messages stored at or after {@code since}, newest first, at most {@code limit}. Leaves
     * out a message that failed (the client never got it) and one sent for another lead than this one. No contact's name
     * or number is read. Empty for a conversation the current tenant does not have.
     *
     * @throws IllegalStateException for any caller but the system actor
     */
    List<RecentMessage> recent(UUID conversationId, UUID leadId, Instant since, int limit);

    /**
     * Who wrote last in the conversation, for the AI's timing (step 4.4c, workflow-spec.md section 11): the client's
     * latest text or button reply (an inbound {@code text} or {@code interactive} message, the kinds that start a turn)
     * and a staff member's latest message, each by when it was stored (the inbox's order), with that time. Either is
     * null when there is none. No text, name or number is read.
     *
     * @throws IllegalStateException for any caller but the system actor
     */
    Activity activity(UUID conversationId);

    /**
     * Of these conversations, each with a time, those in which a member (an admin or a staff member) sent a message stored
     * at or after that time that reached WhatsApp (status {@code sent}, {@code delivered} or {@code read}): the score
     * dashboard's contact (step 4.8, workflow-spec.md section 11). A member's reply belongs to its conversation and
     * names no lead (step 3.5b), so the caller gives each lead's conversation and creation time. As RLS lets the caller
     * see (a staff member: their assigned conversations). No text is read.
     *
     * @throws IllegalStateException for any caller but an admin or a staff member
     */
    Set<UUID> withMemberMessageSince(Map<UUID, Instant> sinceByConversation);

    /** The conversation's latest client message that starts a turn, and its latest staff message (IDs and times). */
    record Activity(UUID clientMessageId, Instant clientMessageAt, UUID staffMessageId, Instant staffMessageAt) {

        public static final Activity NONE = new Activity(null, null, null, null);

        public Activity {
            if ((clientMessageId == null) != (clientMessageAt == null)
                    || (staffMessageId == null) != (staffMessageAt == null)) {
                throw new IllegalArgumentException("A message comes with its time");
            }
        }
    }

    /**
     * A message: whether the client wrote it (else the business, its staff or its automation), when (a client's: the
     * time WhatsApp gives it; the business's: when it was stored), and its text, empty for one without any (media).
     * Text: never logged.
     */
    record RecentMessage(UUID id, boolean fromClient, Instant at, String text) {

        public RecentMessage {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(at, "at");
            Objects.requireNonNull(text, "text");
        }

        @Override
        public String toString() {
            return "ContactMessages.RecentMessage[id=" + id + ", fromClient=" + fromClient + ", text=redacted]";
        }
    }
}
