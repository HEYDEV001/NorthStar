package com.northstar.integrations.internal;

import com.northstar.contacts.ContactConsent;
import com.northstar.contacts.ConversationControl;
import com.northstar.workflow.ContactFacts;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The engine's {@link ContactFacts} port, answered by the contacts module (steps 3.4a and 3.4b). It lives here because
 * integrations is the module above both: workflow and contacts stay independent of each other (ModuleDependencyTests).
 */
@Component
class ContactFactsAdapter implements ContactFacts {

    private final ConversationControl conversations;
    private final ContactConsent consent;

    ContactFactsAdapter(ConversationControl conversations, ContactConsent consent) {
        this.conversations = conversations;
        this.consent = consent;
    }

    @Override
    public boolean automationPaused(UUID conversationId) {
        return conversations.automationPaused(conversationId);
    }

    @Override
    public boolean optedOut(UUID contactId) {
        return consent.hasOptedOut(contactId);
    }
}
