package com.northstar.integrations.internal;

import com.northstar.contacts.ConversationControl;
import com.northstar.contacts.OutboundContent;
import com.northstar.contacts.OutboundMessages;
import com.northstar.contacts.TemplateNames;
import com.northstar.contacts.TemplateParameters;
import com.northstar.integrations.WhatsAppMessages;
import com.northstar.workflow.ClientMessages;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * The engine's {@link ClientMessages} port (step 3.5b, workflow-spec.md section 5; integration-specs.md section 2,
 * Sends for a lead): a step's message queued through {@link WhatsAppMessages#queueForLead}, inside the engine's
 * transaction, which already holds the contact's shared lock and the conversation's lock. It lives here because
 * integrations is the module above workflow and contacts (ModuleDependencyTests).
 *
 * <p>Every check that could refuse runs before anything is written, and answers rather than throws: queueing itself
 * never fails on the business's message or a paused conversation, which would roll back the engine's transaction.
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
        // The engine already holds the conversation's lock, so this holds until it commits.
        if (conversations.automationPaused(send.conversationId())) return new Refused(AUTOMATION_PAUSED);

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
        WhatsAppMessages.Queued queued = messages.queueForLead(
                send.conversationId(),
                content,
                new WhatsAppMessages.ForLead(
                        send.leadId(),
                        send.idempotencyKey(),
                        send.mode(),
                        send.needsReview(),
                        send.stageEntryId(),
                        send.step(),
                        send.timerId()));
        return new Queued(queued.action(), template, queued.created());
    }

    /**
     * Text first inside the window, the template outside it (Meta charges for templates sent inside it); whichever the
     * message has when it has one. Read with the sender's margin, as the send reads it when it runs.
     */
    private boolean useTemplate(Send send, Message message, Choice choice) {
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
