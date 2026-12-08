package com.northstar.workflow;

import java.util.UUID;

/**
 * An admin's reassignment (P5) and soft deletion (P6) of a lead (step 3.9a, workflow-spec.md section 3). Every method
 * runs only inside the caller's transaction, as an admin, in the current tenant; a refusal is an API exception, so the
 * transaction rolls back. A lead of another business, a deleted one or none is 404 (P9).
 *
 * <p>Lock order (section 6): the new assignee's membership (shared), then the lead's contact (shared) and conversation,
 * then the lead; a deletion then cancels the lead's timers, then its actions and their messages.
 *
 * <p>Refusals: 403 {@code admin_only}, {@code no_active_membership}; 404; 409 {@code lead_closed} (reassigning a lead
 * in a closing stage); 422 {@code assignee_not_active} (any membership but an active one of this business).
 */
public interface LeadAdministration {

    /** The audit entry of a deletion: from {@code active} to {@code deleted}, with the reason. */
    String LEAD_DELETED = "lead.deleted";

    /** The cancel reason of a deleted lead's timers and actions. */
    String LEAD_DELETED_REASON = "lead_deleted";

    /**
     * Assigns the open lead, and its conversation when it has one, to the membership, raising the lead's version, and
     * writes a {@code reassigned} timeline row with this ID. A take over of the conversation is kept. False, writing
     * nothing, when the lead is already assigned to it.
     */
    boolean reassign(UUID leadId, UUID membershipId, ReassignReason reason, UUID timelineEventId);

    /**
     * Soft deletes the lead: {@code deleted_at} is set, its timers still scheduled or fired and its client-facing actions
     * not run yet are cancelled as {@value #LEAD_DELETED_REASON}, a lead in Needs Human leaves its conversation's inbox
     * flag, and the audit entry {@value #LEAD_DELETED} is written.
     */
    void delete(UUID leadId, DeleteReason reason);
}
