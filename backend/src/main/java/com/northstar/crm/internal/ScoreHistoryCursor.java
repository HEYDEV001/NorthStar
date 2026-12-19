package com.northstar.crm.internal;

import com.northstar.contacts.ConversationInbox;
import com.northstar.workflow.LeadScoreReads;
import java.util.UUID;

/**
 * A lead's score history cursor (step 4.8): the inbox's encoding ({@link InboxCursor}), scoped to the lead's scores, so
 * it pages that lead's scores only; anything else is 400 {@value InboxCursor#INVALID}.
 */
final class ScoreHistoryCursor {

    private ScoreHistoryCursor() {}

    static String encode(UUID leadId, LeadScoreReads.Position next) {
        return next == null
                ? null
                : InboxCursor.encode(scope(leadId), new ConversationInbox.Position(next.createdAt(), next.id()));
    }

    /** The position a cursor names for this lead's scores; null (the first page) when there is no cursor. */
    static LeadScoreReads.Position decode(UUID leadId, String cursor) {
        ConversationInbox.Position position = InboxCursor.decode(scope(leadId), cursor);
        return position == null ? null : new LeadScoreReads.Position(position.at(), position.id());
    }

    private static String scope(UUID leadId) {
        return "scores:" + leadId;
    }
}
