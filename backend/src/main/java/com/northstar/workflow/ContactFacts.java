package com.northstar.workflow;

import java.util.UUID;

/**
 * The port through which the engine reads what it needs of a lead's contact and conversation (step 3.4a,
 * workflow-spec.md section 6). Contacts and conversations belong to the contacts module, which this module does not
 * depend on; the module above both (integrations) implements it, as it does {@link RecipientConsent}. Runs inside the
 * caller's transaction and tenant scope: the engine's, as the system actor, and since step 3.4b a member's move, whose
 * exit conditions read the contact too. Plain reads with no lock: nothing here decides a send.
 */
public interface ContactFacts {

    /**
     * Whether automation is paused for the conversation (taken over, step 2.9c): while it is, the engine moves nothing
     * for its lead. A plain read, with no lock.
     *
     * @throws com.northstar.api.NotFoundException if the conversation is not visible in the current tenant
     */
    boolean automationPaused(UUID conversationId);

    /**
     * Whether the contact has opted out (a condition's {@code opt_out}, step 3.4b, workflow-spec.md section 7), as last
     * committed. A plain read, with no lock.
     *
     * @throws com.northstar.api.NotFoundException if the contact is not visible in the current tenant
     */
    boolean optedOut(UUID contactId);

    /**
     * Whether the client's latest text message in the conversation has a Devanagari letter (step 4.5c, W5,
     * workflow-spec.md section 11), for the language of the holding message: false when they sent no text. The text
     * itself never comes here. The system actor only. A plain read, with no lock.
     */
    boolean latestTextInDevanagari(UUID conversationId);
}
