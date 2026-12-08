package com.northstar.crm.internal;

import com.northstar.contacts.ConversationInbox;
import com.northstar.workflow.LeadNotes;
import java.util.UUID;

/**
 * A lead's notes cursor (step 3.9b): the inbox's encoding ({@link InboxCursor}), scoped to the lead's notes, so it pages
 * that lead's notes only; anything else is 400 {@value InboxCursor#INVALID}.
 */
final class NotesCursor {

    private NotesCursor() {}

    static String encode(UUID leadId, LeadNotes.Position next) {
        return next == null
                ? null
                : InboxCursor.encode(scope(leadId), new ConversationInbox.Position(next.createdAt(), next.id()));
    }

    /** The position a cursor names for this lead's notes; null (the first page) when there is no cursor. */
    static LeadNotes.Position decode(UUID leadId, String cursor) {
        ConversationInbox.Position position = InboxCursor.decode(scope(leadId), cursor);
        return position == null ? null : new LeadNotes.Position(position.at(), position.id());
    }

    private static String scope(UUID leadId) {
        return "notes:" + leadId;
    }
}
