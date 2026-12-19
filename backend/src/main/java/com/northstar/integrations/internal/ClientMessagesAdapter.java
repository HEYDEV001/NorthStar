package com.northstar.integrations.internal;

import com.northstar.contacts.ConversationControl;
import com.northstar.contacts.OutboundContent;
import com.northstar.contacts.OutboundMessages;
import com.northstar.contacts.TemplateNames;
import com.northstar.contacts.TemplateParameters;
import com.northstar.integrations.WhatsAppMessages;
import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.ClientMessages;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The engine's {@link ClientMessages} port (step 3.5b, workflow-spec.md section 5; integration-specs.md section 2,
 * Sends for a lead): a step's message queued through {@link WhatsAppMessages#queueForLead}, inside the engine's
 * transaction, which already holds the contact's shared lock and the conversation's lock. It lives here because
 * integrations is the module above workflow and contacts (ModuleDependencyTests).
 *
 * <p>Every check that could refuse runs before anything is written, and answers rather than throws: queueing itself
 * never fails on the business's message or a paused conversation, which would roll back the engine's transaction.
 *
 * <p>An edit (step 3.7c) runs as the member editing, in their decision's transaction: the message's contact and
 * conversation locked first, then a staff message through {@link WhatsAppMessages#queueEditForLead}, whose refusals
 * throw.
 *
 * <p>A Retry (step 3.8b) runs as the member retrying, in their own transaction, after they locked the conversation: the
 * step's message by the window as above, queued through {@link WhatsAppMessages#queueRetryForLead}; or, for a send
 * that was an edit, the edit resent from its editor through {@link WhatsAppMessages#queueResendForLead}.
 */
@Component
class ClientMessagesAdapter implements ClientMessages {

    private final ConversationControl conversations;
    private final OutboundMessages outbound;
    private final TemplateNames templates;
    private final WhatsAppMessages messages;

    ClientMessagesAdapter(
            ConversationControl conversations,
            OutboundMessages outbound,
            TemplateNames templates,
            WhatsAppMessages messages) {
        this.conversations = conversations;
        this.outbound = outbound;
        this.templates = templates;
        this.messages = messages;
    }

    @Override
    public Result queue(Send send, Message message, Choice choice) {
        Objects.requireNonNull(send, "send");
        Objects.requireNonNull(message, "message");
        Objects.requireNonNull(choice, "choice");
        if (choice == Choice.TEMPLATE && message.template() == null) {
            throw new IllegalArgumentException("A message without a template cannot send one");
        }
        if (choice == Choice.TEXT_IN_WINDOW && message.text() == null) {
            throw new IllegalArgumentException("A message without text cannot send it");
        }
        // The engine already holds the conversation's lock, so this holds until it commits.
        if (conversations.automationPaused(send.conversationId())) return new Refused(AUTOMATION_PAUSED);
        // Text only, inside the window (step 4.7): read with the sender's margin, as the send reads it when it runs.
        if (choice == Choice.TEXT_IN_WINDOW
                && !outbound.windowOpen(send.conversationId(), WhatsAppSendHandler.WINDOW_SAFETY_MARGIN)) {
            return new Refused(WINDOW_CLOSED);
        }
        return queueMessage(send, message, choice, false);
    }

    @Override
    public Result retry(Send send, String replacedPayloadJson, Message message) {
        Objects.requireNonNull(send, "send");
        if (send.sender() != Sender.SYSTEM) {
            throw new IllegalArgumentException("A member's Retry sends a step's own message, which is the system's");
        }
        // The caller already holds the conversation's lock, so this holds until it commits.
        if (conversations.automationPaused(send.conversationId())) return new Refused(AUTOMATION_PAUSED);
        if (replacedPayloadJson != null) {
            UUID original = WhatsAppSendHandler.messageId(replacedPayloadJson);
            Optional<OutboundMessages.StaffSent> edited = outbound.staffSender(original);
            if (edited.isPresent()) {
                // An edit is resent as it was, from its editor: never the step's own message (decided 6 Dec 2026).
                WhatsAppMessages.Queued queued = messages.queueResendForLead(original, forLead(send));
                return new Queued(queued.action(), edited.get().template(), queued.created());
            }
        }
        if (message == null) return new Refused(MESSAGE_MISSING);
        return queueMessage(send, message, Choice.BY_WINDOW, true);
    }

    @Override
    public EditLock lockConversation(UUID conversationId) {
        Objects.requireNonNull(conversationId, "conversationId");
        return outbound.lockConversationForStaff(conversationId) ? EditLock.LOCKED : EditLock.HIDDEN;
    }

    @Override
    public boolean automationPaused(UUID conversationId) {
        return conversations.automationPaused(Objects.requireNonNull(conversationId, "conversationId"));
    }

    /** The message queued by the choice: the engine's, or a member's Retry (step 3.8b). */
    private Result queueMessage(Send send, Message message, Choice choice, boolean retry) {
        boolean template = useTemplate(send, message, choice);
        OutboundContent content;
        if (template) {
            ClientMessages.Template named = message.template();
            TemplateParameters values = values(named);
            switch (templates.forSend(new TemplateNames.Name(named.name(), named.language()), values)) {
                case TemplateNames.Refused refused -> {
                    return new Refused(refused.code());
                }
                case TemplateNames.Usable usable -> content = new OutboundContent.Template(usable.templateId(), values);
            }
        } else {
            content = new OutboundContent.Text(message.text());
        }
        WhatsAppMessages.Queued queued = retry
                ? messages.queueRetryForLead(send.conversationId(), content, forLead(send))
                : messages.queueForLead(send.conversationId(), content, forLead(send));
        return new Queued(queued.action(), template, queued.created());
    }

    private static WhatsAppMessages.ForLead forLead(Send send) {
        return new WhatsAppMessages.ForLead(
                send.leadId(),
                send.idempotencyKey(),
                send.mode(),
                send.approval(),
                send.stageEntryId(),
                send.step(),
                send.timerId(),
                switch (send.sender()) {
                    case SYSTEM -> OutboundMessages.Sender.SYSTEM;
                    case AI -> OutboundMessages.Sender.AI;
                });
    }

    /**
     * A {@value WhatsAppMessages#SEND_TYPE}'s message's contact and conversation, locked for the caller's edit (step
     * 3.7c); every other type sends no message to edit.
     */
    @Override
    public EditLock lockForEdit(String type, String payloadJson) {
        Objects.requireNonNull(type, "type");
        if (!WhatsAppMessages.SEND_TYPE.equals(type)) return EditLock.NOT_A_MESSAGE;
        return outbound.lockForStaffEdit(WhatsAppSendHandler.messageId(payloadJson))
                ? EditLock.LOCKED
                : EditLock.HIDDEN;
    }

    @Override
    public Queued queueEdited(String payloadJson, Replacement replacement, Edit edit) {
        Objects.requireNonNull(replacement, "replacement");
        Objects.requireNonNull(edit, "edit");
        OutboundMessages.Edit content = switch (edit) {
            case Edit.Text text -> new OutboundMessages.Edit.Text(text.text());
            case Edit.Values values ->
                new OutboundMessages.Edit.Values(new TemplateParameters.Positional(values.values()));
            case Edit.NamedValues named -> new OutboundMessages.Edit.Values(TemplateParameters.named(named.values()));
        };
        WhatsAppMessages.Queued queued = messages.queueEditForLead(
                WhatsAppSendHandler.messageId(payloadJson),
                content,
                new WhatsAppMessages.ForLead(
                        replacement.leadId(),
                        replacement.idempotencyKey(),
                        replacement.mode(),
                        ActionApproval.NONE,
                        replacement.stageEntryId(),
                        replacement.step(),
                        null));
        return new Queued(queued.action(), content instanceof OutboundMessages.Edit.Values, queued.created());
    }

    /**
     * Text first inside the window, the template outside it (Meta charges for templates sent inside it); whichever the
     * message has when it has one. Read with the sender's margin, as the send reads it when it runs.
     */
    private boolean useTemplate(Send send, Message message, Choice choice) {
        if (choice == Choice.TEXT_IN_WINDOW) return false;
        if (choice == Choice.TEMPLATE || message.text() == null) return true;
        if (message.template() == null) return false;
        return !outbound.windowOpen(send.conversationId(), WhatsAppSendHandler.WINDOW_SAFETY_MARGIN);
    }

    private static TemplateParameters values(ClientMessages.Template template) {
        if (template.namedValues() != null) return TemplateParameters.named(template.namedValues());
        if (template.values() != null) return new TemplateParameters.Positional(template.values());
        return TemplateParameters.none();
    }
}
