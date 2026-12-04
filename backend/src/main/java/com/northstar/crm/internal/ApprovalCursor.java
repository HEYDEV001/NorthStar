package com.northstar.crm.internal;

import com.northstar.contacts.ConversationInbox;
import com.northstar.workflow.Approvals;

/**
 * The list of waiting actions' cursor (step 3.7b): the inbox's encoding ({@link InboxCursor}), scoped to this list, so
 * it pages it only; anything else is 400 {@value InboxCursor#INVALID}.
 */
final class ApprovalCursor {

    private static final String SCOPE = "approvals";

    private ApprovalCursor() {}

    static String encode(Approvals.Position next) {
        return next == null
                ? null
                : InboxCursor.encode(SCOPE, new ConversationInbox.Position(next.createdAt(), next.id()));
    }

    /** The position a cursor names; null (the first page) when there is no cursor. */
    static Approvals.Position decode(String cursor) {
        ConversationInbox.Position position = InboxCursor.decode(SCOPE, cursor);
        return position == null ? null : new Approvals.Position(position.at(), position.id());
    }
}
