package com.northstar.workflow;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Deciding actions that wait for review (step 3.7b, workflow-spec.md section 9): the list of waiting actions, Approve
 * and Reject. For people only: an admin decides any waiting action of the business, a staff member a {@code staff}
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
     * when, and its draft (null when it sends nothing the caller may read).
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
            ActionDrafts.Draft draft) {

        public Waiting {
            Objects.requireNonNull(actionId, "actionId");
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(approval, "approval");
            Objects.requireNonNull(mode, "mode");
            Objects.requireNonNull(createdAt, "createdAt");
        }
    }

    /** An action as decided (or as it now is), and its lead's stage (null for a lead-less action). */
    record Decided(ActionView action, LeadMoves.LeadStage lead) {

        public Decided {
            Objects.requireNonNull(action, "action");
        }
    }
}
