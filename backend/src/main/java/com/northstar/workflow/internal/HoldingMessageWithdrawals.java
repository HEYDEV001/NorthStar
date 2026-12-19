package com.northstar.workflow.internal;

import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ClosedAction;
import com.northstar.workflow.HoldingMessages;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Withdraws holding messages that would no longer be true (step 4.7, workflow-spec.md section 11, How step 4.7 sends
 * the holding message): one not yet sent (pending, held as paused, or waiting for a retry) is cancelled when its lead
 * leaves the Needs Human entry it was sent for ({@value LeadActionCancellation#STAGE_CHANGED}, by the engine), or when a
 * member writes to the contact ({@value HoldingMessages#MEMBER_REPLIED}). A send already being attempted is never
 * changed.
 *
 * <p>Native SQL with bind parameters and an explicit tenant filter on top of RLS (D7), inside the caller's transaction,
 * after the contact and conversation (and, for the engine, the lead): the actions come next in the lock order. Each
 * cancelled send is reported to its handler in the same transaction, so its message fails with the same code. The
 * handlers are looked up when used: the WhatsApp queue calls this port, and its send handler is one of them.
 */
@Component
class HoldingMessageWithdrawals implements HoldingMessages {

    private static final Logger log = LoggerFactory.getLogger(HoldingMessageWithdrawals.class);

    // The contact's holding messages not yet sent (actions_open_by_recipient).
    static final String WITHDRAW_FOR_CONTACT = """
            update northstar.actions
            set status = 'cancelled', cancel_reason = ?, next_attempt_at = null
            where tenant_id = ? and recipient_contact_id = ? and status in ('pending', 'paused')
              and idempotency_key like 'holding:%'
            returning id, type, payload::text""";

    // The lead's holding messages not yet sent from a stage entry other than its current one (actions_open_by_lead).
    static final String WITHDRAW_OUTSIDE_ENTRY = """
            update northstar.actions
            set status = 'cancelled', cancel_reason = ?, next_attempt_at = null
            where tenant_id = ? and lead_id = ? and status in ('pending', 'paused')
              and idempotency_key like 'holding:%'
              and stage_entry_id is distinct from cast(? as uuid)
            returning id, type, payload::text""";

    private final JdbcClient jdbc;
    private final ObjectProvider<ActionHandlers> handlers;

    HoldingMessageWithdrawals(JdbcClient jdbc, ObjectProvider<ActionHandlers> handlers) {
        this.jdbc = jdbc;
        this.handlers = handlers;
    }

    private record Withdrawn(UUID id, String type, String payload) {}

    @Override
    public int withdrawForMemberMessage(UUID contactId) {
        Objects.requireNonNull(contactId, "contactId");
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN && context.role() != Role.STAFF) {
            throw new IllegalStateException("Only a member's message withdraws a holding message");
        }
        int withdrawn = withdraw(
                jdbc.sql(WITHDRAW_FOR_CONTACT)
                        .param(MEMBER_REPLIED)
                        .param(context.tenantId())
                        .param(contactId),
                MEMBER_REPLIED);
        if (withdrawn > 0) {
            log.info(
                    "engine.holding_message_withdrawn contact_id={} reason={} count={}",
                    contactId,
                    MEMBER_REPLIED,
                    withdrawn);
        }
        return withdrawn;
    }

    /**
     * Withdraws the lead's holding messages not yet sent from any stage entry but {@code currentEntry}, as
     * {@value LeadActionCancellation#STAGE_CHANGED}: the engine calls it after every move, as the system actor, so a
     * hand back or a member's move out of Needs Human withdraws the one its hand-over queued. Returns how many.
     */
    int withdrawOutsideEntry(UUID leadId, UUID currentEntry) {
        Objects.requireNonNull(leadId, "leadId");
        String reason = LeadActionCancellation.STAGE_CHANGED;
        int withdrawn = withdraw(
                jdbc.sql(WITHDRAW_OUTSIDE_ENTRY)
                        .param(reason)
                        .param(TenantScope.require().tenantId())
                        .param(leadId)
                        .param(currentEntry),
                reason);
        if (withdrawn > 0) {
            log.info("engine.holding_message_withdrawn lead_id={} reason={} count={}", leadId, reason, withdrawn);
        }
        return withdrawn;
    }

    private int withdraw(JdbcClient.StatementSpec statement, String reason) {
        List<Withdrawn> withdrawn = statement
                .query((row, n) ->
                        new Withdrawn(row.getObject("id", UUID.class), row.getString("type"), row.getString("payload")))
                .list();
        for (Withdrawn action : withdrawn) {
            handlers.getObject()
                    .reportClosed(action.id(), action.type(), action.payload(), ClosedAction.Closing.CANCELLED, reason);
        }
        return withdrawn.size();
    }
}
