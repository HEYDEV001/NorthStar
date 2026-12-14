package com.northstar.contacts;

import java.util.UUID;

/**
 * Where a message came from (step 4.2, workflow-spec.md section 11): the AI's extracted fields each name the message
 * they came from, which must be a client's message in the lead's own conversation. Runs only inside the caller's
 * transaction (none is opened here), in the current tenant, as RLS lets the caller see.
 */
public interface ContactMessages {

    /**
     * Whether the message is an inbound message from the conversation's contact, in this conversation of the current
     * tenant. False for any other message: the business's own, another conversation's, another tenant's, or none.
     */
    boolean isClientMessage(UUID conversationId, UUID messageId);
}
