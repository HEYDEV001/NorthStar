package com.northstar.workflow;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Deciding actions that wait for review (step 3.7b, workflow-spec.md section 9): the list of waiting actions, Approve
 * and Reject, and Edit (step 3.7c). For people only: an admin decides any waiting action of the business, a staff member a {@code staff}
 * action of a lead assigned to them. Each method runs in the caller's tenant scope, in its own transaction, or in the
 * caller's when there is one (the API's, which claims the request's key in it).
 *
 * <p>Refusals (API exceptions, nothing changed): 404 for an action the caller may not see (another member's lead's, an
 * unassigned or lead-less one for staff, another business's: P9, P11); 403 {@code admin_only} (a staff member and an
 * {@code admin} action of their own lead), {@code no_active_membership}; 409 {@code already_decided} (it no longer waits),
 * {@code lead_closed} (its lead closed), {@code action_stale} (its lead left the action's stage entry, other than for
 * Needs Human).
 */
public interface Approvals {

    /** The most items a page may ask for. */
    int MAX_PAGE = 100;

    /**
     * Up to {@code limit} (1 to {@value #MAX_PAGE}) of the actions waiting for review that the caller may decide, oldest
     * first, after {@code after} (null: from the oldest): every one for an admin, a staff member's own leads' {@code staff}
     * actions.
     */
    Page waiting(Position after, int limit);

    /** The action as the caller may see it through its decisions (an admin: any; staff: their own lead's). */
    Optional<Decided> find(UUID actionId);

    /** Approves the waiting action: it runs as drafted. */
    Decided approve(UUID actionId);

    /** Rejects the waiting action: it is cancelled, and its lead moves to Needs Human with this reason. */
    Decided reject(UUID actionId, MoveReason reason);

    /**
     * Edits the waiting action (step 3.7c): a step's WhatsApp send of a lead, whose message the caller rewrites (new
     * text for a text, new values for a template). It is cancelled as {@code review_edited}, and a staff message from
     * the caller replaces it in its step, queued at once ({@link ClientMessages#queueEdited}); the answer names the
     * replacement. Before the decision's own checks, the send's contact and conversation are locked; then, after them:
     * 422 {@code action_not_editable} (any other action), {@code edit_shape_invalid}; 409 {@code window_closed},
     * {@code contact_opted_out}; 400 {@code template_values_mismatch}, {@code template_values_too_large}. A send in a
     * conversation the caller may not read (a staff member's other conversations, P11) is 404.
     */
    Decided edit(UUID actionId, ClientMessages.Edit edit);

    /** Where a page ends: the last item's creation time (as stored, to the microsecond) and ID, which breaks ties. */
    record Position(Instant createdAt, UUID id) {

        public Position {
            Objects.requireNonNull(createdAt, "createdAt");
            Objects.requireNonNull(id, "id");
        }
    }

    /** A page of waiting actions, and where the next one starts (null when this is the last). */
    record Page(List<Waiting> items, Position next) {

        public Page {
            items = List.copyOf(items);
        }
    }

    /**
     * A waiting action: its ID, its lead (null for an admin's lead-less one) with the lead's stage key and name, its
     * step action's name (null for one no step created), its type, who may approve it, the mode it was created in,
     * when, its draft (null when it sends nothing the caller may read), and its reminders (step 3.7d; none for a
     * lead-less one), by attempt.
     */
    record Waiting(
            UUID actionId,
            UUID leadId,
            String stage,
            String stageName,
            String action,
            String type,
            String approval,
            String mode,
            Instant createdAt,
            ActionDrafts.Draft draft,
            List<Reminder> reminders) {

        public Waiting {
            Objects.requireNonNull(actionId, "actionId");
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(approval, "approval");
            Objects.requireNonNull(mode, "mode");
            Objects.requireNonNull(createdAt, "createdAt");
            reminders = List.copyOf(reminders);
        }
    }

    /**
     * A reminder of a waiting action (step 3.7d, W35): its attempt (1 at 30 minutes, 2 at 2 hours), who it goes to
     * ({@code assignee}, with the lead's assigned membership, or {@code admins}) by the lead's assignment now, when it
     * fires (or fired, past quiet hours), its status ({@code scheduled}, {@code done} or {@code cancelled}) and when it
     * fired (null until then).
     */
    record Reminder(int attempt, String to, UUID membershipId, Instant fireAt, String status, Instant firedAt) {

        public Reminder {
            Objects.requireNonNull(to, "to");
            Objects.requireNonNull(fireAt, "fireAt");
            Objects.requireNonNull(status, "status");
        }
    }

    /**
     * An action as decided (or as it now is), its lead's stage (null for a lead-less action), and the action that
     * replaces it in its step (an edit's new send; null when none does).
     */
    record Decided(ActionView action, LeadMoves.LeadStage lead, ActionView replacement) {

        public Decided {
            Objects.requireNonNull(action, "action");
        }
    }
}
