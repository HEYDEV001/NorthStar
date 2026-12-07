package com.northstar.contacts;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Outbound WhatsApp messages (step 2.6a, data-model.md section 4): queued in a conversation, read when the send runs,
 * and marked sent or failed. Every method runs only inside the caller's transaction (none is opened here), in the
 * current tenant, and as the system actor, except a staff reply (step 2.9b), which only an admin or a staff member
 * queues, marking a message failed, which they may do too, and reading a draft (step 3.7b), which only they do; a record the caller cannot see is not found (P9).
 *
 * <p>Message text, template values and phone numbers are stored, never logged, and never put in an exception message.
 */
public interface OutboundMessages {

    /** Who an outbound message is from. A staff member's reply comes with step 2.9. */
    enum Sender {
        SYSTEM("system"),
        AI("ai");

        private final String code;

        Sender(String code) {
            this.code = code;
        }

        /** messages.sender_type */
        public String code() {
            return code;
        }
    }

    /**
     * The stored message and its recipient: the contact of the conversation it is in. stored is false when a message
     * with this ID was already there, in which case nothing was written and the recipient is that message's.
     */
    record Queued(UUID messageId, UUID recipientContactId, boolean stored) {}

    /**
     * Stores the message as queued under this ID in the conversation, unless a message with the ID is already stored,
     * so queueing the same send again stores nothing more (P1). A stored message moves the conversation's
     * {@code last_message_at} forward (step 2.9a).
     *
     * <p>A template message's text is rendered now and stored as its body (step 2.9a): the template's body with each
     * variable replaced by its value, so the inbox shows what was sent. The values must match the template's variables
     * (one value for each of {{1}} to {{n}}, or one for each name); a template Meta has not given a body and variables
     * for yet has no text, and its values are not checked against variables.
     *
     * @throws com.northstar.api.NotFoundException if the conversation, or a template message's template, is not
     *     visible in the current tenant
     * @throws IllegalArgumentException if a template message's values do not match the template's variables
     * @throws AutomationPausedException if a staff member has taken the conversation over (step 2.9c); nothing is
     *     stored. A repeat of a send queued before the take over still returns it (its send was cancelled then)
     */
    default Queued queue(UUID messageId, UUID conversationId, Sender sender, OutboundContent content) {
        return queue(messageId, conversationId, sender, content, null);
    }

    /**
     * {@link #queue(UUID, UUID, Sender, OutboundContent)} for a lead (step 3.5b): the message names the lead it was
     * queued for ({@code messages.lead_id}), so its delivery statuses are recorded on that lead. The caller passes the
     * lead whose conversation this is (the engine reads both from the lead); null for a send that belongs to no lead. A
     * repeat returns the message stored first, with its own lead.
     */
    Queued queue(UUID messageId, UUID conversationId, Sender sender, OutboundContent content, UUID leadId);

    /**
     * Whether the conversation's 24-hour window is open now (step 3.5b): {@code window_expires_at} more than
     * {@code windowMargin} away on the database's clock, the same test the send makes when it runs; a conversation with
     * no inbound message has none. A plain read, inside the caller's transaction, which holds the conversation's lock
     * when the answer must stay true until it commits (the engine's, or since step 3.8b an admin's or a staff member's
     * Retry, under their own access).
     *
     * @throws com.northstar.api.NotFoundException if the conversation is not visible in the current tenant
     */
    boolean windowOpen(UUID conversationId, Duration windowMargin);

    /**
     * A staff member's reply as queued (step 2.9b): the message, its recipient (the conversation's contact), whether it
     * was stored now (false for a repeat of the same request, P21), whether it goes to an opted-out contact under the
     * staff reply exception (audited by the caller), and whether it reopened its closed conversation.
     */
    record StaffReplyQueued(
            UUID messageId, UUID recipientContactId, boolean stored, boolean afterOptOut, boolean reopened) {}

    /**
     * Queues a reply from the caller, an admin or a staff member, under this message ID (step 2.9b). The sender is the
     * caller's own active membership, never a value the caller passes. Takes the conversation's contact's shared lock,
     * then the conversation's lock, then decides:
     *
     * <ol>
     *   <li>a message already stored under this ID is a repeat of the same request (P21): returned as it is if it is
     *       the same reply in the same conversation, refused as {@code idempotency_key_reused} (422) otherwise;
     *   <li>inside WhatsApp's 24-hour window (more than {@code windowMargin} left, on the database's clock) only free
     *       text, outside it only an approved template with values matching its variables;
     *   <li>to an opted-out contact only free text, and only inside the window the client opened by writing after
     *       their latest opt-out ({@link ContactConsent#staffReplyAllowed}, W32);
     * </ol>
     *
     * <p>then stores the message as queued, reopens a closed conversation and moves its latest activity. Nothing is
     * stored when a check fails.
     *
     * @throws com.northstar.api.NotFoundException the conversation or template is not visible to the caller (P9, P11)
     * @throws com.northstar.api.UnprocessableException {@code idempotency_key_reused}
     * @throws com.northstar.api.ConflictException {@code window_closed}, {@code window_open_use_text},
     *     {@code template_not_approved} or {@code contact_opted_out}
     * @throws com.northstar.api.BadRequestException {@code template_values_mismatch} or {@code template_values_too_large}
     */
    StaffReplyQueued queueStaffReply(
            UUID messageId, UUID conversationId, OutboundContent content, Duration windowMargin);

    /**
     * Locks an outbound message's contact (shared), then its conversation, for an admin's or a staff member's edit of it
     * (step 3.7c): the order every path that writes a message takes, so the caller may lock what comes after (a lead,
     * an action). Read under the caller's own access: false, with nothing locked, for a message they may not see (a staff
     * member's other conversations, P11), an inbound one, or another tenant's (P9).
     */
    boolean lockForStaffEdit(UUID messageId);

    /**
     * A member's new wording for a queued message (step 3.7c): new text for a text message, or new values for a template
     * message, which keeps its template and language. Message text: never logged.
     */
    sealed interface Edit {

        /** New text, as a text message holds it (1 to 4096 characters, not blank). */
        record Text(String body) implements Edit {

            public Text {
                new OutboundContent.Text(body); // its rules
            }

            @Override
            public String toString() {
                return "Edit.Text[redacted]";
            }
        }

        /** New values for the message's template. */
        record Values(TemplateParameters parameters) implements Edit {

            public Values {
                Objects.requireNonNull(parameters, "parameters");
            }
        }
    }

    /**
     * Queues, under this message ID, the caller's own edit of the queued message {@code originalId} for {@code leadId}
     * (step 3.7c, an admin's or a staff member's, inside their transaction): a new staff message from the caller's own
     * active membership in the original's conversation, naming the lead. Takes the original's contact's shared lock and
     * its conversation's lock (again, after {@link #lockForStaffEdit}), then decides, with {@code windowMargin} on the
     * database's clock:
     *
     * <ol>
     *   <li>the edit must be the original's kind: text for a text, values for a template (422 {@code edit_shape_invalid});
     *   <li>text only inside the window, and to an opted-out contact only inside the window the client opened by writing
     *       after their latest opt-out (W32's staff reply exception, step 2.9b);
     *   <li>values for the original's template and language, inside or outside the window, never to an opted-out
     *       contact, matching the template's variables (its status is read when the send runs, W34);
     * </ol>
     *
     * <p>then stores the message as queued and moves the conversation's latest activity. A paused conversation does not
     * refuse it, and a closed one is not reopened. Nothing is stored when a check fails. The answer's {@code stored} is
     * false when the message was already stored under this ID (a repeat: nothing more is stored), and
     * {@code reopened} is always false.
     *
     * @throws com.northstar.api.NotFoundException the original is not visible to the caller (P9, P11)
     * @throws com.northstar.api.UnprocessableException {@code edit_shape_invalid}
     * @throws com.northstar.api.ConflictException {@code window_closed} or {@code contact_opted_out}
     * @throws com.northstar.api.BadRequestException {@code template_values_mismatch} or {@code template_values_too_large}
     */
    StaffReplyQueued queueStaffEdit(UUID messageId, UUID originalId, Edit edit, UUID leadId, Duration windowMargin);

    /**
     * Locks a conversation's contact (shared), then the conversation, for an admin's or a staff member's Retry or Skip of
     * a step of the conversation's lead (step 3.8b), as {@link #lockForStaffEdit} does for a message. Read under the
     * caller's own access: false, with nothing locked, for a conversation they may not see (a staff member's other
     * conversations, P11) or another tenant's (P9).
     */
    boolean lockConversationForStaff(UUID conversationId);

    /**
     * {@link #queue(UUID, UUID, Sender, OutboundContent, UUID)} of an automated message (sender {@code system}) for a lead,
     * queued by an admin's or a staff member's Retry of the lead's step (step 3.8b), inside their transaction and under
     * their own access, after {@link #lockConversationForStaff} or {@link #lockForStaffEdit}. Everything else is as for
     * the system actor's: a repeat returns the first, and a paused conversation stores nothing.
     *
     * @throws com.northstar.api.NotFoundException if the conversation, or a template message's template, is not visible
     *     to the caller (P9, P11)
     * @throws IllegalArgumentException if a template message's values do not match the template's variables
     * @throws AutomationPausedException if automation is paused for the conversation; nothing is stored
     */
    Queued queueRetry(UUID messageId, UUID conversationId, OutboundContent content, UUID leadId);

    /**
     * The membership a staff message was sent from (step 3.8b: a staff edit's editor) and whether it is a template
     * message, read under the caller's own access; empty for an automated message, an inbound one, or one the caller
     * may not see. Admins and staff, and since step 3.8c the system actor (a claim asks whether a send is a member's own
     * message, which the business's paused automation does not hold).
     */
    Optional<StaffSent> staffSender(UUID messageId);

    /** Who sent a staff message, and whether it is a template message. */
    record StaffSent(UUID membershipId, boolean template) {

        public StaffSent {
            Objects.requireNonNull(membershipId, "membershipId");
        }
    }

    /**
     * Queues, under this message ID, a resend of the staff message {@code originalId} for {@code leadId} (step 3.8b: a
     * member's Retry of a failed edited send), as an admin or a staff member inside their transaction: a new staff
     * message from the original's own sender, not the caller, with the original's content (its text, or its template
     * and values), in the original's conversation, naming the lead. Takes the original's contact's shared lock and its
     * conversation's lock, then decides as {@link #queueStaffEdit} does, with {@code windowMargin} on the database's
     * clock: a text only inside the window, and to an opted-out contact only inside the window the client opened by
     * writing after their latest opt-out (W32's staff reply exception, step 2.9b); a template inside or outside the
     * window, never to an opted-out contact. A paused conversation does not refuse it. Nothing is stored when a check
     * fails; {@code stored} is false for a repeat.
     *
     * @throws com.northstar.api.NotFoundException the original is not a staff message visible to the caller (P9, P11)
     * @throws com.northstar.api.ConflictException {@code window_closed} or {@code contact_opted_out}
     */
    StaffReplyQueued queueStaffResend(UUID messageId, UUID originalId, UUID leadId, Duration windowMargin);

    /**
     * The outbound message with this ID as the sender needs it, or empty if the current tenant has none. The window is
     * open only while {@code conversations.window_expires_at} is more than {@code windowMargin} away on the database's
     * clock; a conversation with no inbound message has no window.
     */
    Optional<MessageToSend> toSend(UUID messageId, Duration windowMargin);

    /**
     * An outbound message as the list of actions waiting for review shows its send's draft (step 3.7b): its type
     * ({@code text} or {@code template}), its text (a template's as rendered), and a template's name, language and
     * values (step 3.7c). Read by an admin or a staff member under their own access (a staff member's own conversations
     * only, P11): empty for a message they may not see, an inbound one, or one of another type.
     */
    Optional<Draft> draft(UUID messageId);

    /**
     * A queued message's draft: its type, text, and a template's name, language and values (null for a text). Never
     * logged.
     */
    record Draft(
            String type, String body, String templateName, String templateLanguage, TemplateParameters parameters) {

        @Override
        public String toString() {
            return "Draft[type=" + type + "]";
        }
    }

    /**
     * The template's outbound messages still queued (step 2.8c, W34): the sends its status change applies to, in ID
     * order. Their contacts are share-locked first, in contact ID order, before anything else is read, so this takes
     * its locks in the opt-out's order (the contact, then its actions, then their messages) and waits for an opt-out in
     * progress, then sees its result: a message the opt-out failed is no longer queued. Only messages of the locked
     * contacts are returned, so one queued meanwhile for another contact is left to its send, which reads the template
     * when it runs. Call it with the template's row already locked, so two changes of one template run one after the
     * other. Locks nothing on the messages themselves.
     */
    List<UUID> lockQueuedForTemplate(UUID templateId);

    /**
     * Records that Meta accepted the message: its provider ID (set once, messages_set_once), status sent and sent_at
     * now. Only a message still queued without a provider ID changes; returns whether it did.
     */
    boolean markSent(UUID messageId, String providerMessageId);

    /**
     * Records that the message will not be sent: status failed with a fixed code. Only a message still queued without
     * a provider ID changes, so a message Meta has accepted is never marked failed; returns whether it did. Also for
     * admins and staff (step 2.9b), as a send closed in their own transaction closes its message there; RLS limits a
     * staff member to the messages of their own conversations.
     */
    boolean markFailed(UUID messageId, String errorCode);

    /**
     * What a delivery status did to the outbound message Meta knows by its provider ID (step 2.7). Every result but
     * {@link NotFound} and {@link Ignored} names the message, its conversation, its contact and the lead it was queued
     * for (step 3.5b; null when it names none), for the engine event.
     */
    sealed interface StatusUpdate {}

    /** No outbound message of the tenant has this provider ID, or not yet (Meta's webhook beat the send's commit). */
    record NotFound() implements StatusUpdate {}

    /** The status moved forward, or the message failed: from and to are messages.status values. */
    record Applied(UUID messageId, UUID conversationId, UUID contactId, UUID leadId, String from, String to)
            implements StatusUpdate {}

    /** The message already had this status (Meta's sent after the send's own, or a replay): nothing changed. */
    record Unchanged(UUID messageId, UUID conversationId, UUID contactId, UUID leadId, String status)
            implements StatusUpdate {}

    /**
     * A delivered status for a message already read (Meta may send read first, or without delivered): the status stays
     * read, and delivered_at was filled if it was empty (filled says whether it was).
     */
    record LateDelivered(UUID messageId, UUID conversationId, UUID contactId, UUID leadId, boolean filled)
            implements StatusUpdate {}

    /**
     * The status would move the message backward (sent after delivered), or is a failure after delivered or read, or
     * anything after failed: nothing changed.
     */
    record Ignored(UUID messageId, String from, String to) implements StatusUpdate {}

    /**
     * Applies a delivery status to the outbound message with this provider ID, which it locks until the transaction
     * ends (and nothing else: not its conversation or contact). Status only moves forward, queued &lt; sent &lt;
     * delivered &lt; read; failed replaces queued or sent only, and nothing leaves failed (the database's
     * messages_status_forward refuses anything else). {@code at} is Meta's timestamp: it fills delivered_at or read_at,
     * each set once. {@code errorCode} is the fixed code of a failed status, and only of one.
     */
    StatusUpdate recordStatus(String providerMessageId, DeliveryStatus status, Instant at, String errorCode);
}
