package com.northstar.workflow.internal;

import com.northstar.api.ApiException;
import com.northstar.api.ConflictException;
import com.northstar.api.ForbiddenException;
import com.northstar.api.NotFoundException;
import com.northstar.api.UnprocessableException;
import com.northstar.tenancy.AuditTrail;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantDirectory;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.DeleteReason;
import com.northstar.workflow.LeadAdministration;
import com.northstar.workflow.LeadConversations;
import com.northstar.workflow.ReassignReason;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@link LeadAdministration} (step 3.9a, workflow-spec.md sections 3, 6 and 8). MANDATORY: every call joins the
 * caller's transaction. Native SQL with bind parameters and an explicit tenant filter on top of RLS (D7); the trigger
 * {@code leads_admin_only_changes} (NSL02) is the database's backstop for the role check.
 *
 * <p>The lead is found unlocked, then its contact and conversation are locked through {@link LeadConversations}, then
 * it is read again (the inbound job links a manual lead's conversation under its contact's lock, so a conversation
 * linked meanwhile is locked too) and locked as its moves lock it, a no-key update lock: the engine's order (section 6).
 *
 * <p>Logs carry IDs and codes only.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class LeadAdministrationService implements LeadAdministration {

    private static final Logger log = LoggerFactory.getLogger(LeadAdministrationService.class);

    static final String REASSIGNED = "reassigned";

    private static final String LEAD = """
            select contact_id, conversation_id, assigned_membership_id, stage, closed_at
            from northstar.leads
            where tenant_id = ? and id = ? and deleted_at is null""";

    private static final String REASSIGN = """
            update northstar.leads set assigned_membership_id = ?, version = version + 1
            where tenant_id = ? and id = ? and deleted_at is null""";

    private static final String DELETE = """
            update northstar.leads set deleted_at = now()
            where tenant_id = ? and id = ? and deleted_at is null""";

    private static final String INSERT_TIMELINE_ROW = """
            insert into northstar.timeline_events
              (id, tenant_id, lead_id, contact_id, type, actor_type, actor_membership_id, summary, data, occurred_at)
            values (?, ?, ?, ?, 'reassigned', 'staff', ?, 'reassigned', cast(? as jsonb), clock_timestamp())""";

    private final JdbcClient jdbc;
    private final LeadConversations conversations;
    private final TimerRows timers;
    private final TaskRows tasks;
    private final LeadActionCancellation actions;
    private final TenantDirectory tenants;
    private final AuditTrail audit;
    private final JsonMapper json;

    LeadAdministrationService(
            JdbcClient jdbc,
            LeadConversations conversations,
            TimerRows timers,
            TaskRows tasks,
            LeadActionCancellation actions,
            TenantDirectory tenants,
            AuditTrail audit,
            JsonMapper json) {
        this.jdbc = jdbc;
        this.conversations = conversations;
        this.timers = timers;
        this.tasks = tasks;
        this.actions = actions;
        this.tenants = tenants;
        this.audit = audit;
        this.json = json;
    }

    /** The lead as an admin's change reads it. */
    private record LeadRef(UUID contactId, UUID conversationId, UUID assignee, String stage, boolean closed) {}

    @Override
    public boolean reassign(UUID leadId, UUID membershipId, ReassignReason reason, UUID timelineEventId) {
        Objects.requireNonNull(leadId, "leadId");
        Objects.requireNonNull(membershipId, "membershipId");
        Objects.requireNonNull(reason, "reason");
        Objects.requireNonNull(timelineEventId, "timelineEventId");
        UUID tenant = admin(leadId, "reassign");
        UUID me = membership(leadId, "reassign");
        // Found first, unlocked, so a lead the caller cannot see is 404 whatever the body names (P9). Then the new
        // assignee, shared, the first lock taken, so it stays active until this commits (as manual entry holds it).
        LeadRef found = find(tenant, leadId, "reassign");
        if (!tenants.lockActiveMembership(membershipId)) {
            throw refused(
                    leadId,
                    "reassign",
                    new UnprocessableException(
                            "assignee_not_active",
                            "The lead can be assigned only to an active member of the business"));
        }
        LeadRef lead = lockLead(tenant, leadId, found, "reassign");
        if (lead.closed()) {
            throw refused(leadId, "reassign", new ConflictException("lead_closed", "Only an open lead is reassigned"));
        }
        if (membershipId.equals(lead.assignee())) {
            log.info("lead.reassign_unchanged lead_id={} membership_id={}", leadId, membershipId);
            return false;
        }
        int updated = jdbc.sql(REASSIGN)
                .param(membershipId)
                .param(tenant)
                .param(leadId)
                .update();
        if (updated != 1) throw new IllegalStateException("A lead locked for reassignment is there");
        if (lead.conversationId() != null) conversations.reassign(lead.conversationId(), membershipId);
        // The previous assignee's open tasks follow the lead (step 3.9b); an admin's stay theirs. A lead with no
        // assignee
        // gives the new one its unowned tasks (step 3.9c).
        int tasksMoved = tasks.moveOpen(leadId, lead.assignee(), membershipId);

        ObjectNode data = json.createObjectNode();
        if (lead.assignee() == null) {
            data.putNull("from");
        } else {
            data.put("from", lead.assignee().toString());
        }
        data.put("to", membershipId.toString());
        data.put("reason", reason.code());
        jdbc.sql(INSERT_TIMELINE_ROW)
                .param(timelineEventId)
                .param(tenant)
                .param(leadId)
                .param(lead.contactId())
                .param(me)
                .param(json.writeValueAsString(data))
                .update();
        log.info(
                "lead.reassigned lead_id={} from={} to={} reason={} tasks_moved={} actor_membership_id={}",
                leadId,
                lead.assignee(),
                membershipId,
                reason.code(),
                tasksMoved,
                me);
        return true;
    }

    @Override
    public void delete(UUID leadId, DeleteReason reason) {
        Objects.requireNonNull(leadId, "leadId");
        Objects.requireNonNull(reason, "reason");
        UUID tenant = admin(leadId, "delete");
        UUID me = membership(leadId, "delete");
        LeadRef lead = lockLead(tenant, leadId, find(tenant, leadId, "delete"), "delete");
        int updated = jdbc.sql(DELETE).param(tenant).param(leadId).update();
        if (updated != 1) throw new IllegalStateException("A lead locked for deletion is there");
        // Tasks, then timers, then actions, in the lock order (section 6). A deletion's tasks get no timeline row.
        int tasksCancelled = tasks.cancelOpenOf(leadId, LEAD_DELETED_REASON).size();
        int timersCancelled = timers.cancelForLead(leadId, LEAD_DELETED_REASON);
        int actionsCancelled = actions.cancelForDeletedLead(leadId);
        if (ConfigFormatV1.NEEDS_HUMAN.equals(lead.stage()) && lead.conversationId() != null) {
            conversations.leaveNeedsHuman(lead.conversationId());
        }
        audit.recordChange(LEAD_DELETED, "leads", leadId, "active", "deleted", reason.code());
        log.info(
                "lead.deleted lead_id={} reason={} tasks_cancelled={} timers_cancelled={} actions_cancelled={}"
                        + " actor_membership_id={}",
                leadId,
                reason.code(),
                tasksCancelled,
                timersCancelled,
                actionsCancelled,
                me);
    }

    /** The lead, unlocked (404 if the caller cannot see it). */
    private LeadRef find(UUID tenant, UUID leadId, String operation) {
        return read(tenant, leadId, false)
                .orElseThrow(() -> refused(leadId, operation, new NotFoundException("lead", leadId)));
    }

    /** Locks the found lead's contact and conversation, then reads and locks the lead again (404 if gone). */
    private LeadRef lockLead(UUID tenant, UUID leadId, LeadRef found, String operation) {
        conversations.lock(found.contactId(), found.conversationId());
        LeadRef again = read(tenant, leadId, false)
                .orElseThrow(() -> refused(leadId, operation, new NotFoundException("lead", leadId)));
        if (again.conversationId() != null && !again.conversationId().equals(found.conversationId())) {
            conversations.lock(again.contactId(), again.conversationId());
        }
        return read(tenant, leadId, true)
                .orElseThrow(() -> refused(leadId, operation, new NotFoundException("lead", leadId)));
    }

    private Optional<LeadRef> read(UUID tenant, UUID leadId, boolean lock) {
        return jdbc.sql(lock ? LEAD + "\nfor no key update" : LEAD)
                .param(tenant)
                .param(leadId)
                .query(LEAD_REF)
                .optional();
    }

    private static final RowMapper<LeadRef> LEAD_REF = (row, n) -> new LeadRef(
            row.getObject("contact_id", UUID.class),
            row.getObject("conversation_id", UUID.class),
            row.getObject("assigned_membership_id", UUID.class),
            row.getString("stage"),
            row.getObject("closed_at") != null);

    private static UUID admin(UUID leadId, String operation) {
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN) {
            throw refused(
                    leadId,
                    operation,
                    new ForbiddenException("admin_only", "Only an admin may " + operation + " a lead"));
        }
        return context.tenantId();
    }

    private UUID membership(UUID leadId, String operation) {
        return tenants.currentMembershipId()
                .orElseThrow(() -> refused(
                        leadId,
                        operation,
                        new ForbiddenException("no_active_membership", "This account has no membership")));
    }

    /** Logs a refusal by its code, and returns it to throw. */
    private static <E extends ApiException> E refused(UUID leadId, String operation, E refusal) {
        log.info("lead.{}_refused lead_id={} reason={}", operation, leadId, refusal.code());
        return refusal;
    }
}
