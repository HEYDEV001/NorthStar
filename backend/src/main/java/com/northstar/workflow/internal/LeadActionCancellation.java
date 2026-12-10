package com.northstar.workflow.internal;

import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ClosedAction;
import com.northstar.workflow.LeadAdministration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Cancels what would still message the client of a lead that has just closed in Junk, Lost or Cancelled (step 3.5a,
 * workflow-spec.md section 3): its pending, waiting-for-review and paused actions with the client as recipient, as
 * {@value #LEAD_CLOSED}; and, after a move out of a stage entry (step 3.7b), the actions still waiting for review from
 * the entries the lead has left, as {@value #STAGE_CHANGED}. Actions that message nobody are left to finish. Native SQL with bind parameters and an explicit
 * tenant filter on top of RLS (D7), served by the partial index actions_open_by_lead, inside the engine's transaction,
 * after the lead's contact, conversation and lead: the actions come next in the lock order.
 *
 * <p>Each cancelled action is reported to its handler's {@link com.northstar.workflow.ActionHandler#closed} in the same
 * transaction, so a send's queued message is failed with the same code.
 */
@Component
class LeadActionCancellation {

    /** The cancel reason of a closed lead's actions. */
    static final String LEAD_CLOSED = "lead_closed";

    /** The cancel reason of a deleted lead's actions (step 3.9a). */
    static final String LEAD_DELETED = LeadAdministration.LEAD_DELETED_REASON;

    /** The cancel reason of an action left waiting for review in a stage entry the lead has left (step 3.7b). */
    static final String STAGE_CHANGED = "stage_changed";

    /** The cancel reason of an action left waiting for review in the entry a migrated lead left (step 3.11). */
    static final String MIGRATED = "migrated";

    private static final String CANCEL = """
            update northstar.actions
            set status = 'cancelled', cancel_reason = ?, next_attempt_at = null
            where tenant_id = ? and lead_id = ? and recipient_contact_id is not null
              and status in ('pending', 'needs_review', 'paused')
            returning id, type, payload::text""";

    // A follow-up's sends not yet sent (actions_open_by_timer), which a client's reply cancels (step 3.6b).
    private static final String CANCEL_TIMER_SENDS = """
            update northstar.actions
            set status = 'cancelled', cancel_reason = ?, next_attempt_at = null
            where tenant_id = ? and lead_id = ? and timer_id is not null
              and status in ('pending', 'needs_review', 'paused')
            returning id, type, payload::text""";

    // The lead's actions waiting for review from a stage entry other than its current one (actions_waiting_by_lead).
    private static final String CANCEL_WAITING_OUTSIDE_ENTRY = """
            update northstar.actions
            set status = 'cancelled', cancel_reason = ?, next_attempt_at = null
            where tenant_id = ? and lead_id = ? and status = 'needs_review'
              and stage_entry_id is not null and stage_entry_id is distinct from cast(? as uuid)
            returning id, type, payload::text""";

    private final JdbcClient jdbc;
    private final ActionHandlers handlers;

    LeadActionCancellation(JdbcClient jdbc, ActionHandlers handlers) {
        this.jdbc = jdbc;
        this.handlers = handlers;
    }

    private record Cancelled(UUID id, String type, String payload) {}

    /** Cancels the lead's client-facing actions that have not run yet; returns how many. */
    int cancelForClosedLead(UUID leadId) {
        return cancel(CANCEL, leadId, LEAD_CLOSED);
    }

    /**
     * Cancels the client-facing actions that have not run yet of a lead just deleted (step 3.9a), as
     * {@value #LEAD_DELETED}; returns how many. Each is reported to its handler as {@link #cancelForClosedLead}'s are.
     */
    int cancelForDeletedLead(UUID leadId) {
        return cancel(CANCEL, leadId, LEAD_DELETED);
    }

    /**
     * Cancels the lead's follow-up sends that have not run yet (step 3.6b, workflow-spec.md section 8), with this reason;
     * returns how many. Each is reported to its handler as {@link #cancelForClosedLead}'s are.
     */
    int cancelTimerSends(UUID leadId, String reason) {
        return cancel(CANCEL_TIMER_SENDS, leadId, Objects.requireNonNull(reason, "reason"));
    }

    /**
     * Cancels the lead's actions still waiting for review from any stage entry but {@code currentEntry} (step 3.7b,
     * workflow-spec.md section 9), as {@value #STAGE_CHANGED}; returns how many. The engine calls it after a move that
     * did not enter Needs Human. Each is reported to its handler as {@link #cancelForClosedLead}'s are.
     */
    int cancelWaitingOutsideEntry(UUID leadId, UUID currentEntry) {
        return cancelWaitingOutsideEntry(leadId, currentEntry, STAGE_CHANGED);
    }

    /** {@link #cancelWaitingOutsideEntry(UUID, UUID)} with this reason: {@value #MIGRATED} for a migration (step 3.11). */
    int cancelWaitingOutsideEntry(UUID leadId, UUID currentEntry, String reason) {
        return cancel(CANCEL_WAITING_OUTSIDE_ENTRY, leadId, reason, currentEntry);
    }

    private int cancel(String sql, UUID leadId, String reason, Object... more) {
        Objects.requireNonNull(leadId, "leadId");
        JdbcClient.StatementSpec statement = jdbc.sql(sql)
                .param(reason)
                .param(TenantScope.require().tenantId())
                .param(leadId);
        for (Object param : more) statement = statement.param(param);
        List<Cancelled> cancelled = statement
                .query((row, n) ->
                        new Cancelled(row.getObject("id", UUID.class), row.getString("type"), row.getString("payload")))
                .list();
        for (Cancelled action : cancelled) {
            handlers.reportClosed(action.id(), action.type(), action.payload(), ClosedAction.Closing.CANCELLED, reason);
        }
        return cancelled.size();
    }
}
