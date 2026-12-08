package com.northstar.integrations.internal;

import com.northstar.contacts.ConversationControl;
import com.northstar.workflow.LeadConversations;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The engine's {@link LeadConversations} port, answered by the contacts module (step 3.5a). It lives here because
 * integrations is the module above both: workflow and contacts stay independent of each other (ModuleDependencyTests).
 */
@Component
class LeadConversationsAdapter implements LeadConversations {

    private final ConversationControl conversations;

    LeadConversationsAdapter(ConversationControl conversations) {
        this.conversations = conversations;
    }

    @Override
    public void lock(UUID contactId, UUID conversationId) {
        conversations.lockForEngine(contactId, conversationId);
    }

    @Override
    public void enterNeedsHuman(UUID conversationId) {
        conversations.markNeedsHuman(conversationId);
    }

    @Override
    public void leaveNeedsHuman(UUID conversationId) {
        conversations.clearNeedsHuman(conversationId);
    }

    @Override
    public void reassign(UUID conversationId, UUID membershipId) {
        conversations.reassign(conversationId, membershipId);
    }
}
