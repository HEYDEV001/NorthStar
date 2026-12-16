package com.northstar.integrations;

import com.northstar.contacts.OutboundContent;
import com.northstar.contacts.OutboundMessages;
import com.northstar.contacts.TemplateParameters;
import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.ActionMode;
import com.northstar.workflow.ActionView;
import com.northstar.workflow.NewAction;
import java.util.Collection;
import java.util.Objects;
import java.util.UUID;

/**
 * Queues WhatsApp messages to a contact (step 2.6a, integration-specs.md section 2): the only way any module sends one.
 * Each call stores the message as queued and creates one {@value #SEND_TYPE} action in one transaction (the caller's,
 * if it has one): its recipient is the conversation's contact, so an opt-out refuses it (W32), and its payload is the
 * message ID only, never the text. The worker sends it later and checks the 24-hour window then, not now (W33).
 *
 * <p>Runs in the caller's tenant scope: {@link #queueForLead}, {@link #queueText} and {@link #queueTemplate} as the
 * system actor, and refused with {@link com.northstar.contacts.AutomationPausedException} for a conversation whose
 * automation is paused (step 2.9c); {@link #queueStaffReply}, {@link #queueEditForLead}, {@link #queueRetryForLead} and
 * {@link #queueResendForLead} as an admin or staff member (steps 2.9b, 3.7c and 3.8b). Every send for a
 * lead goes through {@link #queueForLead} (step 3.5b: the engine's, through workflow's ClientMessages port, and the
 * AI's from Phase 4), so its message names the lead; {@link #queueText} and {@link #queueTemplate} queue a send that
 * names none (the Phase 2 gate's tool). The idempotency key names the send:
 * queueing again with the same key stores no second message and creates no second action, and returns the first (P1,
 * P21). Another tenant's conversation or template is not found (P9).
 */
public interface WhatsAppMessages {

    /** The action type that sends a queued WhatsApp message. */
    String SEND_TYPE = "whatsapp.send";

    /** The queued message and its send action; created is false when the key had been queued before. */
    record Queued(UUID messageId, ActionView action, boolean created) {}

    /**
     * A send for a lead (step 3.5b): the lead, the action's own idempotency key (a step's is
     * {@code step:<stage entry>:<step index>:<action name>}, workflow-spec.md section 10; at most 200 characters), its
     * mode and who may approve it (step 3.7a; none: it does not wait for review), the stage entry and step that send it
     * (null for a send no step makes), the timer, and who the message is from (step 4.4b: the system, or the AI, whose
     * messages never wait for review). An edit and its resend are always a staff member's, whatever the sender here.
     */
    record ForLead(
            UUID leadId,
            String idempotencyKey,
            ActionMode mode,
            ActionApproval approval,
            UUID stageEntryId,
            NewAction.Step step,
            UUID timerId,
            OutboundMessages.Sender sender) {

        /** The system's send. */
        public ForLead(
                UUID leadId,
                String idempotencyKey,
                ActionMode mode,
                ActionApproval approval,
                UUID stageEntryId,
                NewAction.Step step,
                UUID timerId) {
            this(leadId, idempotencyKey, mode, approval, stageEntryId, step, timerId, OutboundMessages.Sender.SYSTEM);
        }

        /** A send no timer queued. */
        public ForLead(
                UUID leadId,
                String idempotencyKey,
                ActionMode mode,
                ActionApproval approval,
                UUID stageEntryId,
                NewAction.Step step) {
            this(leadId, idempotencyKey, mode, approval, stageEntryId, step, null);
        }

        public ForLead {
            Objects.requireNonNull(leadId, "leadId");
            Objects.requireNonNull(idempotencyKey, "idempotencyKey");
            Objects.requireNonNull(mode, "mode");
            Objects.requireNonNull(sender, "sender");
            if (approval == null) approval = ActionApproval.NONE;
            if (sender == OutboundMessages.Sender.AI && approval.needsReview()) {
                throw new IllegalArgumentException("The AI's messages never wait for approval");
            }
            if (idempotencyKey.isBlank() || idempotencyKey.length() > 200) {
                throw new IllegalArgumentException("An action's idempotency key is 1 to 200 characters");
            }
        }
    }

    /**
     * Queues a send for a lead in the lead's own conversation (step 3.5b), as the system actor: the message names the
     * lead ({@code messages.lead_id}), so its delivery statuses are recorded on the lead, and the send action carries
     * the lead, the key, mode, approval, stage entry, step and timer (step 3.6b) given. The message ID derives from the tenant and the key,
     * so queueing the same key again stores and creates nothing more and returns the first (P1). The message is from the
     * send's own sender, the system or the AI (step 4.4b). The window and the
     * template's status are read when the send runs (W33, W34).
     *
     * @throws com.northstar.contacts.AutomationPausedException if automation is paused for the conversation
     */
    Queued queueForLead(UUID conversationId, OutboundContent content, ForLead lead);

    /** The longest Idempotency-Key a staff reply takes. */
    int MAX_STAFF_KEY_LENGTH = 100;

    /**
     * A reply from the caller, an admin or a staff member (step 2.9b, build-document.md section 3): free text inside
     * the 24-hour window, an approved template with its values outside it, and to an opted-out contact only free text
     * inside the window the client opened by writing again after opting out (W32), audited as
     * {@code message.sent_after_opt_out}. The sender is the caller's own membership. A closed conversation is reopened.
     *
     * <p>The key is the request's Idempotency-Key, scoped to the caller's membership, so the same request sent twice
     * (a double click, two tabs, a retry) queues one message and one send (P21); the same key with another reply is
     * refused as {@code idempotency_key_reused}. The send checks the window again when it runs (W33).
     *
     * @param idempotencyKey 1 to {@value #MAX_STAFF_KEY_LENGTH} characters
     * @see com.northstar.contacts.OutboundMessages#queueStaffReply for the refusals
     */
    Queued queueStaffReply(UUID conversationId, OutboundContent content, String idempotencyKey);

    /**
     * The caller's edit of a lead's send waiting for review (step 3.7c, workflow-spec.md section 9), an admin's or a
     * staff member's, inside their transaction: a new staff message from the caller's own membership in the original
     * message's conversation, naming the lead, and its send action, with the lead, key, mode, approval, stage entry and
     * step (naming the send it replaces) given. The message ID derives from the tenant and the key, as for
     * {@link #queueForLead}. A paused conversation does not refuse it; a text to an opted-out contact under W32's staff
     * reply exception is audited as {@code message.sent_after_opt_out}.
     *
     * @see com.northstar.contacts.OutboundMessages#queueStaffEdit for the refusals
     */
    Queued queueEditForLead(UUID originalMessageId, OutboundMessages.Edit edit, ForLead lead);

    /**
     * {@link #queueForLead} queued by an admin's or a staff member's Retry of the lead's step (step 3.8b,
     * workflow-spec.md section 10), inside their transaction and under their own access: the same automated message
     * (sender {@code system}) naming the lead and its send action, with the same message ID for the key, after the
     * caller has locked the conversation. A conversation the caller may not see is not found (P9, P11).
     *
     * @throws IllegalArgumentException for a send from the AI, which no step makes
     * @throws com.northstar.contacts.AutomationPausedException if automation is paused for the conversation
     */
    Queued queueRetryForLead(UUID conversationId, OutboundContent content, ForLead lead);

    /**
     * A member's Retry of a failed or cancelled edited send (step 3.8b, workflow-spec.md section 10), an admin's or a
     * staff member's, inside their transaction: the edit resent as a new staff message from the member who edited it
     * (not the caller), with its content, in its conversation, naming the lead, and its send action, with the lead,
     * key, mode, approval, stage entry and step (naming the send it replaces) given. The message ID derives from the
     * tenant and the key, as for {@link #queueForLead}. A paused conversation does not refuse it; a text to an
     * opted-out contact under W32's staff reply exception is audited as {@code message.sent_after_opt_out}.
     *
     * @see com.northstar.contacts.OutboundMessages#queueStaffResend for the refusals
     */
    Queued queueResendForLead(UUID originalMessageId, ForLead lead);

    /**
     * Cancels the sends of these messages that have not run yet (pending, waiting for review, or paused), each with
     * this reason, and fails their messages with it through the send's closing hook (step 2.9c: taking a conversation
     * over cancels its queued automated sends). A send already being attempted is left to finish. Runs inside the
     * caller's transaction, as the system, an admin or a staff member, after the caller has locked the messages'
     * conversation; returns how many sends it cancelled.
     */
    int cancelQueuedSends(Collection<UUID> messageIds, String reason);

    /**
     * Free text, 1 to 4,096 characters. It is sent only if the window is open when the send runs; otherwise the send
     * fails as {@code window_closed_no_template} (it never turns into a template message).
     */
    Queued queueText(UUID conversationId, String text, OutboundMessages.Sender sender, String idempotencyKey);

    /**
     * One of the business's templates with its values, sent inside or outside the window, if the template is approved
     * when the send runs (W34). Otherwise its status decides (step 2.8c): paused blocks the send until the template is
     * approved again, and any other status fails it with its own code ({@code template_rejected},
     * {@code template_not_approved} and so on).
     */
    Queued queueTemplate(
            UUID conversationId,
            UUID templateId,
            TemplateParameters parameters,
            OutboundMessages.Sender sender,
            String idempotencyKey);
}
