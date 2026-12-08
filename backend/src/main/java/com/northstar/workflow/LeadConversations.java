package com.northstar.workflow;

import java.util.UUID;

/**
 * The port through which the engine locks and flags a lead's contact and conversation (step 3.5a, workflow-spec.md
 * sections 3 and 6). Contacts and conversations belong to the contacts module, which this module does not depend on;
 * the module above both (integrations) implements it, as it does {@link ContactFacts}. Every method runs inside the
 * engine's transaction for the lead, as the system actor, in the lead's tenant, or inside an admin's reassignment or
 * deletion of the lead (step 3.9a).
 */
public interface LeadConversations {

    /**
     * Takes the contact's shared lock, then the conversation's (none when the lead has no conversation yet), before the
     * engine locks the lead: the order every path that touches a contact's conversation, lead, actions and messages
     * follows, so the engine never deadlocks with the inbound job, a take over, an opt-out or a send.
     */
    void lock(UUID contactId, UUID conversationId);

    /** The lead entered Needs Human: sets the conversation's inbox flag and pauses its automation. */
    void enterNeedsHuman(UUID conversationId);

    /**
     * The lead left Needs Human: clears the inbox flag and resumes automation, unless a member has the conversation
     * taken over, whose take over keeps it paused until it is handed back. Nothing changes if the flag is not set.
     */
    void leaveNeedsHuman(UUID conversationId);

    /** The lead was reassigned (step 3.9a): its conversation gets the same assignee. An admin's, after {@link #lock}. */
    void reassign(UUID conversationId, UUID membershipId);
}
