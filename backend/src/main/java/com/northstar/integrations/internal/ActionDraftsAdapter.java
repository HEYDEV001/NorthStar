package com.northstar.integrations.internal;

import com.northstar.contacts.OutboundMessages;
import com.northstar.contacts.TemplateParameters;
import com.northstar.integrations.WhatsAppMessages;
import com.northstar.workflow.ActionDrafts;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The workflow's {@link ActionDrafts} port (step 3.7b): a WhatsApp send's draft is the message its payload names, read
 * from contacts under the caller's own access. It lives here because this module owns the send's payload
 * ({@link WhatsAppSendHandler#payloadFor}); every other type of action sends nothing to show.
 */
@Component
class ActionDraftsAdapter implements ActionDrafts {

    private final OutboundMessages messages;

    ActionDraftsAdapter(OutboundMessages messages) {
        this.messages = messages;
    }

    @Override
    public Optional<Draft> draft(UUID actionId, String type, String payloadJson) {
        Objects.requireNonNull(actionId, "actionId");
        if (!WhatsAppMessages.SEND_TYPE.equals(type)) return Optional.empty();
        return messages.draft(WhatsAppSendHandler.messageId(payloadJson)).map(message -> {
            if (!"template".equals(message.type())) {
                return new Draft(message.type(), message.body(), null, null, null, null);
            }
            return switch (message.parameters()) {
                case TemplateParameters.Positional positional ->
                    new Draft(
                            message.type(),
                            message.body(),
                            message.templateName(),
                            message.templateLanguage(),
                            positional.values(),
                            null);
                case TemplateParameters.Named named ->
                    new Draft(
                            message.type(),
                            message.body(),
                            message.templateName(),
                            message.templateLanguage(),
                            null,
                            named.values());
            };
        });
    }
}
