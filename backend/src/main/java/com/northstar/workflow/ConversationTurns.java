package com.northstar.workflow;

import java.util.Objects;
import java.util.UUID;

/**
 * The port through which the engine starts the AI's turn for a client's message (step 4.4c, workflow-spec.md sections 6
 * and 11, How step 4.4c runs the conversation). The AI belongs to the ai module, which depends on this one; ai
 * implements it, so the engine never depends on ai.
 *
 * <p>Called inside the engine's transaction for the lead, as the system actor, after the engine has locked the lead's
 * contact, conversation and row (section 6) and processed a client's text or button reply: only while the lead's
 * automation runs and its current stage has a {@code qualify} step of its own. It may create actions; it must not call
 * a provider, and it must not throw for anything a business or a client did, which would roll the event back.
 */
public interface ConversationTurns {

    /** Starts one turn for this message, at most once for the message and the stage entry (P1). */
    void clientMessage(ClientMessage message);

    /** The client's message, its lead and the lead's stage entry and conversation it arrived in (IDs only). */
    record ClientMessage(
            UUID leadId, UUID contactId, UUID conversationId, UUID stageEntryId, String stage, UUID messageId) {

        public ClientMessage {
            Objects.requireNonNull(leadId, "leadId");
            Objects.requireNonNull(contactId, "contactId");
            Objects.requireNonNull(conversationId, "conversationId");
            Objects.requireNonNull(stageEntryId, "stageEntryId");
            Objects.requireNonNull(stage, "stage");
            Objects.requireNonNull(messageId, "messageId");
        }
    }
}
