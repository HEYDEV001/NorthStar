package com.northstar.workflow;

import java.util.UUID;

/**
 * The port through which the engine reads what it needs of a lead's contact and conversation (step 3.4a,
 * workflow-spec.md section 6). Contacts and conversations belong to the contacts module, which this module does not
 * depend on; the module above both (integrations) implements it, as it does {@link RecipientConsent}. Runs inside the
 * caller's transaction and tenant scope, as the system actor.
 */
public interface ContactFacts {

    /**
     * Whether automation is paused for the conversation (taken over, step 2.9c): while it is, the engine moves nothing
     * for its lead. A plain read, with no lock.
     *
     * @throws com.northstar.api.NotFoundException if the conversation is not visible in the current tenant
     */
    boolean automationPaused(UUID conversationId);
}
