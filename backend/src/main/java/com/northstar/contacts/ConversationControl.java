package com.northstar.contacts;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Taking a conversation over and handing it back (step 2.9c, build-document.md section 3: an admin takes over any
 * conversation, a staff member their assigned ones). Taking over pauses automation for the conversation
 * ({@code automation_paused}) and records who and when; only handing it back resumes it. Every method runs only inside
 * the caller's transaction (none is opened here), in the current tenant; taking over and handing back only for an
 * admin or a staff member, who is the member recorded. A conversation the caller cannot see is not found (P9, P11).
 *
 * <p>Lock order, as every path that touches a conversation's messages: the conversation's contact (shared), then the
 * conversation; the caller then cancels the sends of {@link TakeOver#queuedAutomatedMessages()}, locking their actions
 * and then their messages.
 */
public interface ConversationControl {

    /**
     * The conversation after a take over: changed is false when it was already taken over, by this member or another
     * (nothing changes, and the first take over's member and time stay). queuedAutomatedMessages are the conversation's
     * outbound messages from the system or the AI still queued, in ID order: the sends the caller cancels. Empty when
     * nothing changed.
     */
    record TakeOver(
            UUID conversationId,
            UUID contactId,
            boolean changed,
            UUID takenOverByMembershipId,
            Instant takenOverAt,
            List<UUID> queuedAutomatedMessages) {

        public TakeOver {
            queuedAutomatedMessages = List.copyOf(queuedAutomatedMessages);
        }
    }

    /**
     * The conversation after a hand back: changed is false when it was not taken over. endedTakeOverAt is when the take
     * over it ended began (null when nothing changed), which names that take over.
     */
    record HandBack(UUID conversationId, UUID contactId, boolean changed, Instant endedTakeOverAt) {}

    /**
     * Takes the conversation over for the caller: automation paused, the caller's active membership and now recorded,
     * unless it is already taken over.
     *
     * @throws com.northstar.api.NotFoundException if the caller cannot see the conversation
     */
    TakeOver takeOver(UUID conversationId);

    /**
     * Hands the conversation back: automation resumes and the take over's member and time are cleared, if it was taken
     * over. Nothing cancelled while it was taken over comes back.
     *
     * @throws com.northstar.api.NotFoundException if the caller cannot see the conversation
     */
    HandBack handBack(UUID conversationId);

    /**
     * Whether automation is paused for the conversation (taken over), as the caller sees it: the engine (step 3.4a,
     * workflow-spec.md section 6) moves nothing for a lead while its conversation is. A plain read that takes no lock:
     * the engine processes a lead's events in order, so a take over committed after this read is that lead's next
     * event. Any actor in a tenant scope may ask.
     *
     * @throws com.northstar.api.NotFoundException if the caller cannot see the conversation
     */
    boolean automationPaused(UUID conversationId);

    /**
     * Takes the contact's shared lock, then the conversation's, for the engine before it locks the lead (step 3.5a): the
     * order every path that touches a contact's conversation, lead, actions and messages follows. conversationId may be
     * null (a lead entered by hand before the client writes), when only the contact is locked. The system actor, or an
     * admin reassigning or deleting the lead (step 3.9a).
     */
    void lockForEngine(UUID contactId, UUID conversationId);

    /**
     * The conversation's lead entered Needs Human (step 3.5a, workflow-spec.md section 3): sets the inbox flag
     * ({@code needs_human}) and pauses automation. False if both were set already. System actor only, after
     * {@link #lockForEngine}.
     */
    boolean markNeedsHuman(UUID conversationId);

    /**
     * The conversation's lead left Needs Human: clears the inbox flag and resumes automation, unless a member has the
     * conversation taken over, whose take over keeps it paused. False if the flag was not set. The system actor, or an
     * admin deleting the lead (step 3.9a), after {@link #lockForEngine}.
     */
    boolean clearNeedsHuman(UUID conversationId);

    /**
     * The conversation's lead was reassigned (step 3.9a, P5): the conversation gets the same assignee, so the previous
     * one no longer sees it. A take over is kept as it is. False if it had that assignee already. Admin only, after
     * {@link #lockForEngine}, with the membership checked active by the caller.
     */
    boolean reassign(UUID conversationId, UUID membershipId);
}
