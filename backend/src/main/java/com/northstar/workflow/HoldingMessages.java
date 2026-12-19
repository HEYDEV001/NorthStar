package com.northstar.workflow;

import java.util.Locale;
import java.util.UUID;

/**
 * The holding message the client gets when the AI hands their lead to a person (step 4.7, W8, workflow-spec.md section
 * 11, How step 4.7 sends the holding message). The engine queues it, at most once per hand-over, while it moves the lead
 * into Needs Human for an {@code ai.escalation}; this port is the part other modules call: a member's message to the
 * contact withdraws one not yet sent, as it would no longer be true.
 *
 * <p>The texts are Northstar's own, approved on 20 Dec 2026 and used exactly: a change is a new decision, never an edit.
 * A business's own text is a later step (4.11).
 */
public interface HoldingMessages {

    /** The send's idempotency key: this prefix and the Needs Human stage entry the hand-over started. */
    String KEY_PREFIX = "holding:";

    /** The cancel reason of a holding message withdrawn because a member wrote to the contact first. */
    String MEMBER_REPLIED = "member_replied";

    /** The English text (approved 20 Dec 2026). */
    String ENGLISH = "Thanks for your message. A member of our team will reply to you here.";

    /** The Hindi text (approved 20 Dec 2026). */
    String HINDI = "आपके संदेश के लिए धन्यवाद। हमारी टीम का कोई सदस्य यहीं आपको जवाब देगा।";

    /**
     * The text for a language setting (a {@code qualify} step's {@code language}, else the business's {@code locale}):
     * Hindi when the value, trimmed and ignoring case, is {@code hi}, starts with {@code hi-}, or is {@code hindi} or
     * {@code हिन्दी}; English for any other value, or none.
     */
    static String text(String language) {
        if (language == null) return ENGLISH;
        String value = language.strip().toLowerCase(Locale.ROOT);
        boolean hindi =
                value.equals("hi") || value.startsWith("hi-") || value.equals("hindi") || value.equals("हिन्दी");
        return hindi ? HINDI : ENGLISH;
    }

    /**
     * Withdraws the contact's holding messages not yet sent (pending, held or waiting for a retry), as
     * {@value #MEMBER_REPLIED}, each reported to its handler so its message fails with the same code; returns how many.
     * Called by an admin or a staff member inside the transaction that queues their message to the contact, after the
     * contact (shared) and its conversation are locked: the actions come next in the lock order. A send already being
     * attempted is left alone. Calling it again changes nothing more.
     *
     * @throws IllegalStateException for any caller but an admin or a staff member
     */
    int withdrawForMemberMessage(UUID contactId);
}
