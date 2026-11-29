package com.northstar.integrations.internal;

import com.northstar.contacts.ConversationControl;
import com.northstar.workflow.ContactFacts;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The engine's {@link ContactFacts} port, answered by the contacts module (step 3.4a). It lives here because
 * integrations is the module above both: workflow and contacts stay independent of each other (ModuleDependencyTests).
 */
@Component
class ContactFactsAdapter implements ContactFacts {

    private final ConversationControl conversations;

    ContactFactsAdapter(ConversationControl conversations) {
        this.conversations = conversations;
    }

    @Override
    public boolean automationPaused(UUID conversationId) {
        return conversations.automationPaused(conversationId);
    }
}
