package com.northstar.workflow.internal;

import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ClosedAction;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Cancels what would still message the client of a lead that has just closed in Junk, Lost or Cancelled (step 3.5a,
 * workflow-spec.md section 3): its pending, waiting-for-review and paused actions with the client as recipient, as
 * {@value #LEAD_CLOSED}. Actions that message nobody are left to finish. Native SQL with bind parameters and an explicit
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

    private static final String CANCEL = """
            update northstar.actions
            set status = 'cancelled', cancel_reason = ?, next_attempt_at = null
            where tenant_id = ? and lead_id = ? and recipient_contact_id is not null
              and status in ('pending', 'needs_review', 'paused')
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
        Objects.requireNonNull(leadId, "leadId");
        List<Cancelled> cancelled = jdbc.sql(CANCEL)
                .param(LEAD_CLOSED)
                .param(TenantScope.require().tenantId())
                .param(leadId)
                .query((row, n) ->
                        new Cancelled(row.getObject("id", UUID.class), row.getString("type"), row.getString("payload")))
                .list();
        for (Cancelled action : cancelled) {
            handlers.reportClosed(
                    action.id(), action.type(), action.payload(), ClosedAction.Closing.CANCELLED, LEAD_CLOSED);
        }
        return cancelled.size();
    }
}
